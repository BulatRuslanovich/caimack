// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::HashSet;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use futures_util::FutureExt;
use sqlx::{PgPool, QueryBuilder};
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use crate::library::settings::AudioQuality;
use crate::storage::{AudioSource, Storage};

const URGENT_CAPACITY: usize = 128;
const WARMUP_CAPACITY: usize = 512;
const BACKFILL_DELAY: Duration = Duration::from_secs(30);
const BACKFILL_BATCH: usize = 8;
const BACKFILL_PAUSE: Duration = Duration::from_secs(5);

pub const WARMUP_QUALITIES: [AudioQuality; 2] = [AudioQuality::Low, AudioQuality::Normal];

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct TranscodeRequest {
    pub track_id: Uuid,
    pub cache_hash: String,
    pub quality: AudioQuality,
}

impl TranscodeRequest {
    fn variant_key(&self) -> String {
        format!("{}:{}", self.cache_hash, self.quality.slug())
    }

    // A tag export changes the file hash but preserves the HLS cache identity.
    // Read the latest path and file hash for the publication check.
    async fn source(&self, db: &mut sqlx::PgConnection) -> sqlx::Result<Option<(String, String, i32)>> {
        sqlx::query_as(
            "SELECT file_path, content_hash, duration_seconds FROM readable_tracks
             WHERE id = $1 AND COALESCE(media_cache_hash, content_hash) = $2 FOR SHARE",
        )
        .bind(self.track_id)
        .bind(&self.cache_hash)
        .fetch_optional(db)
        .await
    }
}

pub fn worthwhile(quality: AudioQuality, codec: Option<&str>, source_kbps: Option<i32>) -> bool {
    let Some(kbps) = quality.hls_kbps() else { return false };
    media::formats::is_lossless(codec) || source_kbps.is_none_or(|source| i64::from(kbps) < i64::from(source))
}

pub fn warmup_for(track_id: Uuid, cache_hash: &str, codec: Option<&str>, kbps: Option<i32>) -> Vec<TranscodeRequest> {
    WARMUP_QUALITIES
        .into_iter()
        .filter(|&quality| worthwhile(quality, codec, kbps))
        .map(|quality| TranscodeRequest { track_id, cache_hash: cache_hash.to_owned(), quality })
        .collect()
}

#[derive(Clone)]
pub struct TranscodeQueue {
    urgent: mpsc::Sender<TranscodeRequest>,
    warmup: mpsc::Sender<TranscodeRequest>,
    urgent_keys: Arc<Mutex<HashSet<TranscodeRequest>>>,
    warmup_keys: Arc<Mutex<HashSet<TranscodeRequest>>>,
}

pub struct TranscodeReceivers {
    urgent: mpsc::Receiver<TranscodeRequest>,
    warmup: mpsc::Receiver<TranscodeRequest>,
}

impl TranscodeQueue {
    pub fn new() -> (Self, TranscodeReceivers) {
        let (urgent, urgent_rx) = mpsc::channel(URGENT_CAPACITY);
        let (warmup, warmup_rx) = mpsc::channel(WARMUP_CAPACITY);
        let queue = Self { urgent, warmup, urgent_keys: Arc::default(), warmup_keys: Arc::default() };
        (queue, TranscodeReceivers { urgent: urgent_rx, warmup: warmup_rx })
    }

    /// True if this rendition is queued or being encoded, including a previous request.
    pub(crate) fn ensure_urgent(&self, request: TranscodeRequest) -> bool {
        let Ok(mut keys) = self.urgent_keys.lock() else { return false };
        if !self.urgent.is_closed() && keys.contains(&request) {
            return true;
        }
        let Ok(permit) = self.urgent.try_reserve() else {
            return !self.warmup.is_closed() && self.warmup_keys.lock().is_ok_and(|keys| keys.contains(&request));
        };
        keys.insert(request.clone());
        permit.send(request);
        true
    }

    pub fn try_enqueue_warmup(&self, request: TranscodeRequest) -> bool {
        self.warmup.try_reserve().is_ok_and(|permit| enqueue(permit, &self.warmup_keys, request))
    }
}

fn enqueue(
    permit: mpsc::Permit<'_, TranscodeRequest>,
    keys: &Mutex<HashSet<TranscodeRequest>>,
    request: TranscodeRequest,
) -> bool {
    let Ok(mut queued) = keys.lock() else { return false };
    if !queued.insert(request.clone()) {
        return false;
    }
    permit.send(request);
    true
}

fn finished(keys: &Mutex<HashSet<TranscodeRequest>>, request: &TranscodeRequest) {
    if let Ok(mut queued) = keys.lock() {
        queued.remove(request);
    }
}

pub fn spawn(
    db: PgPool,
    storage: Storage,
    queue: TranscodeQueue,
    receivers: TranscodeReceivers,
    cancel: CancellationToken,
) -> Vec<tokio::task::JoinHandle<()>> {
    let workers = crate::background::capacity();
    let warmup_workers = if storage.hls.config.warmup { (workers - 1).max(1) } else { 0 };
    // Only HLS writers wait for cleanup. API startup and original streams do not.
    let disk = storage.clone();
    let startup = async move {
        if let Err(error) = tokio::task::spawn_blocking(move || {
            media::ffmpeg::cleanup_partial_hls(&disk.resolve(crate::storage::HLS_DIRECTORY)?)?;
            anyhow::Ok(())
        })
        .await
        .map_err(anyhow::Error::from)
        .and_then(|result| result)
        {
            tracing::warn!(%error, "Could not clean up interrupted HLS renditions");
        }
    }
    .shared();
    let running: Arc<Mutex<HashSet<String>>> = Arc::default();
    let warmup = Arc::new(tokio::sync::Mutex::new(receivers.warmup));

    let mut handles = Vec::new();
    let urgent_keys = Arc::clone(&queue.urgent_keys);
    let mut urgent = receivers.urgent;
    let (storage_u, running_u, cancel_u) = (storage.clone(), Arc::clone(&running), cancel.clone());
    let db_u = db.clone();
    let startup_u = startup.clone();
    handles.push(tokio::spawn(async move {
        startup_u.await;
        loop {
            let request = tokio::select! {
                () = cancel_u.cancelled() => break,
                request = urgent.recv() => request,
            };
            let Some(request) = request else { break };
            transcode(&db_u, &storage_u, &running_u, &request, true, &cancel_u).await;
            finished(&urgent_keys, &request);
        }
    }));

    for _ in 0..warmup_workers {
        let (storage, running, cancel, warmup) =
            (storage.clone(), Arc::clone(&running), cancel.clone(), Arc::clone(&warmup));
        let keys = Arc::clone(&queue.warmup_keys);
        let db = db.clone();
        let startup = startup.clone();
        handles.push(tokio::spawn(async move {
            startup.await;
            loop {
                let request = tokio::select! {
                    () = cancel.cancelled() => break,
                    request = async { warmup.lock().await.recv().await } => request,
                };
                let Some(request) = request else { break };
                transcode(&db, &storage, &running, &request, false, &cancel).await;
                finished(&keys, &request);
            }
        }));
    }

    if storage.hls.config.warmup {
        handles.push(tokio::spawn(backfill(db, storage, queue, cancel)));
    }
    tracing::info!(urgent_workers = 1, warmup_workers, heavy_job_limit = workers, "HLS transcoding workers started");
    handles
}

#[tracing::instrument(
    name = "transcode", level = "error", skip_all,
    fields(track_id = %request.track_id, cache_hash = %request.cache_hash, quality = request.quality.slug())
)]
async fn transcode(
    db: &PgPool,
    storage: &Storage,
    running: &Mutex<HashSet<String>>,
    request: &TranscodeRequest,
    on_demand: bool,
    cancel: &CancellationToken,
) {
    // Distinct tracks may share a cache destination. Only one worker can publish it.
    let key = request.variant_key();
    if !running.lock().is_ok_and(|mut set| set.insert(key.clone())) {
        return;
    }

    let outcome = async {
        let Some(bitrate) = request.quality.hls_kbps() else { return Ok(()) };
        let permit = tokio::select! {
            () = cancel.cancelled() => return Ok(()),
            permit = crate::background::permit() => permit?,
        };
        if storage.hls_variant_ready(&request.cache_hash, request.quality).await? {
            return Ok(());
        }
        let target = storage.hls_variant_dir(&request.cache_hash, request.quality)?;
        let mut reading = db.begin().await?;
        let Some((path, hash, duration)) = request.source(&mut reading).await? else { return Ok(()) };
        let source = AudioSource::open(storage, &path, reading).await?;
        let Some(file) = source.reader()? else {
            tracing::warn!("HLS transcoding skipped: source file is missing; check the music folder mount");
            return Ok(());
        };
        let Some(_reservation) = storage.reserve_hls(bitrate, duration, on_demand).await? else {
            tracing::debug!("Insufficient free space for HLS rendition");
            return Ok(());
        };
        let started = Instant::now();
        tracing::debug!(bitrate_kbps = bitrate, "HLS transcoding started");
        let stop = cancel.child_token();
        let encode = media::ffmpeg::prepare_hls(file, &target, bitrate, duration, &stop);
        tokio::pin!(encode);
        let result = loop {
            tokio::select! {
                result = &mut encode => break result?,
                () = tokio::time::sleep(Duration::from_secs(1)) => {
                    if !storage.hls_space_available().await? {
                        stop.cancel();
                        encode.await?;
                        tracing::warn!("Stopped HLS encoding to preserve free disk space");
                        return Ok(());
                    }
                }
            }
        };
        drop(permit);
        if let media::ffmpeg::HlsOutcome::Ready(prepared) = result {
            if !storage.hls_space_available().await? {
                return Ok(());
            }
            let mut writing = db.begin().await?;
            if !source.lock_current(&mut writing, request.track_id, &hash).await? || cancel.is_cancelled() {
                tracing::debug!("Discarding stale or cancelled HLS rendition");
                return Ok(());
            }
            prepared.publish(&target).await?;
            writing.commit().await?;
            tracing::debug!(elapsed_ms = started.elapsed().as_millis() as u64, "HLS rendition prepared");
        }
        anyhow::Ok(())
    }
    .await;

    if let Err(error) = outcome {
        tracing::error!(error = %format!("{error:#}"), "HLS transcoding failed");
    }
    if let Ok(mut set) = running.lock() {
        set.remove(&key);
    }
}

async fn backfill(db: PgPool, storage: Storage, queue: TranscodeQueue, cancel: CancellationToken) {
    tokio::select! {
        () = cancel.cancelled() => return,
        () = tokio::time::sleep(BACKFILL_DELAY) => {}
    }

    if let Err(error) = schedule_warmup(&db, &storage, &queue, &cancel).await {
        tracing::error!(%error, "HLS cache warmup discovery failed; playback can still request transcoding");
    }
}

async fn schedule_warmup(
    db: &PgPool,
    storage: &Storage,
    queue: &TranscodeQueue,
    cancel: &CancellationToken,
) -> anyhow::Result<()> {
    const PAGE_SIZE: i64 = 256;
    let mut after = None;
    let mut scheduled = 0;
    while !cancel.is_cancelled() {
        if !storage.can_warm_up_hls().await? {
            break;
        }
        let mut query = QueryBuilder::new(
            "SELECT id, COALESCE(media_cache_hash,content_hash), codec, bitrate_kbps FROM readable_tracks",
        );
        if let Some(after) = after {
            query.push(" WHERE id > ").push_bind(after);
        }
        query.push(" ORDER BY id LIMIT ").push_bind(PAGE_SIZE);
        let tracks: Vec<(Uuid, String, Option<String>, Option<i32>)> = query.build_query_as().fetch_all(db).await?;
        let Some(last) = tracks.last() else { break };
        after = Some(last.0);
        let disk = storage.clone();
        let pending = tokio::task::spawn_blocking(move || {
            tracks
                .into_iter()
                .flat_map(|(id, hash, codec, rate)| warmup_for(id, &hash, codec.as_deref(), rate))
                .filter(|request| match disk.check_variant(&request.cache_hash, request.quality) {
                    Ok(ready) => !ready,
                    Err(error) => {
                        tracing::warn!(%error, hash = %request.cache_hash, "Cannot check HLS rendition");
                        false
                    }
                })
                .collect::<Vec<_>>()
        })
        .await?;
        for request in pending {
            if scheduled == BACKFILL_BATCH {
                tokio::select! {
                    () = cancel.cancelled() => return Ok(()),
                    () = tokio::time::sleep(BACKFILL_PAUSE) => {}
                }
                if !storage.can_warm_up_hls().await? {
                    return Ok(());
                }
                scheduled = 0;
            }
            let permit = tokio::select! {
                () = cancel.cancelled() => return Ok(()),
                permit = queue.warmup.reserve() => permit?,
            };
            if !storage.hls_variant_ready(&request.cache_hash, request.quality).await?
                && enqueue(permit, &queue.warmup_keys, request)
            {
                scheduled += 1;
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lossy_source_at_or_below_the_variant_is_not_transcoded() {
        assert!(!worthwhile(AudioQuality::Normal, Some("mp3"), Some(128)));
    }

    #[test]
    fn lossless_is_always_transcoded() {
        assert!(worthwhile(AudioQuality::Normal, Some("flac"), Some(100)));
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn warmup_discovers_eligible_tracks_beyond_the_first_page(db: PgPool) -> anyhow::Result<()> {
        let root = std::env::temp_dir().join(format!("caimack-warmup-{}", Uuid::now_v7()));
        let storage = Storage::open_with_hls(&root, crate::config::HlsConfig { warmup: true, min_free_bytes: 0 })?;
        let artist = Uuid::now_v7();
        sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
            .bind(artist)
            .execute(&db)
            .await?;
        sqlx::query(
            "INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,
            original_file_name,mime_type,file_size,content_hash,created_at,codec,bitrate_kbps,media_cache_hash)
            SELECT lpad(to_hex(n),32,'0')::uuid,'Song','song',$1,10,n::text,n::text,'audio/mpeg',1,n::text,now(),
            'mp3',CASE WHEN n IN (0,256) THEN 96 ELSE 64 END,CASE WHEN n=256 THEN 'original' END
            FROM generate_series(0,256) n",
        )
        .bind(artist)
        .execute(&db)
        .await?;
        let (queue, mut receivers) = TranscodeQueue::new();
        schedule_warmup(&db, &storage, &queue, &CancellationToken::new()).await?;
        for (n, hash) in [(0, "0"), (256, "original")] {
            assert_eq!(
                receivers.warmup.try_recv()?,
                TranscodeRequest { track_id: Uuid::from_u128(n), cache_hash: hash.into(), quality: AudioQuality::Low }
            );
        }
        assert!(receivers.warmup.try_recv().is_err());
        std::fs::remove_dir_all(root)?;
        Ok(())
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn queued_source_survives_tag_export_but_never_switches_tracks(db: PgPool) -> anyhow::Result<()> {
        let mut tx = db.begin().await?;
        let id = Uuid::now_v7();
        let artist = Uuid::now_v7();
        sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
            .bind(artist)
            .execute(&mut *tx)
            .await?;
        sqlx::query(
            "INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,
             original_file_name,mime_type,file_size,content_hash,created_at)
             VALUES ($1,'Song','song',$2,10,'library/song.mp3','song.mp3','audio/mpeg',1,'original',now())",
        )
        .bind(id)
        .bind(artist)
        .execute(&mut *tx)
        .await?;
        let request = TranscodeRequest { track_id: id, cache_hash: "original".into(), quality: AudioQuality::Low };
        assert_eq!(request.source(&mut tx).await?, Some(("library/song.mp3".into(), "original".into(), 10)));

        sqlx::query("UPDATE tracks SET media_cache_hash=content_hash, content_hash='tagged' WHERE id=$1")
            .bind(id)
            .execute(&mut *tx)
            .await?;
        assert_eq!(request.source(&mut tx).await?, Some(("library/song.mp3".into(), "tagged".into(), 10)));
        let wrong_key = TranscodeRequest { cache_hash: "tagged".into(), ..request };
        assert!(wrong_key.source(&mut tx).await?.is_none());

        // The original file can now be imported again under a different track ID.
        sqlx::query(
            "INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,
             original_file_name,mime_type,file_size,content_hash,created_at)
             VALUES (gen_random_uuid(),'Copy','copy',$1,10,'music/copy.mp3','copy.mp3','audio/mpeg',1,'original',now())",
        )
        .bind(artist)
        .execute(&mut *tx)
        .await?;
        assert_eq!(request.source(&mut tx).await?, Some(("library/song.mp3".into(), "tagged".into(), 10)));

        // A scanner rejection must hide the track even if its cache hash still matches.
        sqlx::query(
            "INSERT INTO library_files(path,size_bytes,modified_at,content_hash,track_id,status,scanned_at)
             VALUES ('song.mp3',1,now(),'tagged',$1,5,now())",
        )
        .bind(id)
        .execute(&mut *tx)
        .await?;
        assert!(request.source(&mut tx).await?.is_none());
        sqlx::query("DELETE FROM library_files WHERE track_id=$1").bind(id).execute(&mut *tx).await?;

        sqlx::query("UPDATE tracks SET content_hash='replacement', media_cache_hash=NULL WHERE id=$1")
            .bind(id)
            .execute(&mut *tx)
            .await?;
        assert!(request.source(&mut tx).await?.is_none());
        sqlx::query("DELETE FROM tracks WHERE id=$1").bind(id).execute(&mut *tx).await?;
        assert!(request.source(&mut tx).await?.is_none());
        Ok(())
    }

    #[test]
    fn duplicate_requests_are_queued_once_per_track() {
        let (queue, _receivers) = TranscodeQueue::new();
        let request =
            TranscodeRequest { track_id: Uuid::now_v7(), cache_hash: "h".to_owned(), quality: AudioQuality::Low };
        let reimport = TranscodeRequest { track_id: Uuid::now_v7(), ..request.clone() };
        assert_eq!(request.variant_key(), reimport.variant_key());
        assert!(queue.try_enqueue_warmup(request.clone()));
        assert!(!queue.try_enqueue_warmup(request));
        assert!(queue.try_enqueue_warmup(reimport));
    }
}

#[cfg(all(test, feature = "integration-tests"))]
mod playback_tests;
