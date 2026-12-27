// SPDX-License-Identifier: AGPL-3.0-only

use std::time::{Duration, Instant};

use chrono::Utc;
use media::analysis::Analysis;
use media::cues;
use media::mert;
use sqlx::PgPool;
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;
use tracing::Instrument;
use uuid::Uuid;

use crate::mert::{MertClient, TrackEmbedding};
use crate::recommendations::index::EmbeddingIndex;
use crate::storage::{AudioSource, Storage};

const STARTUP_DELAY: Duration = Duration::from_secs(20);
const POLL: Duration = Duration::from_secs(30);
const BATCH: i64 = 16;
const RETRY_FAILED_AFTER: chrono::Duration = chrono::Duration::days(7);
const PROGRESS_INTERVAL: Duration = Duration::from_secs(30);

struct Progress<'a> {
    cancel: &'a CancellationToken,
    started: Instant,
    reported: Instant,
    active: bool,
    complete: bool,
    processed: usize,
    failed: usize,
    embedded: usize,
    deferred: usize,
}

impl Progress<'_> {
    fn record(&mut self, outcome: &Outcome) {
        self.processed += 1;
        self.failed += usize::from(
            outcome.cpu.as_ref().is_some_and(|cpu| cpu.cues.is_none()) || matches!(outcome.vector, Some(Err(_))),
        );
        self.embedded += usize::from(matches!(&outcome.vector, Some(Ok(_))));
        self.deferred += usize::from(outcome.embedding_unavailable);
        if self.reported.elapsed() >= PROGRESS_INTERVAL {
            tracing::info!(
                processed = self.processed,
                failed = self.failed,
                embedded = self.embedded,
                deferred = self.deferred,
                elapsed_secs = self.started.elapsed().as_secs(),
                "Track analysis progress"
            );
            self.reported = Instant::now();
        }
    }
}

impl Drop for Progress<'_> {
    fn drop(&mut self) {
        if self.active {
            let outcome = if self.cancel.is_cancelled() {
                "cancelled"
            } else if self.complete {
                "completed"
            } else {
                "interrupted"
            };
            tracing::info!(
                outcome,
                processed = self.processed,
                failed = self.failed,
                embedded = self.embedded,
                deferred = self.deferred,
                elapsed_secs = self.started.elapsed().as_secs(),
                "Track analysis pass finished"
            );
        }
    }
}

pub fn spawn(
    db: PgPool,
    storage: Storage,
    embedder: Option<MertClient>,
    index: EmbeddingIndex,
    cancel: CancellationToken,
) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        let mut idle = None;
        let mut schedule = crate::background::Schedule::new(STARTUP_DELAY, POLL);
        while schedule.wait(&cancel).await {
            match run_pass(&db, &storage, embedder.as_ref(), &cancel, &mut idle).await {
                Ok(analysed) if analysed > 0 => index.analysis_finished(),
                Ok(_) => {}
                Err(error) => tracing::error!(error = %format!("{error:#}"), retry_after_secs = POLL.as_secs(),
                    "Track analysis pass failed; retrying later"),
            }
        }
    })
}

async fn run_pass(
    db: &PgPool,
    storage: &Storage,
    embedder: Option<&MertClient>,
    cancel: &CancellationToken,
    idle: &mut Option<(i64, Instant)>,
) -> anyhow::Result<usize> {
    // Read before selecting work so a concurrent commit cannot be missed.
    // Time-based retries and changes in file readability still need a full check.
    let revision: i64 = sqlx::query_scalar(
        "SELECT coalesce(sum(changes), 0)::bigint FROM sync_revision_counters WHERE scope='catalog'",
    )
    .fetch_one(db)
    .await?;
    if idle.is_some_and(|(previous, at)| previous == revision && at.elapsed() < Duration::from_secs(300)) {
        return Ok(0);
    }
    *idle = None;
    let mut embedder = embedder;
    let mut checked_service = false;
    let mut analysed = 0;
    let mut progress = Progress {
        cancel,
        started: Instant::now(),
        reported: Instant::now(),
        active: false,
        complete: false,
        processed: 0,
        failed: 0,
        embedded: 0,
        deferred: 0,
    };
    loop {
        let retry_before = Utc::now() - RETRY_FAILED_AFTER;
        let batch = sqlx::query!(
            r#"SELECT t.id AS "id!", t.content_hash AS "content_hash!",
                      work.cpu AS "cpu!", work.embed AS "embed!"
             FROM readable_tracks t
             LEFT JOIN track_cues c ON c.track_id = t.id
             LEFT JOIN track_embeddings e ON e.track_id = t.id
             CROSS JOIN LATERAL (
                 SELECT (c.track_id IS NULL OR c.version <> $1 OR c.source_hash <> t.content_hash
                         OR (NOT c.succeeded AND c.analyzed_at <= $4)) AS cpu,
                        ($7 AND (e.track_id IS NULL OR e.model_id <> $2 OR e.strategy <> $3
                         OR e.source_hash <> t.content_hash OR (e.succeeded AND e.dimension <> $6)
                         OR (NOT e.succeeded AND e.analyzed_at <= $4))) AS embed
             ) work
             WHERE work.cpu OR work.embed
             ORDER BY t.created_at DESC
             LIMIT $5"#,
            cues::VERSION,
            mert::MODEL_ID,
            mert::windows::STRATEGY,
            retry_before,
            BATCH,
            mert::DIMENSION as i32,
            embedder.is_some()
        )
        .fetch_all(db)
        .await?;
        if batch.is_empty() {
            // A CPU-only retry after a MERT outage is not an idle pass.
            if !progress.active {
                *idle = Some((revision, Instant::now()));
            }
            progress.complete = true;
            return Ok(analysed);
        }
        if !progress.active {
            progress.active = true;
            tracing::info!(batch_size = batch.len(), embeddings_enabled = embedder.is_some(), "Track analysis started");
        }

        if !checked_service && batch.iter().any(|track| track.embed) {
            checked_service = true;
            if let Some(client) = embedder
                && let Err(error) = client.ready().await
            {
                tracing::warn!(error = %format!("{error:#}"), retry_after_secs = POLL.as_secs(),
                    "MERT unavailable; continuing CPU analysis and deferring embeddings");
                embedder = None;
                // Reselect CPU work so an embedding-only backlog cannot hide it.
                continue;
            }
        }

        let mut retry_later = false;
        for track in batch {
            if cancel.is_cancelled() {
                return Ok(analysed);
            }
            if track.embed && embedder.is_none() {
                // These tracks are reconsidered by the CPU-only query below.
                continue;
            }
            let started = Instant::now();
            // All audio workers acquire capacity before row locks, avoiding a
            // semaphore/row-lock cycle with queued renames or metadata exports.
            let permit = tokio::select! {
                () = cancel.cancelled() => return Ok(analysed),
                permit = crate::background::permit() => permit?,
            };
            // Batch paths can become stale while earlier tracks are being analysed.
            let mut reading = db.begin().await?;
            let source: Option<String> =
                sqlx::query_scalar("SELECT file_path FROM readable_tracks WHERE id=$1 AND content_hash=$2 FOR SHARE")
                    .bind(track.id)
                    .bind(&track.content_hash)
                    .fetch_optional(&mut *reading)
                    .await?;
            let Some(path) = source else {
                continue;
            };
            let source = match AudioSource::open(storage, &path, reading).await {
                Ok(source) => source,
                Err(error) => {
                    tracing::warn!(track_id = %track.id, %error, "Cannot open track for analysis; deferring");
                    retry_later = true;
                    continue;
                }
            };
            let analysis =
                analyze(source.reader()?, embedder.filter(|_| track.embed), &path, track.cpu, permit, cancel.clone())
                    .instrument(tracing::error_span!("track_analysis", track_id = %track.id, file = %path));
            let outcome = tokio::select! {
                biased;
                () = cancel.cancelled() => return Ok(analysed),
                outcome = analysis => outcome?,
            };
            if outcome.embedding_unavailable {
                embedder = None;
            }
            if !save(db, track.id, &track.content_hash, &source, &outcome).await? {
                tracing::debug!(track_id = %track.id, "Source changed during analysis; discarding results");
                retry_later = true;
                continue;
            }
            analysed += 1;
            progress.record(&outcome);
            tracing::debug!(
                track_id = %track.id,
                elapsed_ms = started.elapsed().as_millis() as u64,
                cpu = outcome.cpu.is_some(),
                embedding = match &outcome.vector {
                    Some(Ok(_)) => "succeeded",
                    Some(Err(_)) => "failed",
                    None if outcome.embedding_unavailable => "deferred",
                    None => "kept",
                },
                "Track analysis saved"
            );
        }
        // A changed or inaccessible source still matches the batch query.
        // Do not immediately decode it again under the same catalog version.
        if retry_later {
            return Ok(analysed);
        }
    }
}

struct Outcome {
    cpu: Option<Analysis>,
    vector: Option<Result<TrackEmbedding, &'static str>>,
    embedding_unavailable: bool,
}

impl Outcome {
    fn failed(cpu: bool, embed: bool, code: &'static str) -> Self {
        Self { cpu: cpu.then(Analysis::default), vector: embed.then_some(Err(code)), embedding_unavailable: false }
    }
}

async fn analyze(
    file: Option<std::fs::File>,
    embedder: Option<&MertClient>,
    file_path: &str,
    cpu: bool,
    permit: tokio::sync::OwnedSemaphorePermit,
    cancel: CancellationToken,
) -> anyhow::Result<Outcome> {
    let embed = embedder.is_some();
    let Some(file) = file else {
        tracing::warn!(
            retry_after_days = RETRY_FAILED_AFTER.num_days(),
            "Cannot analyse track: source file is missing; check the music folder mount"
        );
        return Ok(Outcome::failed(cpu, embed, "source_missing"));
    };
    let path = std::path::PathBuf::from(file_path);
    let span = tracing::Span::current();
    let (tx, rx) = mpsc::channel(mert::windows::MAX_WINDOWS);
    let work = tokio::task::spawn_blocking(move || -> anyhow::Result<Option<Analysis>> {
        let _entered = span.enter();
        let _permit = permit;
        let mut emit = |samples| tx.blocking_send(samples).is_ok();
        if !cpu {
            media::analysis::embedding_windows(file, &path, &mut emit, || cancel.is_cancelled())?;
            return Ok(None);
        }
        let sink: Option<&mut dyn FnMut(Vec<f32>) -> bool> = if embed { Some(&mut emit) } else { None };
        media::analysis::analyze_file(file, &path, sink, || cancel.is_cancelled()).map(Some)
    });

    let mut embedding_unavailable = false;
    let vector = if let Some(client) = embedder {
        match client.embed_track(rx).await {
            Ok(Some(vector)) => Some(Ok(vector)),
            Ok(None) => Some(Err("no_audio_fragments")),
            Err(error) => {
                // Dropping the stream receiver lets decoding finish the CPU analysis.
                tracing::warn!(error = %format!("{error:#}"), retry_after_secs = POLL.as_secs(),
                    "MERT request failed; keeping CPU results and retrying embeddings later");
                embedding_unavailable = true;
                None
            }
        }
    } else {
        None
    };

    match work.await {
        Ok(Ok(cpu)) => Ok(Outcome { cpu, vector, embedding_unavailable }),
        Ok(Err(error)) => {
            tracing::warn!(error = %format!("{error:#}"), retry_after_days = RETRY_FAILED_AFTER.num_days(),
                "Cannot decode track for analysis");
            Ok(Outcome::failed(cpu, embed, "decode_failed"))
        }
        Err(error) => {
            tracing::error!(%error, "Track analysis blocking task crashed");
            Ok(Outcome::failed(cpu, embed, "decode_failed"))
        }
    }
}

fn milliseconds(seconds: f64) -> f64 {
    (seconds * 1000.0).round_ties_even() / 1000.0
}

fn hundredths(value: f64) -> f64 {
    (value * 100.0).round_ties_even() / 100.0
}

async fn save_cpu(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    track: Uuid,
    content_hash: &str,
    now: chrono::DateTime<Utc>,
    cpu: &Analysis,
) -> anyhow::Result<()> {
    let cues = cpu.cues.as_ref();
    let loudness = cpu.loudness.as_ref();
    sqlx::query!(
        "INSERT INTO track_cues (track_id, source_hash, version, succeeded, audio_start_seconds, audio_end_seconds,
                                 outro_start_seconds, tempo_bpm, waveform, loudness_lufs, true_peak_db,
                                 loudness_range_lu, musical_key, key_confidence, analyzed_at)
         VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15)
         ON CONFLICT (track_id) DO UPDATE SET
             source_hash = EXCLUDED.source_hash, version = EXCLUDED.version, succeeded = EXCLUDED.succeeded,
             audio_start_seconds = EXCLUDED.audio_start_seconds, audio_end_seconds = EXCLUDED.audio_end_seconds,
             outro_start_seconds = EXCLUDED.outro_start_seconds, tempo_bpm = EXCLUDED.tempo_bpm,
             waveform = EXCLUDED.waveform, loudness_lufs = EXCLUDED.loudness_lufs,
             true_peak_db = EXCLUDED.true_peak_db, loudness_range_lu = EXCLUDED.loudness_range_lu,
             musical_key = EXCLUDED.musical_key, key_confidence = EXCLUDED.key_confidence,
             analyzed_at = EXCLUDED.analyzed_at",
        track,
        content_hash,
        cues::VERSION,
        cues.is_some(),
        cues.map(|c| milliseconds(c.audio_start_seconds)),
        cues.map(|c| milliseconds(c.audio_end_seconds)),
        cues.map(|c| milliseconds(c.outro_start_seconds)),
        cues.and_then(|c| c.tempo_bpm),
        cues.map(|c| c.waveform.clone()),
        loudness.map(|l| hundredths(l.integrated_lufs)),
        loudness.map(|l| hundredths(l.true_peak_db)),
        loudness.and_then(|l| l.range_lu).map(hundredths),
        cpu.key.map(|k| i16::from(k.index)),
        cpu.key.map(|k| k.confidence),
        now
    )
    .execute(&mut **tx)
    .await?;

    match &cpu.fingerprint {
        Some(fingerprint) => {
            let stored: Vec<i32> = fingerprint.iter().map(|&item| i32::from_ne_bytes(item.to_ne_bytes())).collect();
            sqlx::query!(
                "INSERT INTO track_fingerprints (track_id, fingerprint) VALUES ($1, $2)
                 ON CONFLICT (track_id) DO UPDATE SET fingerprint = EXCLUDED.fingerprint",
                track,
                &stored
            )
            .execute(&mut **tx)
            .await?;
        }
        None => {
            sqlx::query!("DELETE FROM track_fingerprints WHERE track_id = $1", track).execute(&mut **tx).await?;
        }
    }
    Ok(())
}

async fn save(
    db: &PgPool,
    track: Uuid,
    content_hash: &str,
    source: &AudioSource,
    outcome: &Outcome,
) -> anyhow::Result<bool> {
    let now = Utc::now();
    let mut tx = db.begin().await?;

    // Only the current file or its stable audio identity can reuse this result.
    // Historical export hashes can belong to audio replaced since that export.
    let current: Option<(String, String)> = sqlx::query_as(
        "SELECT content_hash,file_path FROM readable_tracks WHERE id=$1 AND (content_hash=$2 OR media_cache_hash=$2) FOR UPDATE",
    )
    .bind(track)
    .bind(content_hash)
    .fetch_optional(&mut *tx)
    .await?;
    let Some((current, path)) = current else { return Ok(false) };
    if !source.matches(&path).await? {
        return Ok(false);
    }
    let content_hash = current.as_str();
    if let Some(cpu) = &outcome.cpu {
        save_cpu(&mut tx, track, content_hash, now, cpu).await?;
    }
    let Some(vector) = &outcome.vector else {
        tx.commit().await?;
        return Ok(true);
    };
    let (vector, sections, error) = match vector {
        Ok(embedding) => (embedding.vector.as_slice(), Some(embedding.sections.as_slice()), None),
        Err(code) => (&[][..], None, Some(*code)),
    };
    sqlx::query!(
        "INSERT INTO track_embeddings (track_id, vector, dimension, model_id, strategy, source_hash, succeeded, error, analyzed_at, radio_sections)
         VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10)
         ON CONFLICT (track_id) DO UPDATE SET
             vector = EXCLUDED.vector, dimension = EXCLUDED.dimension, model_id = EXCLUDED.model_id,
             strategy = EXCLUDED.strategy, source_hash = EXCLUDED.source_hash, succeeded = EXCLUDED.succeeded,
             error = EXCLUDED.error, analyzed_at = EXCLUDED.analyzed_at, radio_sections = EXCLUDED.radio_sections
         WHERE EXCLUDED.succeeded OR NOT (track_embeddings.succeeded AND track_embeddings.model_id = EXCLUDED.model_id
             AND track_embeddings.strategy = EXCLUDED.strategy AND track_embeddings.source_hash = EXCLUDED.source_hash
             AND track_embeddings.dimension = $11)",
        track,
        vector,
        i32::try_from(vector.len()).unwrap_or(0),
        mert::MODEL_ID,
        mert::windows::STRATEGY,
        content_hash,
        error.is_none(),
        error,
        now,
        sections,
        mert::DIMENSION as i32
    )
    .execute(&mut *tx)
    .await?;

    tx.commit().await?;
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(feature = "integration-tests")]
    use anyhow::Context;

    #[test]
    fn cue_seconds_keep_three_decimals() {
        assert_eq!(milliseconds(36.014_149_659_863_946), 36.014);
    }

    #[cfg(feature = "integration-tests")]
    async fn insert_track(db: &PgPool, file: &str, created_at: chrono::DateTime<Utc>) -> anyhow::Result<Uuid> {
        let artist = Uuid::now_v7();
        let track = Uuid::now_v7();
        sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,$2,$2,now())")
            .bind(artist)
            .bind(artist.to_string())
            .execute(db)
            .await?;
        sqlx::query("INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,mime_type,file_size,content_hash,created_at) VALUES ($1,'CPU','cpu',$2,1,$3,$3,'audio/flac',1,$3,$4)")
            .bind(track).bind(artist).bind(file).bind(created_at).execute(db).await?;
        Ok(track)
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn idle_check_expires_and_new_tracks_wake_analysis(db: PgPool) -> anyhow::Result<()> {
        let root = tempfile::tempdir()?;
        let storage = Storage::open(root.path())?;
        let cancel = CancellationToken::new();
        let mut idle = None;
        assert_eq!(run_pass(&db, &storage, None, &cancel, &mut idle).await?, 0);
        let first = idle.unwrap();
        assert_eq!(run_pass(&db, &storage, None, &cancel, &mut idle).await?, 0);
        assert_eq!(idle, Some(first));
        idle = Some((first.0, first.1 - Duration::from_secs(301)));
        assert_eq!(run_pass(&db, &storage, None, &cancel, &mut idle).await?, 0);
        assert!(idle.unwrap().1 >= first.1);
        insert_track(&db, "missing.flac", Utc::now()).await?;
        assert_eq!(run_pass(&db, &storage, None, &cancel, &mut idle).await?, 1);
        assert!(idle.is_none());
        Ok(())
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn replacement_hides_analysis_until_the_next_pass(db: PgPool) -> anyhow::Result<()> {
        use crate::{AppError, catalog::tracks, streaming, sync};
        use serde_json::{Value, json};

        async fn snapshot(db: &PgPool, storage: &Storage, user: Uuid) -> anyhow::Result<Value> {
            let export = sync::snapshot(db, storage, user).await?.finish().await?;
            Ok(serde_json::from_reader(export.file.into_std().await)?)
        }

        let root = tempfile::tempdir()?;
        let storage = Storage::open(root.path())?;
        let file = "music/replaced.flac";
        let path = root.path().join(file);
        let id = insert_track(&db, file, Utc::now()).await?;
        let user = Uuid::now_v7();
        sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES ($1,'offline','unused',now())")
            .bind(user)
            .execute(&db)
            .await?;
        let cancel = CancellationToken::new();
        let mut previous = Vec::new();
        for source in ["sine=frequency=440:duration=6", "sine=frequency=880:duration=5,adelay=1000"] {
            let output = tokio::process::Command::new("ffmpeg")
                .args(["-nostdin", "-v", "error", "-y", "-f", "lavfi", "-i", source])
                .arg(&path)
                .output()
                .await?;
            anyhow::ensure!(output.status.success(), "ffmpeg fixture failed: {:?}", output.stderr);
            let (size, hash) = crate::storage::hash_file(&path)?;
            sqlx::query("UPDATE tracks SET content_hash=$2, file_size=$3, duration_seconds=6 WHERE id=$1")
                .bind(id)
                .bind(&hash)
                .bind(size)
                .execute(&db)
                .await?;

            let dto = tracks::get(&db, user, id).await?;
            assert_eq!(dto.media_version, hash);
            assert!(dto.cues.is_none() && dto.loudness.is_none() && dto.key.is_none());
            assert!(matches!(streaming::waveform(&db, id).await, Err(AppError::NotFound(_))));
            let pending = snapshot(&db, &storage, user).await?;
            assert_eq!(pending["tracks"][0]["mediaVersion"], hash);
            for field in ["cues", "loudness", "key"] {
                assert!(pending["tracks"][0][field].is_null());
            }
            assert!(pending["waveforms"].get(id.to_string()).is_none());

            assert_eq!(run_pass(&db, &storage, None, &cancel, &mut None).await?, 1);
            let dto = tracks::get(&db, user, id).await?;
            assert!(dto.cues.is_some() && dto.loudness.is_some());
            let peaks = streaming::waveform(&db, id).await?;
            assert!(!peaks.is_empty());
            assert_ne!(peaks, previous);
            let ready = snapshot(&db, &storage, user).await?;
            assert_eq!(ready["tracks"][0], json!(dto));
            assert_eq!(ready["waveforms"][id.to_string()]["peaks"], json!(peaks));
            previous = peaks;
        }
        Ok(())
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn loading_model_does_not_starve_cpu_work_behind_embedding_backlog(db: PgPool) -> anyhow::Result<()> {
        use crate::mert::tests::{health, server};

        let root = std::env::temp_dir().join(format!("caimack-loading-{}", Uuid::now_v7()));
        let storage = Storage::open(&root)?;
        let now = Utc::now();
        let pending_cpu = insert_track(&db, "missing-cpu.flac", now - chrono::Duration::days(1)).await?;
        // The first batch contains only tracks that already have CPU results.
        // They must not prevent the older track from getting CPU analysis.
        for position in 0..=BATCH {
            let file = format!("missing-{position}.flac");
            let track = insert_track(&db, &file, now + chrono::Duration::seconds(position)).await?;
            sqlx::query("INSERT INTO track_cues(track_id,source_hash,version,succeeded,analyzed_at) VALUES ($1,$2,$3,true,now())")
                .bind(track).bind(&file).bind(cues::VERSION).execute(&db).await?;
        }
        let (client, task) = server(vec![(200, health("loading"))]).await;
        let cancel = CancellationToken::new();
        assert_eq!(run_pass(&db, &storage, Some(&client), &cancel, &mut None).await?, 1);
        assert_eq!(task.await?, ["GET /health HTTP/1.1"]);
        let succeeded: bool = sqlx::query_scalar("SELECT succeeded FROM track_cues WHERE track_id=$1")
            .bind(pending_cpu)
            .fetch_one(&db)
            .await?;
        assert!(!succeeded, "the missing file should receive a CPU analysis result");
        let embeddings: i64 = sqlx::query_scalar("SELECT count(*) FROM track_embeddings").fetch_one(&db).await?;
        assert_eq!(embeddings, 0, "loading must not be saved as a per-track failure");
        std::fs::remove_dir_all(root)?;
        Ok(())
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn cold_start_keeps_cpu_results_and_old_embedding_then_retries_next_pass(db: PgPool) -> anyhow::Result<()> {
        use crate::mert::tests::{health, server, window_vectors};
        use serde_json::json;

        let root = std::env::temp_dir().join(format!("caimack-cold-{}", Uuid::now_v7()));
        let storage = Storage::open(&root)?;
        let output = tokio::process::Command::new("ffmpeg")
            .args(["-nostdin", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=24000:duration=6"])
            .arg(root.join("music/pending.flac"))
            .output()
            .await?;
        anyhow::ensure!(output.status.success(), "ffmpeg fixture failed: {:?}", output.stderr);
        let now = Utc::now();
        let track = insert_track(&db, "music/pending.flac", now).await?;
        let other = insert_track(&db, "missing-other.flac", now - chrono::Duration::seconds(1)).await?;
        sqlx::query("INSERT INTO track_embeddings(track_id,vector,dimension,model_id,strategy,source_hash,succeeded,analyzed_at) VALUES ($1,$2,512,'previous-model','previous-strategy','music/pending.flac',true,now())")
            .bind(track).bind(vec![0.0_f32; 512]).execute(&db).await?;
        let mut vector = vec![0.0_f32; mert::DIMENSION];
        vector[0] = 1.0;
        let embedding = window_vectors(vec![vector; 2]);
        let (client, task) = server(vec![
            (200, health("sleeping")),
            (503, json!({"error": "MERT is loading"})),
            (200, health("ready")),
            (200, embedding),
        ])
        .await;
        let cancel = CancellationToken::new();
        assert_eq!(run_pass(&db, &storage, Some(&client), &cancel, &mut None).await?, 2);
        let model: String = sqlx::query_scalar("SELECT model_id FROM track_embeddings WHERE track_id=$1")
            .bind(track)
            .fetch_one(&db)
            .await?;
        assert_eq!(model, "previous-model", "cold start must preserve the previous embedding");
        let analysed: i64 = sqlx::query_scalar("SELECT count(*) FROM track_cues WHERE track_id IN ($1,$2)")
            .bind(track)
            .bind(other)
            .fetch_one(&db)
            .await?;
        assert_eq!(analysed, 2, "both CPU results should be saved despite the cold start");
        let fingerprints: i64 = sqlx::query_scalar("SELECT count(*) FROM track_fingerprints WHERE track_id=$1")
            .bind(track)
            .fetch_one(&db)
            .await?;
        assert_eq!(fingerprints, 1, "successful CPU analysis must survive the deferred embedding");
        let cpu_rows = || {
            sqlx::query_as::<_, (Uuid, String, Option<String>)>(
                "SELECT c.track_id, c.xmin::text, f.xmin::text FROM track_cues c
                 LEFT JOIN track_fingerprints f USING(track_id) ORDER BY c.track_id",
            )
            .fetch_all(&db)
        };
        let before = cpu_rows().await?;
        assert_eq!(run_pass(&db, &storage, Some(&client), &cancel, &mut None).await?, 2);
        let model: String = sqlx::query_scalar("SELECT model_id FROM track_embeddings WHERE track_id=$1")
            .bind(track)
            .fetch_one(&db)
            .await?;
        assert_eq!(model, mert::MODEL_ID);
        assert_eq!(cpu_rows().await?, before, "MERT recovery must not rewrite cues or fingerprints");
        assert_eq!(
            task.await?,
            [
                "GET /health HTTP/1.1",
                "POST /embed/windows HTTP/1.1",
                "GET /health HTTP/1.1",
                "POST /embed/windows HTTP/1.1"
            ]
        );
        assert_eq!(run_pass(&db, &storage, Some(&client), &cancel, &mut None).await?, 0);
        std::fs::remove_dir_all(root)?;
        Ok(())
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn full_track_backfill_keeps_legacy_until_every_batch_succeeds(db: PgPool) -> anyhow::Result<()> {
        use crate::mert::tests::{health, server, window_vectors};
        use serde_json::json;

        let root = std::env::temp_dir().join(format!("caimack-radio-sections-{}", Uuid::now_v7()));
        let storage = Storage::open(&root)?;
        let path = "music/sections.flac";
        let output = tokio::process::Command::new("ffmpeg")
            .args(["-nostdin", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=24000:duration=43"])
            .arg(root.join(path))
            .output()
            .await?;
        anyhow::ensure!(output.status.success(), "ffmpeg fixture failed: {:?}", output.stderr);
        let track = insert_track(&db, path, Utc::now()).await?;
        let mut original = vec![0.0_f32; mert::DIMENSION];
        original[0] = 1.0;
        sqlx::query("INSERT INTO track_embeddings(track_id,vector,dimension,model_id,strategy,source_hash,succeeded,analyzed_at) VALUES ($1,$2,$3,$4,$5,$6,true,now())")
            .bind(track).bind(&original).bind(mert::DIMENSION as i32).bind(mert::MODEL_ID)
            .bind(mert::windows::LEGACY_STRATEGY).bind(path).execute(&db).await?;
        let mut next = vec![0.0_f32; mert::DIMENSION];
        next[1] = 1.0;
        let first = window_vectors(vec![original.clone(); mert::windows::MAX_WINDOWS]);
        let last = window_vectors(vec![next.clone()]);
        let (client, task) = server(vec![
            (200, health("ready")),
            (200, first.clone()),
            (503, json!({"error": "GPU unavailable"})),
            (200, health("ready")),
            (200, first),
            (200, last),
        ])
        .await;
        let cancel = CancellationToken::new();
        assert_eq!(run_pass(&db, &storage, Some(&client), &cancel, &mut None).await?, 1);
        let legacy = crate::recommendations::index::load(&db).await?;
        assert_eq!(legacy.len(), 1);
        assert_eq!(legacy.vector(0), original);
        assert!(crate::recommendations::index::radio_sections(&db, &legacy, &[track]).await?.is_empty());
        assert_eq!(run_pass(&db, &storage, Some(&client), &cancel, &mut None).await?, 1);
        assert_eq!(run_pass(&db, &storage, Some(&client), &cancel, &mut None).await?, 0);
        let (global, sections): (Vec<f32>, Vec<f32>) =
            sqlx::query_as("SELECT vector, radio_sections FROM track_embeddings WHERE track_id=$1")
                .bind(track)
                .fetch_one(&db)
                .await?;
        assert!((global[1] - 3.0 / (40.0_f32 * 40.0 + 9.0).sqrt()).abs() < 1e-6);
        assert_eq!(&sections[..mert::DIMENSION], original);
        assert!(sections.as_chunks::<{ mert::DIMENSION }>().0.iter().skip(1).any(|part| part.as_slice() == next));
        let current = crate::recommendations::index::load(&db).await?;
        assert_eq!(crate::recommendations::index::radio_sections(&db, &current, &[track]).await?[&track], sections);
        assert_eq!(
            task.await?,
            [
                "GET /health HTTP/1.1",
                "POST /embed/windows HTTP/1.1",
                "POST /embed/windows HTTP/1.1",
                "GET /health HTTP/1.1",
                "POST /embed/windows HTTP/1.1",
                "POST /embed/windows HTTP/1.1",
            ]
        );
        std::fs::remove_dir_all(root)?;
        Ok(())
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn reading_survives_rename_but_a_replaced_file_cannot_publish(db: PgPool) -> anyhow::Result<()> {
        use std::fs;

        let root = std::env::temp_dir().join(format!("caimack-source-{}", Uuid::now_v7()));
        let storage = Storage::open(&root)?;
        let original = "music/old.mp3";
        let renamed = "music/renamed.mp3";
        fs::write(storage.resolve(original)?, b"original")?;
        let track = insert_track(&db, original, Utc::now()).await?;
        let mut reading = db.begin().await?;
        let path: String = sqlx::query_scalar("SELECT file_path FROM readable_tracks WHERE id=$1 FOR SHARE")
            .bind(track)
            .fetch_one(&mut *reading)
            .await?;
        let source = AudioSource::open(&storage, &path, reading).await?;
        let reader = source.reader()?.context("Missing fixture")?;

        let mut update = db.begin().await?;
        sqlx::query("SELECT id FROM tracks WHERE id=$1 FOR UPDATE NOWAIT").bind(track).execute(&mut *update).await?;
        fs::rename(storage.resolve(original)?, storage.resolve(renamed)?)?;
        fs::write(storage.resolve(original)?, b"replaced")?;
        sqlx::query("UPDATE tracks SET file_path=$2 WHERE id=$1")
            .bind(track)
            .bind(renamed)
            .execute(&mut *update)
            .await?;
        update.commit().await?;
        assert_eq!(std::io::read_to_string(reader)?, "original");
        let mut writing = db.begin().await?;
        assert!(source.lock_current(&mut writing, track, original).await?);
        assert!(!source.lock_current(&mut writing, track, "unrelated").await?);
        writing.rollback().await?;

        // Even before the next scan updates the database, a new file at the
        // same path and of the same size must not receive the old results.
        fs::remove_file(storage.resolve(renamed)?)?;
        fs::rename(storage.resolve(original)?, storage.resolve(renamed)?)?;
        assert!(!save(&db, track, original, &source, &Outcome::failed(true, false, "test")).await?);
        let mut writing = db.begin().await?;
        assert!(!source.lock_current(&mut writing, track, original).await?);
        writing.rollback().await?;
        let count: i64 =
            sqlx::query_scalar("SELECT count(*) FROM track_cues WHERE track_id=$1").bind(track).fetch_one(&db).await?;
        assert_eq!(count, 0);
        fs::remove_dir_all(root)?;
        Ok(())
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn historical_exports_cannot_rebase_analysis_of_replaced_audio(db: PgPool) -> anyhow::Result<()> {
        let artist = Uuid::now_v7();
        let track = Uuid::now_v7();
        sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES($1,'Artist','artist',now())")
            .bind(artist)
            .execute(&db)
            .await?;
        sqlx::query("INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,mime_type,file_size,content_hash,media_cache_hash,created_at) VALUES($1,'Song','song',$2,12,'music/song.mp3','song.mp3','audio/mpeg',1,'replacement-exported','replacement',now())")
            .bind(track).bind(artist).execute(&db).await?;
        sqlx::query("INSERT INTO file_metadata_exports(id,track_id,source_path,old_hash,new_hash,files,completed_at) VALUES($1,$2,'music/song.mp3','old-audio','old-exported','[]'::jsonb,now())")
            .bind(Uuid::now_v7()).bind(track).execute(&db).await?;
        let root = std::env::temp_dir().join(format!("caimack-rebase-{track}"));
        let storage = Storage::open(&root)?;
        let source = AudioSource::open(&storage, "music/song.mp3", db.begin().await?).await?;
        save(&db, track, "old-audio", &source, &Outcome::failed(true, false, "test")).await?;
        save(&db, track, "old-exported", &source, &Outcome::failed(true, false, "test")).await?;
        assert_eq!(
            sqlx::query_scalar::<_, i64>("SELECT count(*) FROM track_cues WHERE track_id=$1")
                .bind(track)
                .fetch_one(&db)
                .await?,
            0
        );
        save(&db, track, "replacement", &source, &Outcome::failed(true, false, "test")).await?;
        let hash: String = sqlx::query_scalar("SELECT source_hash FROM track_cues WHERE track_id=$1")
            .bind(track)
            .fetch_one(&db)
            .await?;
        assert_eq!(hash, "replacement-exported");
        std::fs::remove_dir_all(root)?;
        Ok(())
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn disabled_module_never_requests_or_replaces_embeddings(db: PgPool) -> anyhow::Result<()> {
        let root = std::env::temp_dir().join(format!("caimack-cpu-{}", Uuid::now_v7()));
        let storage = Storage::open(&root)?;
        let artist = Uuid::now_v7();
        let track = Uuid::now_v7();
        sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'CPU','cpu',now())")
            .bind(artist)
            .execute(&db)
            .await?;
        sqlx::query("INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,mime_type,file_size,content_hash,created_at) VALUES ($1,'CPU','cpu',$2,12,'missing.flac','missing.flac','audio/flac',1,'cpu-test',now())")
            .bind(track).bind(artist).execute(&db).await?;
        sqlx::query("INSERT INTO track_embeddings(track_id,vector,dimension,model_id,strategy,source_hash,succeeded,analyzed_at) VALUES ($1,$2,512,'previous-model','previous-strategy','cpu-test',true,now())")
            .bind(track).bind(vec![0.0_f32;512]).execute(&db).await?;
        let cancel = CancellationToken::new();
        assert_eq!(run_pass(&db, &storage, None, &cancel, &mut None).await?, 1);
        assert_eq!(run_pass(&db, &storage, None, &cancel, &mut None).await?, 0);
        let model: String = sqlx::query_scalar("SELECT model_id FROM track_embeddings WHERE track_id=$1")
            .bind(track)
            .fetch_one(&db)
            .await?;
        assert_eq!(model, "previous-model");
        for directory in std::fs::read_dir(&root)? {
            std::fs::remove_dir(directory?.path())?;
        }
        std::fs::remove_dir(root)?;
        Ok(())
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    #[ignore = "requires the local MERT GPU service and three 12-second FLAC fixtures in MERT_TEST_STORAGE/music"]
    async fn gpu_backfill_replaces_clap_and_feeds_radio_and_map(db: PgPool) -> anyhow::Result<()> {
        use crate::config::ModelConfig;

        let root = std::env::var("MERT_TEST_STORAGE")?;
        let storage = Storage::open(std::path::Path::new(&root))?;
        for index in 0..3 {
            let artist = Uuid::now_v7();
            let track = Uuid::now_v7();
            let file = format!("music/sample-{index}.flac");
            anyhow::ensure!(storage.existing(&file).await.is_some(), "Missing fixture {file}");
            sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,$2,$2,now())")
                .bind(artist)
                .bind(format!("Artist {index}"))
                .execute(&db)
                .await?;
            sqlx::query("INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,mime_type,file_size,content_hash,created_at) VALUES ($1,$2,$2,$3,12,$4,$4,'audio/flac',1,$4,now())")
                .bind(track).bind(format!("Sample {index}")).bind(artist).bind(&file).execute(&db).await?;
            let mut old = vec![0.0_f32; 512];
            old[0] = 1.0;
            sqlx::query("INSERT INTO track_embeddings(track_id,vector,dimension,model_id,strategy,source_hash,succeeded,analyzed_at) VALUES ($1,$2,512,'laion/larger_clap_music_and_speech','clap_body_v3',$3,true,now())")
                .bind(track).bind(old).bind(&file).execute(&db).await?;
        }
        assert!(crate::recommendations::index::load(&db).await?.is_empty());
        let client = MertClient::new(&ModelConfig::from_env()?)?;
        let cancel = CancellationToken::new();
        // A sleeping service needs a cold start and another analysis pass.
        let snapshot = tokio::time::timeout(Duration::from_secs(32 * 60), async {
            loop {
                run_pass(&db, &storage, Some(&client), &cancel, &mut None).await?;
                let snapshot = crate::recommendations::index::load(&db).await?;
                if snapshot.len() == 3 {
                    return Ok::<_, anyhow::Error>(snapshot);
                }
                tokio::time::sleep(POLL).await;
            }
        })
        .await
        .context("MERT did not finish loading and embedding the GPU fixtures")??;
        let results: Vec<(bool, Option<String>)> =
            sqlx::query_as("SELECT succeeded,error FROM track_embeddings").fetch_all(&db).await?;
        assert!(results.iter().all(|(succeeded, _)| *succeeded), "{results:?}");
        assert_eq!(snapshot.len(), 3);
        assert_eq!(snapshot.dimension(), mert::DIMENSION);
        let listener = reco::taste::Listener {
            user: Uuid::now_v7(),
            now: Utc::now().timestamp(),
            day: 1,
            tracks: Default::default(),
            rules: Default::default(),
            sequences: Default::default(),
        };
        let taste = reco::taste::taste(&snapshot, &listener);
        let radio = reco::radio::next(
            &snapshot,
            &listener,
            &taste,
            &reco::radio::RadioRequest {
                seed: Some(snapshot.meta(0).track_id),
                queue: &[],
                recent: &[],
                session: None,
                limit: 2,
                focus: Default::default(),
                ..Default::default()
            },
        );
        assert!(!radio.picks.is_empty());
        let map = reco::map::layout(&snapshot, None);
        assert_eq!(map.len(), 3);
        assert!(map.x.iter().chain(&map.y).all(|value| value.is_finite()));
        Ok(())
    }
}
