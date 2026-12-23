// SPDX-License-Identifier: AGPL-3.0-only

use media::images::Rendition;
use uuid::Uuid;

use crate::AppResult;
use crate::covers;
use crate::storage::{COVER_DIRECTORY, Storage};

pub(crate) struct PreparedCover {
    storage: Storage,
    path: String,
    fingerprint: String,
    persisted: bool,
}

impl PreparedCover {
    pub async fn prepare(storage: &Storage, bytes: Option<Vec<u8>>) -> AppResult<Option<Self>> {
        let Some(bytes) = bytes else { return Ok(None) };
        let set = match covers::renditions(bytes).await {
            Ok(set) => set,
            Err(error) => {
                tracing::warn!("Album stays coverless: the embedded art could not be processed ({error})");
                return Ok(None);
            }
        };
        Self::save(storage, COVER_DIRECTORY, &set).await.map(Some)
    }

    pub(crate) async fn save(storage: &Storage, directory: &str, set: &[Rendition]) -> AppResult<Self> {
        let owner = Uuid::now_v7();
        // A unique path keeps rollback cleanup from touching another upload's cover.
        let cover = Self {
            storage: storage.clone(),
            path: format!("{directory}/{}.webp", owner.simple()),
            fingerprint: crate::sync::hash(&crate::storage::base_rendition(set)?.webp),
            persisted: false,
        };
        storage.save_renditions(directory, owner, set).await?;
        Ok(cover)
    }

    pub fn path(&self) -> &str {
        &self.path
    }

    // The parent row and its sync fingerprint must become visible together.
    // Once COMMIT is sent the client can no longer infer rollback from a lost reply.
    pub async fn publish(&mut self, db: &mut sqlx::PgConnection) -> AppResult<()> {
        sqlx::query("INSERT INTO sync_image_index(path, fingerprint) VALUES ($1, $2)")
            .bind(self.path())
            .bind(&self.fingerprint)
            .execute(db)
            .await?;
        self.persist();
        Ok(())
    }

    fn persist(&mut self) {
        self.persisted = true;
    }
}

impl Drop for PreparedCover {
    fn drop(&mut self) {
        if !self.persisted {
            let storage = self.storage.clone();
            let path = std::mem::take(&mut self.path);
            media::cleanup::defer(move || storage.delete_cover_blocking(&path));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn publishing_artwork_indexes_the_original_in_the_same_transaction(db: sqlx::PgPool) -> anyhow::Result<()> {
        let temp = tempfile::tempdir()?;
        let storage = Storage::open(temp.path())?;
        let images = [
            Rendition { edge: media::images::THUMB_EDGE, webp: b"thumb".to_vec() },
            Rendition { edge: media::images::FULL_EDGE, webp: b"original".to_vec() },
        ];
        let mut cover = PreparedCover::save(&storage, COVER_DIRECTORY, &images).await?;
        let mut tx = db.begin().await?;
        cover.publish(&mut tx).await?;
        let lookup = || {
            sqlx::query_scalar::<_, String>("SELECT fingerprint FROM sync_image_index WHERE path=$1").bind(cover.path())
        };
        assert_eq!(lookup().fetch_optional(&db).await?, None);
        let fingerprint = lookup().fetch_one(&mut *tx).await?;
        assert_eq!(fingerprint, crate::sync::hash(b"original"));
        tx.commit().await?;
        assert_eq!(lookup().fetch_one(&db).await?, fingerprint);
        Ok(())
    }

    #[tokio::test]
    async fn unused_renditions_are_removed_without_touching_another_upload() -> anyhow::Result<()> {
        let root = std::env::temp_dir().join(format!("caimack-prepared-cover-{}", Uuid::now_v7()));
        let storage = Storage::open(&root)?;
        let set = [Rendition { edge: media::images::FULL_EDGE, webp: b"cover".to_vec() }];
        let discarded = PreparedCover::save(&storage, COVER_DIRECTORY, &set).await?;
        let mut kept = PreparedCover::save(&storage, COVER_DIRECTORY, &set).await?;
        let discarded_path = discarded.path().to_owned();
        let kept_path = kept.path().to_owned();
        kept.persist();
        drop(discarded);
        drop(kept);
        tokio::time::timeout(std::time::Duration::from_secs(3), async {
            while storage.existing(&discarded_path).await.is_some() {
                tokio::time::sleep(std::time::Duration::from_millis(10)).await;
            }
        })
        .await?;
        assert!(storage.existing(&kept_path).await.is_some());
        std::fs::remove_dir_all(root)?;
        Ok(())
    }
}
