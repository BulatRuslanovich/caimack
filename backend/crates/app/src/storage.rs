// SPDX-License-Identifier: AGPL-3.0-only

pub mod reconcile;
mod source;
pub(crate) use source::AudioSource;

use std::collections::HashSet;
use std::path::{Component, Path, PathBuf};
use std::sync::{Arc, Mutex};

use anyhow::{Context, bail};
use media::ffmpeg::{HLS_INDEX, HLS_MEDIA};
use media::images::{LARGE_EDGE, Rendition, THUMB_EDGE};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWriteExt};
use uuid::Uuid;

use crate::library::settings::AudioQuality;
use crate::text::hex_lower;
use crate::{AppError, AppResult};

pub const MUSIC_DIRECTORY: &str = "music";
pub const COVER_DIRECTORY: &str = "covers";
pub const ARTIST_IMAGE_DIRECTORY: &str = "artists";
pub const PLAYLIST_COVER_DIRECTORY: &str = "playlists";
pub const HLS_DIRECTORY: &str = "hls";
pub const LIBRARY_DIRECTORY: &str = "library";
pub const AUDIOBOOKS_DIRECTORY: &str = "audiobooks";

const BUFFER_SIZE: usize = 64 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum CoverSize {
    #[default]
    Full,
    Thumb,
    Large,
}

impl CoverSize {
    pub fn parse(value: &str) -> Option<Self> {
        Some(match value.trim().to_ascii_lowercase().as_str() {
            "full" | "0" => Self::Full,
            "thumb" | "1" => Self::Thumb,
            "large" | "2" => Self::Large,
            _ => return None,
        })
    }
}

/// Keep the bytes, metadata and HTTP validators tied to one open file even
/// if the catalog renames it or replaces its directory entry.
pub struct OpenedFile {
    pub file: tokio::fs::File,
    pub metadata: std::fs::Metadata,
}

impl OpenedFile {
    pub async fn open(path: &Path) -> AppResult<Option<Self>> {
        let file = match tokio::fs::File::open(path).await {
            Ok(file) => file,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(error) => return Err(AppError::internal(error)),
        };
        let metadata = file.metadata().await.map_err(AppError::internal)?;
        Ok(metadata.is_file().then_some(Self { file, metadata }))
    }
}

#[derive(Debug, Clone)]
pub struct StoredFile {
    pub relative_path: String,
    pub size_bytes: i64,
    pub content_hash: String,
}

#[derive(Debug, Clone)]
pub struct Storage {
    root: PathBuf,

    ready_variants: Arc<Mutex<HashSet<String>>>,
}

impl Storage {
    pub fn open(root: &Path) -> anyhow::Result<Self> {
        for directory in
            [MUSIC_DIRECTORY, COVER_DIRECTORY, ARTIST_IMAGE_DIRECTORY, PLAYLIST_COVER_DIRECTORY, HLS_DIRECTORY]
        {
            std::fs::create_dir_all(root.join(directory))
                .with_context(|| format!("Could not create {} in the storage root", directory))?;
        }
        let root = root.canonicalize().with_context(|| format!("Storage root {} is not usable", root.display()))?;
        media::ffmpeg::cleanup_partial_hls(&root.join(HLS_DIRECTORY))
            .context("Could not clean up interrupted HLS renditions")?;
        tracing::info!(folder = %root.display(), "Music storage ready");
        Ok(Self { root, ready_variants: Arc::default() })
    }

    pub fn resolve(&self, relative: &str) -> anyhow::Result<PathBuf> {
        let path = Path::new(relative);
        if relative.trim().is_empty() || relative.contains(':') {
            bail!("Rejected storage path '{relative}'");
        }
        if !path.components().all(|part| matches!(part, Component::Normal(_))) {
            bail!("Rejected storage path '{relative}'");
        }
        Ok(self.root.join(path))
    }

    pub async fn existing(&self, relative: &str) -> Option<PathBuf> {
        let path = self.resolve(relative).ok()?;
        tokio::fs::metadata(&path).await.ok()?.is_file().then_some(path)
    }

    pub fn is_library(relative: &str) -> bool {
        Path::new(relative).components().next() == Some(Component::Normal(LIBRARY_DIRECTORY.as_ref()))
    }

    pub async fn library_root(&self) -> Option<PathBuf> {
        let root = self.root.join(LIBRARY_DIRECTORY);
        tokio::fs::metadata(&root).await.ok()?.is_dir().then_some(root)
    }

    pub fn audiobooks_root(&self) -> PathBuf {
        self.root.join(AUDIOBOOKS_DIRECTORY)
    }

    pub(crate) async fn archive_replaced_track(&self, track: Uuid, relative: &str) -> anyhow::Result<()> {
        let source = self.resolve(relative)?;
        let name = source.file_name().context("Missing audio file name")?;
        let backups = self.root.join(".track-backups").join(track.to_string());
        tokio::fs::create_dir_all(&backups).await?;
        // Reserve a fresh directory so a later replacement can never overwrite an earlier backup.
        let target = backups.join(Uuid::now_v7().to_string());
        tokio::fs::create_dir(&target).await?;
        tokio::fs::rename(&source, target.join(name)).await?;
        Ok(())
    }

    pub(crate) fn delete_blocking(&self, relative: &str) {
        if relative.trim().is_empty() {
            return;
        }
        if Self::is_library(relative) {
            tracing::debug!("Kept {relative}: files in the music folder are never deleted");
            return;
        }
        match self.resolve(relative) {
            Ok(path) => remove_file(&path),
            Err(error) => tracing::error!("Could not delete {relative} from storage: {error}"),
        }
    }

    pub async fn save_track(
        &self,
        mut input: impl AsyncRead + Unpin,
        extension: &str,
        max_bytes: i64,
    ) -> AppResult<StoredFile> {
        let valid_extension = extension.len() >= 2
            && extension.len() <= 6
            && extension.starts_with('.')
            && extension[1..].chars().all(|c| c.is_ascii_alphanumeric());
        if !valid_extension {
            return Err(AppError::Internal(anyhow::anyhow!("Rejected storage extension '{extension}'")));
        }

        let id = Uuid::now_v7().simple().to_string();
        let relative_path = format!("{MUSIC_DIRECTORY}/{}/{}/{id}{extension}", &id[30..], &id[28..30]);
        let path = self.resolve(&relative_path)?;
        if let Some(parent) = path.parent() {
            tokio::fs::create_dir_all(parent).await.context("Could not create the music directory")?;
        }

        // Create the cleanup guard together with the file: cancelling while the blocking
        // open is running must also clean up the file it eventually creates.
        let (file, mut partial) = tokio::task::spawn_blocking(move || -> anyhow::Result<_> {
            let file =
                std::fs::File::create_new(&path).with_context(|| format!("Could not create {}", path.display()))?;
            Ok((file, PartialUpload::new(path)))
        })
        .await
        .map_err(AppError::internal)??;
        let (size_bytes, content_hash) = write_hashed(&mut input, tokio::fs::File::from_std(file), max_bytes).await?;
        partial.persist();
        Ok(StoredFile { relative_path, size_bytes, content_hash })
    }

    pub fn cover_variant(cover_path: &str, size: CoverSize) -> String {
        let stem = cover_path.strip_suffix(".webp").unwrap_or(cover_path);
        match size {
            CoverSize::Full => cover_path.to_owned(),
            CoverSize::Thumb => format!("{stem}.thumb.webp"),
            CoverSize::Large => format!("{stem}.large.webp"),
        }
    }

    pub async fn save_renditions(&self, directory: &str, owner: Uuid, renditions: &[Rendition]) -> AppResult<String> {
        let full_path = format!("{directory}/{}.webp", owner.simple());
        let base_edge = renditions
            .iter()
            .map(|r| r.edge)
            .filter(|&edge| edge != LARGE_EDGE)
            .max()
            .or_else(|| renditions.iter().map(|r| r.edge).max())
            .ok_or_else(|| AppError::Internal(anyhow::anyhow!("An image needs at least one rendition")))?;

        for rendition in renditions {
            let relative = if rendition.edge == base_edge {
                full_path.clone()
            } else if rendition.edge == LARGE_EDGE {
                Self::cover_variant(&full_path, CoverSize::Large)
            } else if rendition.edge == THUMB_EDGE {
                Self::cover_variant(&full_path, CoverSize::Thumb)
            } else {
                continue;
            };
            let path = self.resolve(&relative)?;
            if let Some(parent) = path.parent() {
                tokio::fs::create_dir_all(parent).await.context("Could not create the image directory")?;
            }
            tokio::fs::write(&path, &rendition.webp).await.with_context(|| format!("Could not write {relative}"))?;
        }
        Ok(full_path)
    }

    pub(crate) async fn delete_cover(&self, cover_path: &str) {
        let storage = self.clone();
        let path = cover_path.to_owned();
        media::cleanup::run(move || storage.delete_cover_blocking(&path)).await;
    }

    pub(crate) fn delete_cover_blocking(&self, cover_path: &str) {
        for size in [CoverSize::Full, CoverSize::Thumb, CoverSize::Large] {
            self.delete_blocking(&Self::cover_variant(cover_path, size));
        }
    }

    pub fn hls_variant_dir(&self, content_hash: &str, quality: AudioQuality) -> anyhow::Result<PathBuf> {
        self.resolve(&format!("{HLS_DIRECTORY}/{content_hash}/{}", quality.slug()))
    }

    pub async fn hls_variant_ready(&self, content_hash: &str, quality: AudioQuality) -> anyhow::Result<bool> {
        let key = format!("{content_hash}:{}", quality.slug());
        if self.ready_variants.lock().is_ok_and(|ready| ready.contains(&key)) {
            return Ok(true);
        }
        let storage = self.clone();
        let hash = content_hash.to_owned();
        tokio::task::spawn_blocking(move || storage.check_variant(&hash, quality)).await?
    }

    // Also called from the blocking warmup batch.
    pub(crate) fn check_variant(&self, content_hash: &str, quality: AudioQuality) -> anyhow::Result<bool> {
        let directory = self.hls_variant_dir(content_hash, quality)?;
        for name in [HLS_INDEX, HLS_MEDIA] {
            match directory.join(name).metadata() {
                Ok(meta) if meta.is_file() => continue,
                Err(error) if error.kind() != std::io::ErrorKind::NotFound => return Err(error.into()),
                _ => {
                    self.forget_variant(content_hash, quality);
                    return Ok(false);
                }
            }
        }
        if let Ok(mut known) = self.ready_variants.lock() {
            known.insert(format!("{content_hash}:{}", quality.slug()));
        }
        Ok(true)
    }

    pub(crate) fn forget_variant(&self, content_hash: &str, quality: AudioQuality) {
        if let Ok(mut known) = self.ready_variants.lock() {
            known.remove(&format!("{content_hash}:{}", quality.slug()));
        }
    }

    pub(crate) async fn delete_transcodes(&self, content_hash: &str) {
        let storage = self.clone();
        let hash = content_hash.to_owned();
        media::cleanup::run(move || storage.delete_transcodes_blocking(&hash)).await;
    }

    pub(crate) fn delete_transcodes_blocking(&self, content_hash: &str) {
        for quality in crate::transcode::WARMUP_QUALITIES {
            self.forget_variant(content_hash, quality);
        }
        match self.resolve(&format!("{HLS_DIRECTORY}/{content_hash}")) {
            Ok(path) => media::cleanup::remove_dir(&path),
            Err(error) => tracing::error!("Could not delete the transcodes of {content_hash}: {error}"),
        }
    }

    pub async fn available_bytes(&self) -> u64 {
        let path = self.root.join(MUSIC_DIRECTORY);
        tokio::task::spawn_blocking(move || fs4::available_space(path).unwrap_or(0)).await.unwrap_or(0)
    }
}

pub(crate) struct PartialUpload(Option<PathBuf>);

impl PartialUpload {
    pub(crate) fn new(path: PathBuf) -> Self {
        Self(Some(path))
    }

    pub(crate) fn persist(&mut self) {
        self.0 = None;
    }
}

impl Drop for PartialUpload {
    fn drop(&mut self) {
        if let Some(path) = self.0.take() {
            media::cleanup::defer(move || remove_file(&path));
        }
    }
}

async fn write_hashed(
    input: &mut (impl AsyncRead + Unpin),
    mut file: tokio::fs::File,
    max_bytes: i64,
) -> AppResult<(i64, String)> {
    let mut hasher = Sha256::new();
    let mut buffer = vec![0u8; BUFFER_SIZE];
    let mut size: i64 = 0;

    loop {
        let read = input.read(&mut buffer).await.context("The upload was interrupted")?;
        if read == 0 {
            break;
        }
        size += i64::try_from(read).unwrap_or(i64::MAX);
        if size > max_bytes {
            return Err(
                AppError::payload_too_large("The file exceeds the {0} MB upload limit.").arg(max_bytes / (1024 * 1024))
            );
        }
        hasher.update(&buffer[..read]);
        file.write_all(&buffer[..read]).await.context("Could not write the upload")?;
    }
    file.flush().await.context("Could not write the upload")?;

    Ok((size, hex_lower(&hasher.finalize())))
}

pub fn hash_file(path: &Path) -> std::io::Result<(i64, String)> {
    use std::io::Read;

    let mut file = std::fs::File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buffer = vec![0u8; BUFFER_SIZE];
    let mut size: i64 = 0;
    loop {
        let read = file.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        size += i64::try_from(read).unwrap_or(i64::MAX);
        hasher.update(&buffer[..read]);
    }
    Ok((size, hex_lower(&hasher.finalize())))
}

pub(crate) fn remove_file(path: &Path) {
    match std::fs::remove_file(path) {
        Ok(()) => {}
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => tracing::error!("Could not delete {} from storage: {error}", path.display()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn storage() -> Storage {
        Storage { root: PathBuf::from("/storage"), ready_variants: Arc::default() }
    }

    #[test]
    fn relative_paths_resolve_under_the_root() {
        assert_eq!(storage().resolve("music/ab/cd/x.mp3").unwrap(), PathBuf::from("/storage/music/ab/cd/x.mp3"));
    }

    #[test]
    fn escaping_paths_are_rejected() {
        let storage = storage();
        assert!(
            ["../etc/passwd", "/etc/passwd", "music/../../x", "C:/x", ""].iter().all(|p| storage.resolve(p).is_err())
        );
    }

    #[test]
    fn cover_variants_sit_next_to_the_full_image() {
        let base = "covers/abc.webp";
        assert_eq!(
            [CoverSize::Full, CoverSize::Thumb, CoverSize::Large].map(|size| Storage::cover_variant(base, size)),
            ["covers/abc.webp", "covers/abc.thumb.webp", "covers/abc.large.webp"]
        );
    }

    #[tokio::test]
    async fn files_in_the_music_folder_are_never_deleted() {
        let dir = std::env::temp_dir().join(format!("caimack-storage-{}", Uuid::now_v7().simple()));
        let storage = Storage::open(&dir).unwrap();
        std::fs::create_dir_all(dir.join("library/Artist")).unwrap();
        std::fs::write(dir.join("library/Artist/song.mp3"), b"music").unwrap();
        std::fs::write(dir.join("music/upload.mp3"), b"upload").unwrap();

        storage.delete_blocking("library/Artist/song.mp3");
        storage.delete_blocking("music/upload.mp3");

        assert!(dir.join("library/Artist/song.mp3").is_file());
        assert!(!dir.join("music/upload.mp3").exists());
        assert_eq!(storage.library_root().await, Some(storage.root.join("library")));
        assert!(Storage::is_library("library/x.mp3") && !Storage::is_library("music/library/x.mp3"));
        assert_eq!(hash_file(&dir.join("library/Artist/song.mp3")).unwrap().0, 5);
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[tokio::test]
    async fn cancelling_an_upload_discards_the_partial_file() -> anyhow::Result<()> {
        let dir = std::env::temp_dir().join(format!("caimack-upload-{}", Uuid::now_v7()));
        let storage = Storage::open(&dir)?;
        let (mut writer, reader) = tokio::io::duplex(1);
        let upload = tokio::spawn(async move { storage.save_track(reader, ".mp3", 10).await });
        // The second byte can enter the pipe only after save_track has opened the file.
        writer.write_all(b"ab").await?;
        upload.abort();
        assert!(upload.await.unwrap_err().is_cancelled());
        tokio::time::timeout(std::time::Duration::from_secs(3), async {
            while walkdir::WalkDir::new(&dir).into_iter().any(|entry| entry.unwrap().file_type().is_file()) {
                tokio::time::sleep(std::time::Duration::from_millis(10)).await;
            }
        })
        .await?;
        std::fs::remove_dir_all(dir)?;
        Ok(())
    }

    #[tokio::test]
    async fn upload_is_hashed_and_limited() {
        let dir = std::env::temp_dir().join(format!("caimack-storage-{}", Uuid::now_v7().simple()));
        let storage = Storage::open(&dir).unwrap();

        let stored = storage.save_track(&b"abc"[..], ".mp3", 10).await.unwrap();
        let too_big = storage.save_track(&b"0123456789x"[..], ".mp3", 10).await;

        assert_eq!(
            (stored.size_bytes, stored.content_hash.as_str(), too_big.map(|_| ()).map_err(|e| e.status())),
            (3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Err(413))
        );
        std::fs::remove_dir_all(dir).unwrap();
    }
}
