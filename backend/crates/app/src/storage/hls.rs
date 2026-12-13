// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::BinaryHeap;
use std::fs::{self, File};
use std::io::{self, ErrorKind};
use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant, SystemTime};

use media::ffmpeg::{HLS_INDEX, HLS_MEDIA};
use moka::sync::Cache;

use super::{HLS_DIRECTORY, OpenedFile, Storage};
use crate::config::HlsConfig;
use crate::library::settings::AudioQuality;
use crate::{AppError, AppResult};

const RECENT: Duration = Duration::from_secs(15 * 60);
const SWEEP_INTERVAL: Duration = Duration::from_secs(30);
const MAX_CANDIDATES: usize = 128;
const ENCODE_OVERHEAD: u64 = 1024 * 1024;

#[derive(Debug)]
pub(crate) struct HlsCache {
    pub config: HlsConfig,
    ready: Cache<String, ()>,
    reserved: AtomicU64,
    admission: Arc<tokio::sync::Mutex<Option<Instant>>>,
}

impl HlsCache {
    pub(super) fn new(config: HlsConfig) -> Self {
        Self {
            config,
            ready: Cache::builder().max_capacity(10_000).time_to_idle(RECENT).build(),
            reserved: AtomicU64::new(0),
            admission: Arc::default(),
        }
    }
}

pub(crate) struct Reservation {
    cache: Arc<HlsCache>,
    bytes: u64,
}

impl Drop for Reservation {
    fn drop(&mut self) {
        self.cache.reserved.fetch_sub(self.bytes, Ordering::Relaxed);
    }
}

impl Storage {
    pub async fn hls_variant_ready(&self, hash: &str, quality: AudioQuality) -> anyhow::Result<bool> {
        let key = format!("{hash}:{}", quality.slug());
        if self.hls.ready.get(&key).is_some() {
            return Ok(true);
        }
        let storage = self.clone();
        let hash = hash.to_owned();
        let ready = tokio::task::spawn_blocking(move || storage.check_variant(&hash, quality)).await??;
        if ready {
            self.hls.ready.insert(key, ());
        }
        Ok(ready)
    }

    // The full warmup scan must not make every existing variant look recently played.
    pub(crate) fn check_variant(&self, hash: &str, quality: AudioQuality) -> anyhow::Result<bool> {
        let directory = self.hls_variant_dir(hash, quality)?;
        for name in [HLS_INDEX, HLS_MEDIA] {
            match directory.join(name).metadata() {
                Ok(meta) if meta.is_file() => continue,
                Err(error) if error.kind() != ErrorKind::NotFound => return Err(error.into()),
                _ => {
                    self.forget_variant(hash, quality);
                    return Ok(false);
                }
            }
        }
        Ok(true)
    }

    pub(crate) fn forget_variant(&self, hash: &str, quality: AudioQuality) {
        self.hls.ready.invalidate(&format!("{hash}:{}", quality.slug()));
    }

    pub(crate) async fn open_hls_asset(
        &self,
        hash: &str,
        quality: AudioQuality,
        name: &str,
    ) -> AppResult<Option<OpenedFile>> {
        let path = self.hls_variant_dir(hash, quality)?.join(name);
        // Keep the shared lock on the descriptor through the entire HTTP body.
        let result = tokio::task::spawn_blocking(move || -> io::Result<_> {
            let file = match File::open(path) {
                Ok(file) => file,
                Err(error) if error.kind() == ErrorKind::NotFound => return Ok(None),
                Err(error) => return Err(error),
            };
            let metadata = file.metadata()?;
            if !metadata.is_file() {
                return Ok(None);
            }
            match file.try_lock_shared() {
                Ok(()) => Ok(Some(OpenedFile { file: tokio::fs::File::from_std(file), metadata })),
                Err(fs::TryLockError::WouldBlock) => Ok(None),
                Err(fs::TryLockError::Error(error)) => Err(error),
            }
        })
        .await
        .map_err(AppError::internal)?
        .map_err(AppError::internal)?;
        if result.is_some() {
            self.hls.ready.get(&format!("{hash}:{}", quality.slug()));
        }
        Ok(result)
    }

    async fn hls_headroom(&self) -> anyhow::Result<u64> {
        let root = self.root.join(HLS_DIRECTORY);
        let free = tokio::task::spawn_blocking(move || fs4::available_space(root)).await??;
        Ok(free.saturating_sub(self.hls.config.min_free_bytes))
    }

    pub(crate) async fn hls_space_available(&self) -> anyhow::Result<bool> {
        Ok(self.hls_headroom().await? > 0)
    }

    pub(crate) async fn can_warm_up_hls(&self) -> anyhow::Result<bool> {
        let headroom = self.hls_headroom().await?;
        Ok(headroom.saturating_sub(self.hls.reserved.load(Ordering::Relaxed)) >= ENCODE_OVERHEAD)
    }

    pub(crate) async fn reserve_hls(
        &self,
        bitrate_kbps: u32,
        duration: i32,
        on_demand: bool,
    ) -> anyhow::Result<Option<Reservation>> {
        // Add 25% for variable bitrate and 1 MiB for the playlist, container and filesystem.
        let audio = u64::from(bitrate_kbps) * 125 * u64::try_from(duration).unwrap_or_default();
        let bytes = audio + audio / 4 + ENCODE_OVERHEAD;
        let storage = self.clone();
        let mut last_sweep = self.hls.admission.clone().lock_owned().await;
        tokio::task::spawn_blocking(move || {
            let root = storage.root.join(HLS_DIRECTORY);
            let cache = &storage.hls;
            let needed = cache
                .config
                .min_free_bytes
                .saturating_add(cache.reserved.load(Ordering::Relaxed))
                .saturating_add(bytes);
            if fs4::available_space(&root)? < needed {
                if !on_demand
                    || last_sweep.is_some_and(|at| at.elapsed() < SWEEP_INTERVAL)
                    || fs4::total_space(&root)? < needed
                {
                    return Ok(None);
                }
                *last_sweep = Some(Instant::now());
                storage.evict_cold_variants(&root, needed)?;
                if fs4::available_space(&root)? < needed {
                    return Ok(None);
                }
            }
            cache.reserved.fetch_add(bytes, Ordering::Relaxed);
            Ok(Some(Reservation { cache: Arc::clone(cache), bytes }))
        })
        .await?
    }

    fn evict_cold_variants(&self, root: &Path, needed: u64) -> io::Result<()> {
        let mut oldest = BinaryHeap::new();
        for entry in fs::read_dir(root)? {
            let entry = entry?;
            let Ok(hash) = entry.file_name().into_string() else { continue };
            if hash.len() != 64 || !hash.bytes().all(|b| b.is_ascii_hexdigit()) || !entry.file_type()?.is_dir() {
                continue;
            }
            for quality in crate::transcode::WARMUP_QUALITIES {
                let path = entry.path().join(quality.slug());
                if self.hls.ready.contains_key(&format!("{hash}:{}", quality.slug())) {
                    continue;
                }
                if let Some(used) = cold_variant(&path) {
                    oldest.push((used, hash.clone(), quality));
                    if oldest.len() > MAX_CANDIDATES {
                        oldest.pop();
                    }
                }
            }
        }
        for (_, hash, quality) in oldest.into_sorted_vec() {
            if fs4::available_space(root)? >= needed {
                break;
            }
            let path = root.join(&hash).join(quality.slug());
            if let Err(error) = self.evict_variant(&path, &hash, quality) {
                tracing::warn!(%error, path = %path.display(), "Cannot evict HLS rendition");
            }
        }
        Ok(())
    }

    fn evict_variant(&self, path: &Path, hash: &str, quality: AudioQuality) -> io::Result<()> {
        let playlist = File::open(path.join(HLS_INDEX))?;
        let media = File::open(path.join(HLS_MEDIA))?;
        if playlist.try_lock().is_err()
            || media.try_lock().is_err()
            || self.hls.ready.contains_key(&format!("{hash}:{}", quality.slug()))
            || cold_variant(path).is_none()
        {
            return Ok(());
        }
        // Never recursively delete a hash directory: it may contain a live .part.
        fs::remove_file(path.join(HLS_INDEX))?;
        self.forget_variant(hash, quality);
        fs::remove_file(path.join(HLS_MEDIA))?;
        fs::remove_dir(path)
    }
}

fn cold_variant(path: &Path) -> Option<SystemTime> {
    if !path.symlink_metadata().ok()?.is_dir() {
        return None;
    }
    let mut used = SystemTime::UNIX_EPOCH;
    for name in [HLS_INDEX, HLS_MEDIA] {
        let metadata = path.join(name).symlink_metadata().ok()?;
        if !metadata.is_file() {
            return None;
        }
        used = used.max(metadata.modified().ok()?);
        if let Ok(accessed) = metadata.accessed() {
            used = used.max(accessed);
        }
    }
    (used.elapsed().ok()? >= RECENT).then_some(used)
}

#[cfg(test)]
mod tests;
