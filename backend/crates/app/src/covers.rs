// SPDX-License-Identifier: AGPL-3.0-only

use media::images::{self, ImageError, Rendition};
use sqlx::PgPool;
use uuid::Uuid;

use crate::catalog::dto::{AlbumDto, ArtistDto};
use crate::catalog::{albums, artists};
use crate::library::playlists::{self, PlaylistDto};
use crate::storage::{ARTIST_IMAGE_DIRECTORY, COVER_DIRECTORY, PLAYLIST_COVER_DIRECTORY, Storage};
use crate::upload::cover::PreparedCover;
use crate::{AppError, AppResult};

pub const MAX_IMAGE_BYTES: i64 = 8 * 1024 * 1024;

const ALLOWED_CONTENT_TYPES: [&str; 3] = ["image/jpeg", "image/png", "image/webp"];
const ALLOWED_EXTENSIONS: [&str; 4] = ["jpg", "jpeg", "png", "webp"];

pub struct UploadedImage {
    pub bytes: Vec<u8>,
    pub content_type: Option<String>,
    pub file_name: String,
}

pub async fn accept(image: UploadedImage) -> AppResult<Vec<Rendition>> {
    accept_for_edges(image, &images::EDGES).await
}

pub(crate) async fn accept_for_edges(image: UploadedImage, edges: &'static [u32]) -> AppResult<Vec<Rendition>> {
    if image.bytes.is_empty() {
        return Err(AppError::validation("No image was provided."));
    }
    if i64::try_from(image.bytes.len()).unwrap_or(i64::MAX) > MAX_IMAGE_BYTES {
        return Err(AppError::payload_too_large("The file exceeds the {0} MB upload limit.")
            .arg(MAX_IMAGE_BYTES / (1024 * 1024)));
    }
    let content_type = image.content_type.unwrap_or_default().to_ascii_lowercase();
    if !ALLOWED_CONTENT_TYPES.contains(&content_type.as_str()) {
        return Err(AppError::validation("Only JPEG, PNG and WebP images are accepted."));
    }
    let extension = std::path::Path::new(&image.file_name)
        .extension()
        .and_then(|e| e.to_str())
        .map(str::to_ascii_lowercase)
        .unwrap_or_default();
    if !ALLOWED_EXTENSIONS.contains(&extension.as_str()) {
        return Err(AppError::validation("Only .jpg, .png and .webp files are accepted."));
    }

    renditions_for_edges(image.bytes, edges).await
}

pub async fn renditions(bytes: Vec<u8>) -> AppResult<Vec<Rendition>> {
    renditions_for_edges(bytes, &images::EDGES).await
}

async fn renditions_for_edges(bytes: Vec<u8>, edges: &'static [u32]) -> AppResult<Vec<Rendition>> {
    let set = tokio::task::spawn_blocking(move || images::square_webp_set(&bytes, edges))
        .await
        .map_err(AppError::internal)?;
    set.map_err(|error| match error {
        ImageError::TooManyPixels => AppError::validation("That image has too many pixels to process."),
        ImageError::Unreadable => AppError::validation("That file could not be read as an image."),
    })
}

#[derive(Clone, Copy)]
enum Target {
    Album(Uuid),
    Artist(Uuid),
    Playlist { id: Uuid, user: Uuid },
}

impl Target {
    async fn lock_path<'e>(self, db: impl sqlx::PgExecutor<'e>) -> AppResult<Option<String>> {
        let (row, missing) = match self {
            Self::Album(id) => (
                sqlx::query_scalar!("SELECT cover_path FROM albums WHERE id=$1 FOR UPDATE", id)
                    .fetch_optional(db)
                    .await?,
                "Album not found.",
            ),
            Self::Artist(id) => (
                sqlx::query_scalar!("SELECT image_path FROM artists WHERE id=$1 FOR UPDATE", id)
                    .fetch_optional(db)
                    .await?,
                "Artist not found.",
            ),
            Self::Playlist { id, user } => (
                sqlx::query_scalar!("SELECT cover_path FROM playlists WHERE id=$1 AND user_id=$2 FOR UPDATE", id, user)
                    .fetch_optional(db)
                    .await?,
                "Playlist not found.",
            ),
        };
        row.ok_or_else(|| AppError::not_found(missing))
    }

    async fn replace(self, db: &PgPool, storage: &Storage, image: Option<UploadedImage>) -> AppResult<()> {
        let mut prepared = if let Some(image) = image {
            // Check access before decoding, then recheck under the write lock.
            self.lock_path(db).await?;
            let set = accept(image).await?;
            let directory = match self {
                Self::Album(_) => COVER_DIRECTORY,
                Self::Artist(_) => ARTIST_IMAGE_DIRECTORY,
                Self::Playlist { .. } => PLAYLIST_COVER_DIRECTORY,
            };
            Some(PreparedCover::save(storage, directory, &set).await?)
        } else {
            None
        };
        let mut tx = db.begin().await?;
        let old = self.lock_path(&mut *tx).await?;
        let path = prepared.as_ref().map(PreparedCover::path);
        if path.is_none() && old.is_none() {
            return Ok(());
        }
        match self {
            Self::Album(id) => {
                sqlx::query!("UPDATE albums SET cover_path = $2 WHERE id = $1", id, path).execute(&mut *tx).await?
            }
            Self::Artist(id) => {
                sqlx::query!("UPDATE artists SET image_path = $2 WHERE id = $1", id, path).execute(&mut *tx).await?
            }
            Self::Playlist { id, .. } => {
                sqlx::query!(
                    "UPDATE playlists SET cover_path = $2, updated_at = $3 WHERE id = $1",
                    id,
                    path,
                    chrono::Utc::now()
                )
                .execute(&mut *tx)
                .await?
            }
        };
        // Once COMMIT is sent its outcome can be unknown to a cancelled request.
        if let Some(cover) = &mut prepared {
            cover.publish(&mut tx).await?;
        }
        tx.commit().await?;
        if let Some(old) = old {
            storage.delete_cover(&old).await;
        }
        Ok(())
    }
}

pub async fn set_album_cover(db: &PgPool, storage: &Storage, id: Uuid, image: UploadedImage) -> AppResult<AlbumDto> {
    Target::Album(id).replace(db, storage, Some(image)).await?;
    albums::get_summary(db, id).await
}

pub async fn remove_album_cover(db: &PgPool, storage: &Storage, id: Uuid) -> AppResult<()> {
    Target::Album(id).replace(db, storage, None).await
}

pub async fn set_artist_image(db: &PgPool, storage: &Storage, id: Uuid, image: UploadedImage) -> AppResult<ArtistDto> {
    Target::Artist(id).replace(db, storage, Some(image)).await?;
    artists::get_summary(db, id).await
}

pub async fn remove_artist_image(db: &PgPool, storage: &Storage, id: Uuid) -> AppResult<()> {
    Target::Artist(id).replace(db, storage, None).await
}

pub async fn set_playlist_cover(
    db: &PgPool,
    storage: &Storage,
    user: Uuid,
    id: Uuid,
    image: UploadedImage,
) -> AppResult<PlaylistDto> {
    Target::Playlist { id, user }.replace(db, storage, Some(image)).await?;
    playlists::summary(db, user, id).await
}

pub async fn remove_playlist_cover(db: &PgPool, storage: &Storage, user: Uuid, id: Uuid) -> AppResult<()> {
    Target::Playlist { id, user }.replace(db, storage, None).await
}

#[cfg(all(test, feature = "integration-tests"))]
mod tests {
    use super::*;
    use crate::library::playlists::PlaylistRequest;
    use base64::Engine;

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn concurrent_playlist_covers_publish_one_complete_set_for_the_owner(db: PgPool) -> anyhow::Result<()> {
        let root = std::env::temp_dir().join(format!("caimack-playlist-art-{}", Uuid::now_v7()));
        let storage = Storage::open(&root)?;
        let owner = Uuid::now_v7();
        sqlx::query("INSERT INTO users (id,username,password_hash,created_at) VALUES ($1,'owner','unused',now())")
            .bind(owner)
            .execute(&db)
            .await?;
        let playlist =
            playlists::create(&db, owner, PlaylistRequest { name: "test".into(), description: None, is_public: true })
                .await?;
        let id = playlist.id;
        let image = || UploadedImage {
            bytes: base64::engine::general_purpose::STANDARD
                .decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC")
                .unwrap(),
            content_type: Some("image/png".into()),
            file_name: "cover.png".into(),
        };
        assert_eq!(set_playlist_cover(&db, &storage, Uuid::nil(), id, image()).await.unwrap_err().status(), 404);
        tokio::try_join!(
            set_playlist_cover(&db, &storage, owner, id, image()),
            set_playlist_cover(&db, &storage, owner, id, image())
        )?;
        let path = Target::Playlist { id, user: owner }.lock_path(&db).await?.unwrap();
        assert!(storage.existing(&path).await.is_some());
        assert_eq!(remove_playlist_cover(&db, &storage, Uuid::nil(), id).await.unwrap_err().status(), 404);
        for _ in 0..2 {
            remove_playlist_cover(&db, &storage, owner, id).await?;
        }
        assert_eq!(std::fs::read_dir(root.join(PLAYLIST_COVER_DIRECTORY))?.count(), 0);
        std::fs::remove_dir_all(root)?;
        Ok(())
    }
}
