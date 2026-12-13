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
        assert!(streaming::hls_master(&db, &storage, &queue, id, quality, quality == normal).await?.playlist.is_err());
        let request = rx.urgent.try_recv()?;
        assert_eq!(request.quality, quality);
        assert!(rx.urgent.try_recv().is_err() && rx.warmup.try_recv().is_err());
        hash.clone_from(&request.cache_hash);
        finished(&queue.urgent_keys, &request);
        transcode(&db, &storage, &running, &request, true, &cancel).await;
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
    assert!(streaming::hls_master(&db, &storage, &queue, id, low, true).await?.playlist.is_err());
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
        finished(&queue.warmup_keys, &request);
        transcode(&db, &storage, &running, &request, false, &cancel).await;
    }
    schedule_warmup(&db, &storage, &queue, &cancel).await?;
    assert!(rx.warmup.try_recv().is_err());
    streaming::hls_master(&db, &storage, &queue, id, AudioQuality::Low, true).await?;
    transcode(&db, &storage, &running, &rx.urgent.try_recv()?, true, &cancel).await;
    assert!(root.path().join("hls").read_dir()?.next().is_none());
    let mut original = streaming::open_track(&db, &storage, id).await?;
    let mut received = Vec::new();
    original.source.file.read_to_end(&mut received).await?;
    assert_eq!(received, bytes);
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn replacement_changes_the_catalog_and_every_hls_resource_under_the_same_id(db: PgPool) -> anyhow::Result<()> {
    use crate::catalog::tracks;
    use media::ffmpeg::{HLS_INDEX, HLS_MEDIA};

    let root = tempfile::tempdir()?;
    let storage = Storage::open(root.path())?;
    let (queue, _rx) = TranscodeQueue::new();
    let (id, _) = upload(&db, &storage, &queue, root.path()).await?;
    let hashes = HashCache::default();
    let old = tracks::get(&db, Uuid::nil(), id).await?.media_version;
    let new = "b".repeat(64);
    let low = AudioQuality::Low;
    for (hash, bytes) in [(&old, "first"), (&new, "second")] {
        let path = storage.hls_variant_dir(hash, low)?;
        std::fs::create_dir_all(&path)?;
        std::fs::write(path.join(HLS_INDEX), format!("#EXTM3U\n{HLS_MEDIA}\n"))?;
        std::fs::write(path.join(HLS_MEDIA), bytes)?;
    }

    let before = streaming::hls_master(&db, &storage, &queue, id, low, true).await?;
    assert!(before.playlist.unwrap().contains(&format!("{old}/low/{HLS_INDEX}")));
    let original = streaming::open_track(&db, &storage, id).await?;
    let first = streaming::hls_asset(&db, &storage, &hashes, id, low, HLS_MEDIA, Some(&old)).await?;
    std::fs::write(storage.resolve("music/new.flac")?, b"replacement")?;
    sqlx::query("UPDATE tracks SET content_hash=$2, file_path='music/new.flac', media_cache_hash=NULL WHERE id=$1")
        .bind(id)
        .bind(&new)
        .execute(&db)
        .await?;

    assert_eq!(tracks::get(&db, Uuid::nil(), id).await?.media_version, new);
    let mut changed = streaming::open_track(&db, &storage, id).await?;
    assert_ne!(original.etag, changed.etag);
    let mut body = String::new();
    changed.source.file.read_to_string(&mut body).await?;
    assert_eq!(body, "replacement");
    let after = streaming::hls_master(&db, &storage, &queue, id, low, true).await?;
    assert_ne!(before.etag, after.etag);
    assert!(after.playlist.unwrap().contains(&format!("{new}/low/{HLS_INDEX}")));

    // Deliberately keep the old hash cached to simulate delayed invalidation.
    for version in [Some(new.as_str()), None] {
        let mut asset = streaming::hls_asset(&db, &storage, &hashes, id, low, HLS_MEDIA, version).await?;
        assert_ne!(first.etag, asset.etag);
        body.clear();
        asset.source.file.read_to_string(&mut body).await?;
        assert_eq!(body, "second");
    }
    for file in [HLS_INDEX, HLS_MEDIA] {
        assert!(matches!(
            streaming::hls_asset(&db, &storage, &hashes, id, low, file, Some(&old)).await,
            Err(crate::AppError::NotFound(_))
        ));
    }
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn low_bitrate_fixed_quality_and_queue_pressure_have_distinct_statuses(db: PgPool) -> anyhow::Result<()> {
    use streaming::HlsUnavailable::{Busy, Original, Preparing};

    let root = tempfile::tempdir()?;
    let storage = Storage::open(root.path())?;
    let (queue, mut rx) = TranscodeQueue::new();
    let (id, _) = upload(&db, &storage, &queue, root.path()).await?;
    sqlx::query("UPDATE tracks SET codec='mp3', bitrate_kbps=64 WHERE id=$1").bind(id).execute(&db).await?;
    let master = |quality, fixed| streaming::hls_master(&db, &storage, &queue, id, quality, fixed);
    let low = AudioQuality::Low;
    let normal = AudioQuality::Normal;
    assert_eq!(master(low, false).await?.playlist, Err(Original));
    assert!(rx.urgent.try_recv().is_err());
    assert_eq!(master(low, true).await?.playlist, Err(Preparing));
    let active = rx.urgent.try_recv()?;
    assert_eq!(active.quality, low);
    for _ in 0..URGENT_CAPACITY {
        assert!(queue.ensure_urgent(TranscodeRequest { track_id: Uuid::now_v7(), ..active.clone() }));
    }
    assert_eq!(master(low, true).await?.playlist, Err(Preparing));
    assert_eq!(master(normal, true).await?.playlist, Err(Busy));
    assert_eq!(master(normal, false).await?.playlist, Err(Original));
    finished(&queue.urgent_keys, &active);
    assert_eq!(master(low, true).await?.playlist, Err(Busy));
    rx.urgent.try_recv()?;
    assert_eq!(master(low, true).await?.playlist, Err(Preparing));
    drop(rx);
    assert_eq!(master(low, true).await?.playlist, Err(Busy));
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn failed_ffmpeg_releases_the_request_for_a_later_attempt(db: PgPool) -> anyhow::Result<()> {
    let root = tempfile::tempdir()?;
    let storage = Storage::open_with_hls(root.path(), HlsConfig { warmup: false, min_free_bytes: 0 })?;
    let (queue, rx) = TranscodeQueue::new();
    let (id, _) = upload(&db, &storage, &queue, root.path()).await?;
    let path: String = sqlx::query_scalar("SELECT file_path FROM tracks WHERE id=$1").bind(id).fetch_one(&db).await?;
    let path = storage.resolve(&path)?;
    let audio = std::fs::read(&path)?;
    std::fs::write(&path, b"invalid audio")?;
    let low = AudioQuality::Low;
    let master = || streaming::hls_master(&db, &storage, &queue, id, low, true);
    assert_eq!(master().await?.playlist, Err(streaming::HlsUnavailable::Preparing));
    let cancel = CancellationToken::new();
    let workers = spawn(db.clone(), storage.clone(), queue.clone(), rx, cancel.clone());
    for bytes in [None, Some(audio)] {
        if let Some(bytes) = bytes {
            std::fs::write(&path, bytes)?;
            assert_eq!(master().await?.playlist, Err(streaming::HlsUnavailable::Preparing));
        }
        tokio::time::timeout(Duration::from_secs(8), async {
            while !queue.urgent_keys.lock().unwrap().is_empty() {
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        })
        .await?;
    }
    assert!(master().await?.playlist.is_ok());
    cancel.cancel();
    for worker in workers {
        worker.await?;
    }
    Ok(())
}
