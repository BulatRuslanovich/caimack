// SPDX-License-Identifier: AGPL-3.0-only

use tokio::io::AsyncReadExt;

use super::*;
use crate::config::HlsConfig;
use crate::i18n::Lang;
use crate::integrations::enrichment::EnrichmentQueue;
use crate::streaming::{self, HashCache};
use crate::upload::Uploads;

async fn upload(
    db: &PgPool,
    storage: &Storage,
    queue: &TranscodeQueue,
    dir: &std::path::Path,
) -> anyhow::Result<(Uuid, Vec<u8>)> {
    let path = dir.join("song.flac");
    let status = std::process::Command::new("ffmpeg")
        .args([
            "-nostdin",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=2",
            "-metadata",
            "artist=Artist",
            "-metadata",
            "title=Song",
        ])
        .arg(&path)
        .status()?;
    assert!(status.success());
    let bytes = std::fs::read(path)?;
    let uploads = Uploads {
        db: db.clone(),
        storage: storage.clone(),
        transcodes: queue.clone(),
        hashes: HashCache::default(),
        enrichment: EnrichmentQueue::new().0,
    };
    let result = uploads.upload(Uuid::nil(), "song.flac", None, &bytes[..], Lang::En).await;
    assert!(result.failed.is_empty(), "{:?}", result.failed);
    Ok((result.uploaded[0].id, bytes))
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn playback_generates_only_requested_quality_and_recovers_after_restart(db: PgPool) -> anyhow::Result<()> {
    let root = tempfile::tempdir()?;
    let config = HlsConfig { warmup: false, min_free_bytes: 0 };
    let storage = Storage::open_with_hls(root.path(), config)?;
    let (queue, mut rx) = TranscodeQueue::new();
    let (id, _) = upload(&db, &storage, &queue, root.path()).await?;
    assert!(rx.warmup.try_recv().is_err());
    let low = AudioQuality::Low;
    let normal = AudioQuality::Normal;
    let cancel = CancellationToken::new();
    let running = Mutex::default();
    let mut hash = String::new();
    for quality in [low, normal] {
        assert!(streaming::hls_master(&db, &storage, &queue, id, quality, quality == normal).await?.playlist.is_none());
        let request = rx.urgent.try_recv()?;
        assert_eq!(request.quality, quality);
        assert!(rx.urgent.try_recv().is_err() && rx.warmup.try_recv().is_err());
        hash.clone_from(&request.cache_hash);
        dequeued(&queue.urgent_keys, &request);
        transcode(&db, &storage, &running, request, true, &cancel).await;
        assert!(storage.hls_variant_ready(&hash, quality).await?);
    }
    let master = streaming::hls_master(&db, &storage, &queue, id, normal, false).await?.playlist.unwrap();
    assert!(master.contains("low/index.m3u8") && master.contains("normal/index.m3u8"));

    let low_path = storage.hls_variant_dir(&hash, low)?;
    let stale = low_path.with_extension(format!("{}.part", Uuid::now_v7().simple()));
    std::fs::create_dir_all(&stale)?;
    std::fs::remove_dir_all(&low_path)?;
    let storage = Storage::open_with_hls(root.path(), config)?;
    let (queue, rx) = TranscodeQueue::new();
    assert!(storage.hls_variant_ready(&hash, normal).await?);
    assert!(streaming::hls_master(&db, &storage, &queue, id, low, true).await?.playlist.is_none());
    let workers = spawn(db, storage.clone(), queue.clone(), rx, cancel.clone());
    assert_eq!(workers.len(), 1);
    let ready = tokio::time::timeout(Duration::from_secs(8), async {
        while !storage.hls_variant_ready(&hash, low).await? {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        anyhow::Ok(())
    })
    .await;
    cancel.cancel();
    for worker in workers {
        worker.await?;
    }
    ready??;
    assert!(!stale.exists());
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn reserve_blocks_warmup_and_requested_encodes_but_keeps_original_readable(db: PgPool) -> anyhow::Result<()> {
    let root = tempfile::tempdir()?;
    let config = HlsConfig { warmup: true, min_free_bytes: u64::MAX };
    let storage = Storage::open_with_hls(root.path(), config)?;
    let (queue, mut rx) = TranscodeQueue::new();
    let (id, bytes) = upload(&db, &storage, &queue, root.path()).await?;
    let cancel = CancellationToken::new();
    let running = Mutex::default();
    for quality in WARMUP_QUALITIES {
        let request = rx.warmup.try_recv()?;
        assert_eq!(request.quality, quality);
        dequeued(&queue.warmup_keys, &request);
        transcode(&db, &storage, &running, request, false, &cancel).await;
    }
    schedule_warmup(&db, &storage, &queue, &cancel).await?;
    assert!(rx.warmup.try_recv().is_err());
    streaming::hls_master(&db, &storage, &queue, id, AudioQuality::Low, true).await?;
    transcode(&db, &storage, &running, rx.urgent.try_recv()?, true, &cancel).await;
    assert!(root.path().join("hls").read_dir()?.next().is_none());
    let mut original = streaming::open_track(&db, &storage, id).await?;
    let mut received = Vec::new();
    original.source.file.read_to_end(&mut received).await?;
    assert_eq!(received, bytes);
    Ok(())
}
