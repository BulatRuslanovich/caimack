// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::HashSet;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use chrono::Utc;
use sqlx::PgPool;
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use super::deezer::Deezer;
use super::lrclib::LyricsQuery;
use super::lyrics::{Candidate, LyricsProviders};
use crate::catalog::lyrics::LyricsSource;
use crate::catalog::tags;
use crate::covers;
use crate::storage::{ARTIST_IMAGE_DIRECTORY, COVER_DIRECTORY, CoverSize, Storage};

const CAPACITY: usize = 2048;
const ARTIST_PAUSE: Duration = Duration::from_secs(2);
const BACKFILL_DELAY: Duration = Duration::from_secs(60);

/// PostgreSQL owns the jobs. Track IDs only deduplicate wake-ups for the workers.
#[derive(Clone)]
pub struct EnrichmentQueue {
    sender: mpsc::Sender<Uuid>,
    queued_tracks: Arc<Mutex<HashSet<Uuid>>>,
}

impl EnrichmentQueue {
    pub fn new() -> (Self, mpsc::Receiver<Uuid>) {
        let (sender, receiver) = mpsc::channel(CAPACITY);
        (Self { sender, queued_tracks: Arc::default() }, receiver)
    }

    pub fn try_enqueue(&self, track: Uuid) -> bool {
        if !self.queued_tracks.lock().is_ok_and(|mut queued| queued.insert(track)) {
            return false;
        }
        if self.sender.try_send(track).is_ok() {
            return true;
        }
        self.finished(track);
        false
    }

    fn finished(&self, track: Uuid) {
        if let Ok(mut queued) = self.queued_tracks.lock() {
            queued.remove(&track);
        }
    }
}

#[derive(Clone)]
pub struct Enrichment {
    pub db: PgPool,
    pub storage: Storage,
    pub deezer: Deezer,
    pub lyrics_providers: LyricsProviders,
}

#[derive(Debug, PartialEq, Eq)]
enum Outcome {
    Saved,
    Skipped,
    NotFound,
    Instrumental,
}

impl Enrichment {
    async fn image_exists(&self, path: Option<&str>) -> bool {
        let Some(path) = path else { return false };
        for size in [CoverSize::Full, CoverSize::Thumb, CoverSize::Large] {
            if self.storage.existing(&Storage::cover_variant(path, size)).await.is_some() {
                return true;
            }
        }
        false
    }

    async fn track_cover(&self, track: Uuid) -> anyhow::Result<Outcome> {
        let row = sqlx::query!(
            r#"SELECT t.title AS "title!", t.artist_id AS "artist_id!", t.album_id, t.year, t.file_path, ar.name AS "artist_name!",
                      al.title AS "album_title?", al.cover_path
               FROM tracks t JOIN artists ar ON ar.id = t.artist_id LEFT JOIN albums al ON al.id = t.album_id
               WHERE t.id = $1"#,
            track
        )
        .fetch_optional(&self.db)
        .await?;
        let Some(row) = row else { return Ok(Outcome::Skipped) };
        if self.image_exists(row.cover_path.as_deref()).await {
            return Ok(Outcome::Skipped);
        }
        let embedded = if let Some(path) = self.storage.existing(&row.file_path).await {
            tokio::task::spawn_blocking(move || {
                media::tags::read(&path).and_then(|tags| tags.cover.map(|bytes| (bytes, tags.album)))
            })
            .await?
        } else {
            None
        };
        let local = embedded.and_then(|(bytes, album)| {
            row.album_title
                .clone()
                .or(album)
                .filter(|title| !title.trim().is_empty())
                .map(|album_title| super::deezer::TrackCover { album_title, bytes })
        });
        let Some(cover) = (match local {
            Some(cover) => Some(cover),
            None => self.deezer.track_cover(&row.title, &row.artist_name, row.album_title.as_deref()).await?,
        }) else {
            return Ok(Outcome::NotFound);
        };
        if cover.bytes.is_empty() {
            return Ok(Outcome::NotFound);
        }
        let set = covers::renditions(cover.bytes).await?;
        // Keep network requests and image processing outside the transaction.
        let mut tx = self.db.begin().await?;
        let current = sqlx::query!(
            "SELECT album_id FROM tracks WHERE id=$1 AND title=$2 AND artist_id=$3 FOR UPDATE",
            track,
            row.title,
            row.artist_id
        )
        .fetch_optional(&mut *tx)
        .await?;
        let Some(current) = current.filter(|current| current.album_id == row.album_id) else {
            return Ok(Outcome::Skipped);
        };
        let album = match current.album_id {
            Some(album) => album,
            None => tags::album(&mut tx, &cover.album_title, row.artist_id, row.year).await?,
        };
        let current_path = sqlx::query_scalar!("SELECT cover_path FROM albums WHERE id=$1 FOR UPDATE", album)
            .fetch_one(&mut *tx)
            .await?;
        if self.image_exists(current_path.as_deref()).await {
            if current.album_id.is_none() {
                sqlx::query!("UPDATE tracks SET album_id = $2 WHERE id = $1", track, album).execute(&mut *tx).await?;
                tx.commit().await?;
            }
            return Ok(Outcome::Skipped);
        }
        let path = self.storage.save_renditions(COVER_DIRECTORY, Uuid::now_v7(), &set).await?;
        let result: anyhow::Result<()> = async {
            sqlx::query!("UPDATE albums SET cover_path = $2 WHERE id = $1", album, path).execute(&mut *tx).await?;
            sqlx::query!("UPDATE tracks SET album_id = $2 WHERE id = $1", track, album).execute(&mut *tx).await?;
            tx.commit().await?;
            Ok(())
        }
        .await;
        if let Err(error) = result {
            self.storage.delete_cover(&path).await;
            return Err(error);
        }
        Ok(Outcome::Saved)
    }

    async fn artist_image(&self, artist: Uuid) -> anyhow::Result<Outcome> {
        let row =
            sqlx::query!("SELECT name, image_path FROM artists WHERE id = $1", artist).fetch_optional(&self.db).await?;
        let Some(row) = row else { return Ok(Outcome::Skipped) };
        if self.image_exists(row.image_path.as_deref()).await {
            return Ok(Outcome::Skipped);
        }

        let Some(bytes) = self.deezer.artist_image(&row.name).await? else { return Ok(Outcome::NotFound) };
        if bytes.is_empty() {
            return Ok(Outcome::NotFound);
        }
        let set = covers::renditions(bytes).await?;
        let path = self.storage.save_renditions(ARTIST_IMAGE_DIRECTORY, Uuid::now_v7(), &set).await?;

        let updated = sqlx::query(
            "UPDATE artists SET image_path=$2 WHERE id=$1 AND image_path IS NOT DISTINCT FROM $3 AND name=$4",
        )
        .bind(artist)
        .bind(&path)
        .bind(&row.image_path)
        .bind(&row.name)
        .execute(&self.db)
        .await;
        match updated {
            Ok(done) if done.rows_affected() == 1 => Ok(Outcome::Saved),
            Ok(_) => {
                self.storage.delete_cover(&path).await;
                Ok(Outcome::Skipped)
            }
            Err(error) => {
                self.storage.delete_cover(&path).await;
                Err(error.into())
            }
        }
    }

    async fn lyrics(&self, track: Uuid) -> anyhow::Result<Outcome> {
        #[derive(sqlx::FromRow)]
        struct Row {
            title: String,
            duration_seconds: i32,
            artist_name: String,
            album_title: Option<String>,
            content_hash: String,
            manual: bool,
        }
        let row = sqlx::query_as::<_, Row>(
            "SELECT t.title, t.duration_seconds, t.content_hash, ar.name AS artist_name, al.title AS album_title,
                      EXISTS (SELECT 1 FROM track_lyrics l WHERE l.track_id = t.id AND l.source=1) AS manual
               FROM tracks t JOIN artists ar ON ar.id = t.artist_id LEFT JOIN albums al ON al.id = t.album_id
               WHERE t.id = $1",
        )
        .bind(track)
        .fetch_optional(&self.db)
        .await?;
        let Some(row) = row.filter(|row| !row.manual) else { return Ok(Outcome::Skipped) };

        let query = LyricsQuery {
            title: row.title,
            artist: row.artist_name,
            album: row.album_title,
            duration_seconds: row.duration_seconds,
        };
        let found = self.lyrics_providers.lookup(&query).await?;
        let Some(found) = found.best else {
            return Ok(if found.instrumental { Outcome::Instrumental } else { Outcome::NotFound });
        };
        save_lyrics(&self.db, track, &query, &row.content_hash, &found).await
    }
}

async fn save_lyrics(
    db: &PgPool,
    track: Uuid,
    query: &LyricsQuery,
    hash: &str,
    found: &Candidate,
) -> anyhow::Result<Outcome> {
    // The network is finished. Lock the identity only for the short write transaction.
    let mut tx = db.begin().await?;
    let unchanged: Option<Uuid> = sqlx::query_scalar(
        "SELECT t.id FROM tracks t JOIN artists ar ON ar.id=t.artist_id
             LEFT JOIN albums al ON al.id=t.album_id
             WHERE t.id=$1 AND t.title=$2 AND ar.name=$3 AND t.duration_seconds=$4 AND t.content_hash=$5
               AND al.title IS NOT DISTINCT FROM $6 FOR SHARE OF t,ar",
    )
    .bind(track)
    .bind(&query.title)
    .bind(&query.artist)
    .bind(query.duration_seconds)
    .bind(hash)
    .bind(&query.album)
    .fetch_optional(&mut *tx)
    .await?;
    if unchanged.is_none() {
        return Ok(Outcome::Skipped);
    }
    let saved = sqlx::query(
            "INSERT INTO track_lyrics (track_id,plain,synced,source,updated_at,provider,source_format,original_lyrics,attribution,match_exact,match_distance_ms)
             VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11)
             ON CONFLICT (track_id) DO UPDATE SET plain=EXCLUDED.plain,synced=EXCLUDED.synced,
                source=EXCLUDED.source,updated_at=EXCLUDED.updated_at,provider=EXCLUDED.provider,
                source_format=EXCLUDED.source_format,original_lyrics=EXCLUDED.original_lyrics,attribution=EXCLUDED.attribution,
                match_exact=EXCLUDED.match_exact,match_distance_ms=EXCLUDED.match_distance_ms
             WHERE track_lyrics.source<>1
               AND (EXCLUDED.match_exact,EXCLUDED.quality,-EXCLUDED.match_distance_ms)
                   > (track_lyrics.match_exact,track_lyrics.quality,-track_lyrics.match_distance_ms)
               AND char_length(regexp_replace(EXCLUDED.plain,'[[:space:][:punct:]]','','g'))*10
                   >=char_length(regexp_replace(track_lyrics.plain,'[[:space:][:punct:]]','','g'))*7",
        )
        .bind(track)
        .bind(&found.parsed.plain)
        .bind(sqlx::types::Json(&found.parsed.lines))
        .bind(LyricsSource::Provider as i32)
        .bind(Utc::now())
        .bind(found.provider).bind(&found.format).bind(&found.original).bind(&found.attribution)
        .bind(found.exact).bind(found.duration_difference)
        .execute(&mut *tx)
        .await?;
    tx.commit().await?;
    Ok(if saved.rows_affected() == 1 { Outcome::Saved } else { Outcome::Skipped })
}

pub fn spawn(
    enrichment: Enrichment,
    queue: EnrichmentQueue,
    mut requests: mpsc::Receiver<Uuid>,
    cancel: CancellationToken,
) -> Vec<tokio::task::JoinHandle<()>> {
    let wake = Arc::new(tokio::sync::Notify::new());
    let mut handles = Vec::new();
    let signal = Arc::clone(&wake);
    let stop = cancel.clone();
    handles.push(tokio::spawn(async move {
        loop {
            tokio::select! {
                () = stop.cancelled() => return,
                track = requests.recv() => match track {
                    Some(track) => { queue.finished(track); signal.notify_waiters(); }
                    None => return,
                }
            }
        }
    }));
    for kind in ["cover", "artist", "lyrics"] {
        let (enrichment, wake, cancel) = (enrichment.clone(), Arc::clone(&wake), cancel.clone());
        handles.push(tokio::spawn(async move {
            let mut next_seed = tokio::time::Instant::now() + BACKFILL_DELAY;
            let mut progress = EnrichmentProgress::new(kind);
            loop {
                progress.report_if_due();
                if cancel.is_cancelled() { return; }
                if tokio::time::Instant::now() >= next_seed {
                    let delay = match super::enrichment_jobs::seed(&enrichment.db, kind).await {
                        Ok(queued) => {
                            if queued > 0 {
                                tracing::info!(kind, queued, "Discovered metadata enrichment jobs");
                            }
                            if queued == 500 { Duration::from_secs(5) } else { Duration::from_secs(86_400) }
                        }
                        Err(error) => { tracing::error!(kind, %error, retry_after_secs = 30, "Metadata enrichment discovery failed"); Duration::from_secs(30) }
                    };
                    next_seed = tokio::time::Instant::now() + delay;
                }
                let job = match super::enrichment_jobs::claim(&enrichment.db, kind).await {
                    Ok(job) => job,
                    Err(error) => { tracing::error!(kind, %error, "Cannot claim metadata enrichment job; retrying later"); None }
                };
                let Some(job) = job else {
                    tokio::select! {
                        () = cancel.cancelled() => return,
                        () = wake.notified() => {},
                        () = tokio::time::sleep(next_seed.saturating_duration_since(tokio::time::Instant::now()).min(Duration::from_secs(30))) => {},
                    }
                    continue;
                };
                let result = tokio::select! {
                    () = cancel.cancelled() => return,
                    result = async {
                        match kind {
                            "cover" => enrichment.track_cover(job.entity_id).await,
                            "artist" => enrichment.artist_image(job.entity_id).await,
                            _ => enrichment.lyrics(job.entity_id).await,
                        }
                    } => result,
                };
                let skipped = matches!(result, Ok(Outcome::Skipped));
                let (outcome, error) = match result {
                    Ok(Outcome::Saved) => ("saved", None),
                    Ok(Outcome::Skipped) => ("skipped", None),
                    Ok(Outcome::NotFound) => ("not_found", None),
                    Ok(Outcome::Instrumental) => ("instrumental", None),
                    Err(error) => {
                        tracing::warn!(kind, entity_id = %job.entity_id, attempt = job.attempts,
                            retry_after_secs = super::enrichment_jobs::retry_seconds(job.attempts, job.entity_id),
                            error = %format!("{error:#}"), "Metadata enrichment failed; scheduling retry");
                        ("failed", Some(format!("{error:#}").chars().take(2000).collect()))
                    }
                };
                if let Err(error) = super::enrichment_jobs::finish(&enrichment.db, kind, &job, outcome, error).await {
                    tracing::error!(kind, entity_id = %job.entity_id, %error,
                        "Cannot persist metadata enrichment outcome; job will retry when its lease expires");
                } else {
                    tracing::debug!(kind, entity_id = %job.entity_id, attempt = job.attempts, outcome,
                        "Metadata enrichment job finished");
                    progress.record(outcome);
                }
                if !skipped && kind != "lyrics" && pause(&cancel, ARTIST_PAUSE).await { return; }
            }
        }));
    }
    handles
}

struct EnrichmentProgress {
    kind: &'static str,
    reported: std::time::Instant,
    processed: u64,
    saved: u64,
    failed: u64,
    not_found: u64,
    skipped: u64,
    instrumental: u64,
}

impl EnrichmentProgress {
    fn new(kind: &'static str) -> Self {
        Self {
            kind,
            reported: std::time::Instant::now(),
            processed: 0,
            saved: 0,
            failed: 0,
            not_found: 0,
            skipped: 0,
            instrumental: 0,
        }
    }

    fn record(&mut self, outcome: &str) {
        self.processed += 1;
        match outcome {
            "saved" => self.saved += 1,
            "failed" => self.failed += 1,
            "not_found" => self.not_found += 1,
            "instrumental" => self.instrumental += 1,
            _ => self.skipped += 1,
        }
    }

    fn report_if_due(&mut self) {
        if self.reported.elapsed() >= Duration::from_secs(30) {
            self.report();
        }
    }

    fn report(&mut self) {
        if self.processed > 0 {
            tracing::info!(
                kind = self.kind,
                processed = self.processed,
                saved = self.saved,
                failed = self.failed,
                not_found = self.not_found,
                skipped = self.skipped,
                instrumental = self.instrumental,
                interval_secs = self.reported.elapsed().as_secs(),
                "Metadata enrichment summary"
            );
            self.processed = 0;
            self.saved = 0;
            self.failed = 0;
            self.not_found = 0;
            self.skipped = 0;
            self.instrumental = 0;
        }
        self.reported = std::time::Instant::now();
    }
}

impl Drop for EnrichmentProgress {
    fn drop(&mut self) {
        self.report();
    }
}

async fn pause(cancel: &CancellationToken, how_long: Duration) -> bool {
    tokio::select! {
        () = cancel.cancelled() => true,
        () = tokio::time::sleep(how_long) => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wakeups_are_deduplicated_until_received_and_can_retry_after_overflow() {
        let (queue, mut requests) = EnrichmentQueue::new();
        let track = Uuid::now_v7();
        assert!(queue.try_enqueue(track));
        assert!(!queue.try_enqueue(track));
        assert_eq!(requests.try_recv().unwrap(), track);
        queue.finished(track);
        assert!(queue.try_enqueue(track));

        for _ in 1..CAPACITY {
            assert!(queue.try_enqueue(Uuid::now_v7()));
        }
        let retry = Uuid::now_v7();
        assert!(!queue.try_enqueue(retry));
        queue.finished(requests.try_recv().unwrap());
        assert!(queue.try_enqueue(retry));
    }

    #[sqlx::test(migrations = "../../../db/migrations")]
    #[cfg_attr(not(feature = "integration-tests"), ignore = "requires local PostgreSQL and ffmpeg")]
    async fn import_with_a_full_channel_leaves_new_artist_and_track_jobs_claimable(db: PgPool) -> anyhow::Result<()> {
        use crate::integrations::enrichment_jobs::claim;
        use crate::transcode::TranscodeQueue;
        use crate::upload::{UploadMode, Uploads};

        let root = tempfile::tempdir()?;
        let audio = root.path().join("song.flac");
        let status = tokio::process::Command::new(media::ffmpeg::EXECUTABLE)
            .args(["-nostdin", "-loglevel", "error", "-f", "lavfi", "-i", "sine=duration=2"])
            .args(["-metadata", "artist=New Artist", "-metadata", "title=Song"])
            .arg(&audio)
            .status()
            .await?;
        anyhow::ensure!(status.success());

        let (enrichment, requests) = EnrichmentQueue::new();
        for _ in 0..CAPACITY {
            assert!(enrichment.try_enqueue(Uuid::now_v7()));
        }
        let uploads = Uploads {
            db: db.clone(),
            storage: Storage::open(root.path())?,
            transcodes: TranscodeQueue::new().0,
            hashes: Default::default(),
            enrichment,
        };
        let file = tokio::fs::File::open(audio).await?;
        let track = uploads.upload_single(Uuid::nil(), "song.flac", None, file, UploadMode::Default).await?;
        assert_eq!(requests.len(), CAPACITY);
        let artist: Uuid = sqlx::query_scalar("SELECT id FROM artists WHERE name='New Artist'").fetch_one(&db).await?;
        for (kind, id) in [("artist", artist), ("cover", track.id), ("lyrics", track.id)] {
            assert_eq!(claim(&db, kind).await?.unwrap().entity_id, id);
            assert!(claim(&db, kind).await?.is_none());
        }
        Ok(())
    }

    #[sqlx::test(migrations = "../../../db/migrations")]
    #[cfg_attr(not(feature = "integration-tests"), ignore = "requires local PostgreSQL")]
    async fn lyric_upgrades_preserve_manual_edits_and_reject_stale_recordings(db: PgPool) -> anyhow::Result<()> {
        let artist = Uuid::now_v7();
        let track = Uuid::now_v7();
        sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
            .bind(artist)
            .execute(&db)
            .await?;
        sqlx::query("INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,mime_type,file_size,content_hash,created_at) VALUES ($1,'Song','song',$2,180,'music/test.mp3','test.mp3','audio/mpeg',100,'hash',now())").bind(track).bind(artist).execute(&db).await?;
        let query = LyricsQuery { title: "Song".into(), artist: "Artist".into(), album: None, duration_seconds: 180 };
        let mut found = Candidate {
            parsed: crate::catalog::lyrics::parse_format("Hello world", "plain", 180000)?,
            provider: "Test",
            format: "plain".into(),
            original: "Hello world".into(),
            attribution: serde_json::json!({}),
            exact: true,
            duration_difference: 0,
        };
        assert_eq!(save_lyrics(&db, track, &query, "hash", &found).await?, Outcome::Saved);
        found.parsed = crate::catalog::lyrics::parse_format("[00:01]<00:01>Hello <00:02>world<00:03>", "lrc", 180000)?;
        assert_eq!(save_lyrics(&db, track, &query, "hash", &found).await?, Outcome::Saved);
        let dto = crate::catalog::lyrics::get(&db, track).await?.unwrap();
        assert_eq!(dto.sync_type, "word");
        assert_eq!(dto.lines[0].words.len(), 2);
        crate::catalog::lyrics::replace(&db, track, Some("Manual text")).await?;
        assert_eq!(save_lyrics(&db, track, &query, "hash", &found).await?, Outcome::Skipped);
        assert_eq!(crate::catalog::lyrics::get(&db, track).await?.unwrap().plain, "Manual text");
        assert_eq!(save_lyrics(&db, track, &query, "different-hash", &found).await?, Outcome::Skipped);
        Ok(())
    }

    #[sqlx::test(migrations = "../../../db/migrations")]
    #[cfg_attr(not(feature = "integration-tests"), ignore = "requires local PostgreSQL and ffmpeg")]
    async fn embedded_art_repairs_old_tracks_and_missing_files_without_replacing_existing_art(
        db: PgPool,
    ) -> anyhow::Result<()> {
        let root = std::env::temp_dir().join(format!("caimack-enrichment-{}", Uuid::now_v7()));
        let storage = Storage::open(&root)?;
        let audio = root.join("music/test.flac");
        let image = root.join("image.png");
        assert!(
            std::process::Command::new("ffmpeg")
                .args([
                    "-nostdin",
                    "-hide_banner",
                    "-loglevel",
                    "error",
                    "-f",
                    "lavfi",
                    "-i",
                    "anullsrc=r=44100:cl=stereo",
                    "-t",
                    "1",
                    "-y"
                ])
                .arg(&audio)
                .status()?
                .success()
        );
        assert!(
            std::process::Command::new("ffmpeg")
                .args([
                    "-nostdin",
                    "-hide_banner",
                    "-loglevel",
                    "error",
                    "-f",
                    "lavfi",
                    "-i",
                    "color=c=red:s=32x32",
                    "-frames:v",
                    "1",
                    "-y"
                ])
                .arg(&image)
                .status()?
                .success()
        );
        media::tags::write(
            &audio,
            &media::tags::AudioTags {
                title: "Song".into(),
                artists: vec!["Artist".into()],
                album_artists: vec![],
                album: Some("Old Album".into()),
                genre: None,
                year: None,
                track_number: None,
                disc_number: None,
                cover: Some(std::fs::read(&image)?),
                lyrics: None,
            },
        )?;
        let artist = Uuid::now_v7();
        let track = Uuid::now_v7();
        sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
            .bind(artist)
            .execute(&db)
            .await?;
        sqlx::query("INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,mime_type,file_size,content_hash,created_at)
            VALUES ($1,'Song','song',$2,1,'music/test.flac','test.flac','audio/flac',100,'hash',now())")
            .bind(track).bind(artist).execute(&db).await?;
        let enrichment = Enrichment {
            db: db.clone(),
            storage: storage.clone(),
            deezer: Deezer::new("http://127.0.0.1:9"),
            lyrics_providers: LyricsProviders::new(super::super::lrclib::Lrclib::new("http://127.0.0.1:9"), None),
        };
        assert_eq!(enrichment.track_cover(track).await?, Outcome::Saved);
        let path: String =
            sqlx::query_scalar("SELECT cover_path FROM albums WHERE id=(SELECT album_id FROM tracks WHERE id=$1)")
                .bind(track)
                .fetch_one(&db)
                .await?;
        assert!(storage.existing(&path).await.is_some());
        assert_eq!(enrichment.track_cover(track).await?, Outcome::Skipped);
        storage.delete_cover(&path).await;
        assert_eq!(enrichment.track_cover(track).await?, Outcome::Saved);
        std::fs::remove_dir_all(root)?;
        Ok(())
    }
}
