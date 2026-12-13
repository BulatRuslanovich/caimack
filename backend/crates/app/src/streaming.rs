// SPDX-License-Identifier: AGPL-3.0-only

use std::path::Path;
use std::time::{Duration, UNIX_EPOCH};

use moka::sync::Cache;
use sqlx::PgPool;
use uuid::Uuid;

use crate::library::settings::AudioQuality;
use crate::storage::{CoverSize, OpenedFile, Storage};
use crate::transcode::{self, TranscodeQueue, TranscodeRequest};
use crate::{AppError, AppResult};

pub struct TrackFile {
    pub source: OpenedFile,
    pub content_type: String,
    pub etag: String,
}

pub async fn open_track(db: &PgPool, storage: &Storage, id: Uuid) -> AppResult<TrackFile> {
    let track = sqlx::query!(
        r#"SELECT file_path AS "file_path!", mime_type AS "mime_type!", content_hash AS "content_hash!"
           FROM readable_tracks WHERE id = $1"#,
        id
    )
    .fetch_optional(db)
    .await?
    .ok_or_else(|| AppError::not_found("Track not found."))?;

    let Some(source) = OpenedFile::open(&storage.resolve(&track.file_path)?).await? else {
        tracing::error!("Track {id} is registered at {} but the file is missing from storage", track.file_path);
        return Err(AppError::not_found("The audio file for this track is missing from storage."));
    };

    Ok(TrackFile { source, content_type: track.mime_type, etag: format!("\"{}\"", track.content_hash) })
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum HlsUnavailable {
    Original,
    Preparing,
    Busy,
}

pub struct HlsMaster {
    pub playlist: Result<String, HlsUnavailable>,
    pub etag: String,
}

pub async fn hls_master(
    db: &PgPool,
    storage: &Storage,
    queue: &TranscodeQueue,
    id: Uuid,
    max_quality: AudioQuality,
    fixed_quality: bool,
) -> AppResult<HlsMaster> {
    if max_quality == AudioQuality::Original {
        return Err(AppError::validation("Original is not an HLS quality cap."));
    }
    let (cache_hash, codec, bitrate_kbps): (String, Option<String>, Option<i32>) = sqlx::query_as(
        "SELECT COALESCE(media_cache_hash,content_hash),codec,bitrate_kbps FROM readable_tracks WHERE id=$1",
    )
    .bind(id)
    .fetch_optional(db)
    .await?
    .ok_or_else(|| AppError::not_found("Track not found."))?;

    if !fixed_quality && !transcode::worthwhile(max_quality, codec.as_deref(), bitrate_kbps) {
        return Ok(HlsMaster { playlist: Err(HlsUnavailable::Original), etag: format!("\"{cache_hash}-original\"") });
    }

    let mut ready = Vec::new();
    let mut pending = Vec::new();
    for quality in transcode::WARMUP_QUALITIES {
        let wanted = fixed_quality || transcode::worthwhile(quality, codec.as_deref(), bitrate_kbps);
        if (fixed_quality && quality != max_quality) || quality > max_quality {
            continue;
        }
        if storage.hls_variant_ready(&cache_hash, quality).await? {
            ready.push(quality);
        } else if wanted {
            pending.push(quality);
        }
    }
    let request = |quality| TranscodeRequest { track_id: id, cache_hash: cache_hash.clone(), quality };
    let mut preparing = false;
    for quality in pending {
        preparing |= queue.ensure_urgent(request(quality));
    }

    if ready.is_empty() {
        let (reason, state) =
            if preparing { (HlsUnavailable::Preparing, "preparing") } else { (HlsUnavailable::Busy, "busy") };
        return Ok(HlsMaster { playlist: Err(reason), etag: format!("\"{cache_hash}-hls-{state}\"") });
    }

    let mut playlist = String::from("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n");
    for quality in &ready {
        let bandwidth = quality.hls_kbps().unwrap_or_default() * 1000;
        playlist.push_str(&format!(
            "#EXT-X-STREAM-INF:BANDWIDTH={bandwidth},AVERAGE-BANDWIDTH={bandwidth},CODECS=\"mp4a.40.2\"\n{cache_hash}/{}/{}\n",
            quality.slug(),
            media::ffmpeg::HLS_INDEX
        ));
    }
    let version = ready.iter().map(|q| q.slug()).collect::<Vec<_>>().join("-");
    Ok(HlsMaster { playlist: Ok(playlist), etag: format!("\"{cache_hash}-hls-v2-{version}\"") })
}

#[derive(Clone)]
pub struct HashCache(Cache<Uuid, String>);

impl Default for HashCache {
    fn default() -> Self {
        Self(Cache::builder().max_capacity(10_000).time_to_idle(Duration::from_secs(3600)).build())
    }
}

impl HashCache {
    pub fn forget(&self, id: Uuid) {
        self.0.invalidate(&id);
    }
}

pub struct HlsAsset {
    pub source: OpenedFile,
    pub content_type: &'static str,
    pub etag: String,
}

pub async fn hls_asset(
    db: &PgPool,
    storage: &Storage,
    hashes: &HashCache,
    id: Uuid,
    quality: AudioQuality,
    file_name: &str,
    version: Option<&str>,
) -> AppResult<HlsAsset> {
    let not_found = || AppError::not_found("HLS asset not found.");
    if quality == AudioQuality::Original || ![media::ffmpeg::HLS_INDEX, media::ffmpeg::HLS_MEDIA].contains(&file_name) {
        return Err(not_found());
    }

    // Only an exact version can reuse the cached mapping. Legacy URLs must
    // revalidate, and a new master can arrive before local invalidation.
    let cached = version.and_then(|v| hashes.0.get(&id).filter(|hash| hash == v));
    let content_hash = match cached {
        Some(hash) => hash,
        None => {
            let hash: String =
                sqlx::query_scalar("SELECT COALESCE(media_cache_hash,content_hash) FROM readable_tracks WHERE id = $1")
                    .bind(id)
                    .fetch_optional(db)
                    .await?
                    .ok_or_else(|| AppError::not_found("Track not found."))?;
            if version.is_some_and(|v| v != hash) {
                return Err(not_found());
            }
            hashes.0.insert(id, hash.clone());
            hash
        }
    };

    let Some(source) = storage.open_hls_asset(&content_hash, quality, file_name).await? else {
        storage.forget_variant(&content_hash, quality);
        return Err(not_found());
    };
    let content_type = if file_name.ends_with(".m3u8") { "application/vnd.apple.mpegurl" } else { "audio/mp4" };
    Ok(HlsAsset { source, content_type, etag: format!("\"{content_hash}-hls-{}-{file_name}\"", quality.slug()) })
}

pub async fn waveform(db: &PgPool, id: Uuid) -> AppResult<Vec<i32>> {
    let waveform = sqlx::query_scalar!(
        r#"SELECT c.waveform AS "waveform!"
           FROM track_cues c JOIN tracks t ON t.id = c.track_id AND t.content_hash = c.source_hash
           WHERE c.track_id = $1 AND c.version = $2 AND c.succeeded AND c.waveform IS NOT NULL"#,
        id,
        media::cues::VERSION
    )
    .fetch_optional(db)
    .await?
    .ok_or_else(|| AppError::not_found("The waveform is not ready yet."))?;
    Ok(waveform.into_iter().map(i32::from).collect())
}

pub struct ImageFile {
    pub source: OpenedFile,
    pub content_type: &'static str,
    pub etag: String,
}

pub async fn track_cover(db: &PgPool, storage: &Storage, id: Uuid, size: CoverSize) -> AppResult<ImageFile> {
    let cover = sqlx::query!(
        "SELECT t.album_id, a.cover_path FROM tracks t LEFT JOIN albums a ON a.id=t.album_id WHERE t.id=$1",
        id
    )
    .fetch_optional(db)
    .await?;
    let cover = cover
        .filter(|row| row.album_id.is_some())
        .ok_or_else(|| AppError::not_found("This track has no cover art."))?;
    let path =
        cover.cover_path.filter(|p| !p.is_empty()).ok_or_else(|| AppError::not_found("This album has no cover art"))?;
    open_variant(storage, &path, size).await
}

pub async fn album_cover(db: &PgPool, storage: &Storage, id: Uuid, size: CoverSize) -> AppResult<ImageFile> {
    let path =
        sqlx::query_scalar!("SELECT cover_path FROM albums WHERE id = $1", id).fetch_optional(db).await?.flatten();
    let path = path.filter(|p| !p.is_empty()).ok_or_else(|| AppError::not_found("This album has no cover art"))?;
    open_variant(storage, &path, size).await
}

pub async fn artist_image(db: &PgPool, storage: &Storage, id: Uuid, size: CoverSize) -> AppResult<ImageFile> {
    let path =
        sqlx::query_scalar!("SELECT image_path FROM artists WHERE id = $1", id).fetch_optional(db).await?.flatten();
    let path = path.filter(|p| !p.is_empty()).ok_or_else(|| AppError::not_found("This artist has no photo."))?;
    open_variant(storage, &path, size).await
}

pub async fn playlist_cover(
    db: &PgPool,
    storage: &Storage,
    user: Uuid,
    id: Uuid,
    size: CoverSize,
) -> AppResult<ImageFile> {
    let path =
        sqlx::query_scalar!("SELECT cover_path FROM playlists WHERE id = $1 AND (user_id = $2 OR is_public)", id, user)
            .fetch_optional(db)
            .await?
            .flatten();
    let path = path.filter(|p| !p.is_empty()).ok_or_else(|| AppError::not_found("This playlist has no cover art."))?;
    open_variant(storage, &path, size).await
}

async fn open_variant(storage: &Storage, base: &str, size: CoverSize) -> AppResult<ImageFile> {
    let ladder: &[CoverSize] = match size {
        CoverSize::Large => &[CoverSize::Large, CoverSize::Full, CoverSize::Thumb],
        CoverSize::Thumb => &[CoverSize::Thumb, CoverSize::Full],
        CoverSize::Full => &[CoverSize::Full, CoverSize::Thumb],
    };
    for &step in ladder {
        let relative = Storage::cover_variant(base, step);
        if let Some(source) = OpenedFile::open(&storage.resolve(&relative)?).await? {
            return Ok(image_file(source, &relative));
        }
    }
    tracing::warn!("An image is missing at {base}");
    Err(AppError::not_found("The image file is missing from storage."))
}

fn image_file(source: OpenedFile, relative: &str) -> ImageFile {
    let metadata = &source.metadata;
    let stamp =
        metadata.modified().ok().and_then(|at| at.duration_since(UNIX_EPOCH).ok()).map_or(0, |d| d.as_nanos() / 100);
    let content_type =
        match Path::new(relative).extension().and_then(|e| e.to_str()).map(str::to_ascii_lowercase).as_deref() {
            Some("png") => "image/png",
            Some("gif") => "image/gif",
            Some("jpg" | "jpeg") => "image/jpeg",
            _ => "image/webp",
        };
    let etag = format!("\"{stamp:x}-{:x}\"", metadata.len());
    ImageFile { source, content_type, etag }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn image_fallback_only_skips_missing_files() -> anyhow::Result<()> {
        let root = tempfile::tempdir()?;
        let storage = Storage::open(root.path())?;
        let base = "covers/test.webp";
        assert!(matches!(open_variant(&storage, base, CoverSize::Large).await, Err(AppError::NotFound(_))));
        tokio::fs::write(storage.resolve(base)?, b"image").await?;
        let image = open_variant(&storage, base, CoverSize::Large).await?;
        assert_eq!(image.source.metadata.len(), 5);
        assert!(image.etag.ends_with("-5\""));

        #[cfg(unix)]
        {
            let large = storage.resolve(&Storage::cover_variant(base, CoverSize::Large))?;
            tokio::fs::symlink(&large, &large).await?;
            assert!(matches!(open_variant(&storage, base, CoverSize::Large).await, Err(AppError::Internal(_))));
        }
        Ok(())
    }
}
