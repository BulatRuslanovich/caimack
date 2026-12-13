// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::HashSet;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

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

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TranscodeRequest {
    pub content_hash: String,
    pub quality: AudioQuality,
}

impl TranscodeRequest {
    fn key(&self) -> String {
        format!("{}:{}", self.content_hash, self.quality.slug())
    }
}

pub fn worthwhile(quality: AudioQuality, codec: Option<&str>, source_kbps: Option<i32>) -> bool {
    let Some(kbps) = quality.hls_kbps() else { return false };
    media::formats::is_lossless(codec) || source_kbps.is_none_or(|source| i64::from(kbps) < i64::from(source))
}

pub fn warmup_for(content_hash: &str, codec: Option<&str>, kbps: Option<i32>) -> Vec<TranscodeRequest> {
    WARMUP_QUALITIES
        .into_iter()
        .filter(|&quality| worthwhile(quality, codec, kbps))
        .map(|quality| TranscodeRequest { content_hash: content_hash.to_owned(), quality })
        .collect()
}

#[derive(Clone)]
pub struct TranscodeQueue {
    urgent: mpsc::Sender<TranscodeRequest>,
    warmup: mpsc::Sender<TranscodeRequest>,
    urgent_keys: Arc<Mutex<HashSet<String>>>,
    warmup_keys: Arc<Mutex<HashSet<String>>>,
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

    pub fn try_enqueue_urgent(&self, request: TranscodeRequest) -> bool {
        self.urgent.try_reserve().is_ok_and(|permit| enqueue(permit, &self.urgent_keys, request))
    }

    pub fn try_enqueue_warmup(&self, request: TranscodeRequest) -> bool {
        self.warmup.try_reserve().is_ok_and(|permit| enqueue(permit, &self.warmup_keys, request))
    }
}

fn enqueue(
    permit: mpsc::Permit<'_, TranscodeRequest>,
    keys: &Mutex<HashSet<String>>,
    request: TranscodeRequest,
) -> bool {
    let Ok(mut queued) = keys.lock() else { return false };
    if !queued.insert(request.key()) {
        return false;
    }
    permit.send(request);
    true
}

fn dequeued(keys: &Mutex<HashSet<String>>, request: &TranscodeRequest) {
    if let Ok(mut queued) = keys.lock() {
        queued.remove(&request.key());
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
    let warmup_workers = (workers - 1).max(1);
    let running: Arc<Mutex<HashSet<String>>> = Arc::default();
    let warmup = Arc::new(tokio::sync::Mutex::new(receivers.warmup));

    let mut handles = Vec::new();
    let urgent_keys = Arc::clone(&queue.urgent_keys);
    let mut urgent = receivers.urgent;
    let (storage_u, running_u, cancel_u) = (storage.clone(), Arc::clone(&running), cancel.clone());
    let db_u = db.clone();
    handles.push(tokio::spawn(async move {
        loop {
            let request = tokio::select! {
                () = cancel_u.cancelled() => break,
                request = urgent.recv() => request,
            };
            let Some(request) = request else { break };
            dequeued(&urgent_keys, &request);
            transcode(&db_u, &storage_u, &running_u, request, &cancel_u).await;
        }
    }));

    for _ in 0..warmup_workers {
        let (storage, running, cancel, warmup) =
            (storage.clone(), Arc::clone(&running), cancel.clone(), Arc::clone(&warmup));
        let keys = Arc::clone(&queue.warmup_keys);
        let db = db.clone();
        handles.push(tokio::spawn(async move {
            loop {
                let request = tokio::select! {
                    () = cancel.cancelled() => break,
                    request = async { warmup.lock().await.recv().await } => request,
                };
                let Some(request) = request else { break };
                dequeued(&keys, &request);
                transcode(&db, &storage, &running, request, &cancel).await;
            }
        }));
    }

    handles.push(tokio::spawn(backfill(db, storage, queue, cancel)));
    tracing::info!(urgent_workers = 1, warmup_workers, heavy_job_limit = workers, "HLS transcoding workers started");
    handles
}

#[tracing::instrument(name = "transcode", level = "error", skip_all, fields(content_hash = %request.content_hash, quality = request.quality.slug()))]
async fn transcode(
    db: &PgPool,
    storage: &Storage,
    running: &Mutex<HashSet<String>>,
    request: TranscodeRequest,
    cancel: &CancellationToken,
) {
    let key = request.key();
    if !running.lock().is_ok_and(|mut set| set.insert(key.clone())) {
        return;
    }

    let outcome = async {
        let Some(bitrate) = request.quality.hls_kbps() else { return Ok(()) };
        let permit = tokio::select! {
            () = cancel.cancelled() => return Ok(()),
            permit = crate::background::permit() => permit?,
        };
        if storage.hls_variant_ready(&request.content_hash, request.quality).await? {
            return Ok(());
        }
        let target = storage.hls_variant_dir(&request.content_hash, request.quality)?;
        // The request may have waited across a rename. Resolve by audio identity,
        // then pin the actual file and remember its exact version for publication.
        let mut reading = db.begin().await?;
        let current: Option<(Uuid, String, String, i32)> = sqlx::query_as(
            "SELECT id,file_path,content_hash,duration_seconds FROM readable_tracks
             WHERE content_hash=$1 OR media_cache_hash=$1 LIMIT 1 FOR SHARE",
        )
        .bind(&request.content_hash)
        .fetch_optional(&mut *reading)
        .await?;
        let Some((id, path, hash, duration)) = current else { return Ok(()) };
        let source = AudioSource::open(storage, &path, reading).await?;
        let Some(file) = source.reader()? else {
            tracing::warn!("HLS transcoding skipped: source file is missing; check the music folder mount");
            return Ok(());
        };
        let started = Instant::now();
        tracing::debug!(bitrate_kbps = bitrate, "HLS transcoding started");
        let result = media::ffmpeg::prepare_hls(file, &target, bitrate, duration, cancel).await?;
        drop(permit);
        if let media::ffmpeg::HlsOutcome::Ready(prepared) = result {
            let mut writing = db.begin().await?;
            if !source.lock_current(&mut writing, id, &hash).await? || cancel.is_cancelled() {
                tracing::debug!(%id, "Discarding stale or cancelled HLS rendition");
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
                .flat_map(|(_, hash, codec, rate)| warmup_for(&hash, codec.as_deref(), rate))
                .filter(|request| match disk.check_variant(&request.content_hash, request.quality) {
                    Ok(ready) => !ready,
                    Err(error) => {
                        tracing::warn!(%error, hash = %request.content_hash, "Cannot check HLS rendition");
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
                scheduled = 0;
            }
            let permit = tokio::select! {
                () = cancel.cancelled() => return Ok(()),
                permit = queue.warmup.reserve() => permit?,
            };
            if !storage.hls_variant_ready(&request.content_hash, request.quality).await?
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
        let storage = Storage::open(&root)?;
        let artist = Uuid::now_v7();
        sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
            .bind(artist)
            .execute(&db)
            .await?;
        sqlx::query(
            "INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,
            original_file_name,mime_type,file_size,content_hash,created_at,codec,bitrate_kbps)
            SELECT lpad(to_hex(n),32,'0')::uuid,'Song','song',$1,10,n::text,n::text,'audio/mpeg',1,n::text,now(),
            'mp3',CASE WHEN n IN (0,256) THEN 96 ELSE 64 END FROM generate_series(0,256) n",
        )
        .bind(artist)
        .execute(&db)
        .await?;
        let (queue, mut receivers) = TranscodeQueue::new();
        schedule_warmup(&db, &storage, &queue, &CancellationToken::new()).await?;
        for hash in ["0", "256"] {
            assert_eq!(
                receivers.warmup.try_recv()?,
                TranscodeRequest { content_hash: hash.into(), quality: AudioQuality::Low }
            );
        }
        assert!(receivers.warmup.try_recv().is_err());
        std::fs::remove_dir_all(root)?;
        Ok(())
    }

    #[test]
    fn duplicate_requests_are_queued_once() {
        let (queue, _receivers) = TranscodeQueue::new();
        let request = TranscodeRequest { content_hash: "h".to_owned(), quality: AudioQuality::Low };
        assert_eq!([queue.try_enqueue_warmup(request.clone()), queue.try_enqueue_warmup(request)], [true, false]);
    }
}
