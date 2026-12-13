// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::HashSet;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use sqlx::PgPool;
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use crate::library::settings::AudioQuality;
use crate::storage::{AudioSource, Storage};

const QUEUE_CAPACITY: usize = 128;
pub(crate) const HLS_QUALITIES: [AudioQuality; 2] = [AudioQuality::Low, AudioQuality::Normal];

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct TranscodeRequest {
    pub track_id: Uuid,
    pub cache_hash: String,
    pub quality: AudioQuality,
}

impl TranscodeRequest {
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

#[derive(Clone)]
pub struct TranscodeQueue {
    sender: mpsc::Sender<TranscodeRequest>,
    pending: Arc<Mutex<HashSet<TranscodeRequest>>>,
}

impl TranscodeQueue {
    pub fn new() -> (Self, mpsc::Receiver<TranscodeRequest>) {
        let (sender, receiver) = mpsc::channel(QUEUE_CAPACITY);
        (Self { sender, pending: Arc::default() }, receiver)
    }

    /// True if the requested rendition is queued or already being encoded.
    pub(crate) fn ensure(&self, request: TranscodeRequest) -> bool {
        let Ok(mut pending) = self.pending.lock() else { return false };
        if self.sender.is_closed() {
            return false;
        }
        if pending.contains(&request) {
            return true;
        }
        let Ok(slot) = self.sender.try_reserve() else { return false };
        pending.insert(request.clone());
        slot.send(request);
        true
    }

    // One writer serializes publication, including tracks sharing the same cache hash.
    pub fn spawn(
        &self,
        db: PgPool,
        storage: Storage,
        mut receiver: mpsc::Receiver<TranscodeRequest>,
        cancel: CancellationToken,
    ) -> tokio::task::JoinHandle<()> {
        let pending = self.pending.clone();
        tokio::spawn(async move {
            let disk = storage.clone();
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
            loop {
                let request = tokio::select! {
                    biased;
                    () = cancel.cancelled() => break,
                    request = receiver.recv() => request,
                };
                let Some(request) = request else { break };
                if let Err(error) = transcode(&db, &storage, &request, &cancel).await {
                    tracing::error!(track_id = %request.track_id, quality = request.quality.slug(), error = %format!("{error:#}"), "HLS transcoding failed");
                }
                if let Ok(mut keys) = pending.lock() {
                    keys.remove(&request);
                }
            }
        })
    }
}

#[tracing::instrument(
    name = "transcode", level = "error", skip_all,
    fields(track_id = %request.track_id, cache_hash = %request.cache_hash, quality = request.quality.slug())
)]
async fn transcode(
    db: &PgPool,
    storage: &Storage,
    request: &TranscodeRequest,
    cancel: &CancellationToken,
) -> anyhow::Result<()> {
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
    if !storage.has_room_for_hls(bitrate, duration).await? {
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
        let (queue, mut rx) = TranscodeQueue::new();
        let request =
            TranscodeRequest { track_id: Uuid::now_v7(), cache_hash: "h".to_owned(), quality: AudioQuality::Low };
        let reimport = TranscodeRequest { track_id: Uuid::now_v7(), ..request.clone() };
        assert!(queue.ensure(request.clone()));
        assert!(queue.ensure(request.clone()));
        assert_eq!(rx.try_recv().unwrap(), request);
        assert!(queue.ensure(request));
        assert!(queue.ensure(reimport.clone()));
        assert_eq!(rx.try_recv().unwrap(), reimport);
        assert!(rx.try_recv().is_err());
    }
}

#[cfg(all(test, feature = "integration-tests"))]
mod playback_tests;
