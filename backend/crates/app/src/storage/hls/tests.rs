// SPDX-License-Identifier: AGPL-3.0-only

use std::fs::FileTimes;

use super::*;

fn make_cold(directory: &Path) -> io::Result<()> {
    fs::create_dir_all(directory)?;
    let old = SystemTime::now() - RECENT * 2;
    for name in [HLS_INDEX, HLS_MEDIA] {
        let path = directory.join(name);
        fs::write(&path, b"cached")?;
        File::options().write(true).open(path)?.set_times(FileTimes::new().set_modified(old).set_accessed(old))?;
    }
    Ok(())
}

#[tokio::test]
async fn eviction_spares_active_recent_staged_and_unmanaged_files() -> anyhow::Result<()> {
    let root = tempfile::tempdir()?;
    let storage = Storage::open(root.path())?;
    let hls = root.path().join(HLS_DIRECTORY);
    let hash = "a".repeat(64);
    let active = storage.hls_variant_dir(&hash, AudioQuality::Low)?;
    let recent = storage.hls_variant_dir(&hash, AudioQuality::Normal)?;
    let staged = active.with_extension(format!("{}.part", uuid::Uuid::now_v7().simple()));
    let old = hls.join("b".repeat(64)).join("normal");
    let unrelated = hls.join("other/low");
    let new = hls.join("c".repeat(64)).join("low");
    for path in [&active, &recent, &staged, &old, &unrelated, &new] {
        make_cold(path)?;
    }
    fs::write(new.join(HLS_INDEX), b"just published")?;
    let open = storage.open_hls_asset(&hash, AudioQuality::Low, HLS_MEDIA).await?.unwrap();
    assert!(storage.hls_variant_ready(&hash, AudioQuality::Normal).await?);
    storage.evict_cold_variants(&hls, u64::MAX)?;
    assert!(!old.exists());
    for path in [&active, &recent, &staged, &unrelated, &new] {
        assert!(path.join(HLS_MEDIA).is_file() && path.join(HLS_INDEX).is_file());
    }
    drop(open);
    storage.evict_cold_variants(&hls, u64::MAX)?;
    assert!(!active.exists());
    assert!(staged.join(HLS_MEDIA).is_file());
    Ok(())
}

#[tokio::test]
async fn reservation_is_released_on_drop_and_an_impossible_reserve_never_purges() -> anyhow::Result<()> {
    let root = tempfile::tempdir()?;
    let config = HlsConfig { warmup: false, min_free_bytes: 0 };
    let storage = Storage::open_with_hls(root.path(), config)?;
    let slot = storage.reserve_hls(128, 180, false).await?.unwrap();
    assert!(storage.hls.reserved.load(Ordering::Relaxed) > 128 * 125 * 180);
    drop(slot);
    assert_eq!(storage.hls.reserved.load(Ordering::Relaxed), 0);
    let old = storage.hls_variant_dir(&"d".repeat(64), AudioQuality::Low)?;
    make_cold(&old)?;
    let full = Storage::open_with_hls(root.path(), HlsConfig { min_free_bytes: u64::MAX, ..config })?;
    assert!(full.reserve_hls(64, 10, true).await?.is_none());
    assert!(old.is_dir());
    Ok(())
}
