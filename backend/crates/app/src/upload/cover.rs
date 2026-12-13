// SPDX-License-Identifier: AGPL-3.0-only

use media::images::Rendition;
use uuid::Uuid;

use crate::AppResult;
use crate::covers;
use crate::storage::{COVER_DIRECTORY, Storage};

pub(crate) struct PreparedCover {
    storage: Storage,
    path: String,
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
        let cover =
            Self { storage: storage.clone(), path: format!("{directory}/{}.webp", owner.simple()), persisted: false };
        storage.save_renditions(directory, owner, set).await?;
        Ok(cover)
    }

    pub fn path(&self) -> &str {
        &self.path
    }

    pub fn persist(&mut self) {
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
