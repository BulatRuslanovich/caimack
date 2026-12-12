// SPDX-License-Identifier: AGPL-3.0-only

use std::fs::File;
use std::io;
use std::time::{Duration, SystemTime};

use anyhow::Context;
use same_file::Handle;
use sqlx::{PgConnection, Postgres, Transaction};
use uuid::Uuid;

use super::Storage;

const OPEN_TIMEOUT: Duration = Duration::from_secs(5);

/// An open handle survives a rename, including reuse of the old path.
/// Length and modification time also catch in-place edits during processing.
#[derive(PartialEq, Eq)]
struct FileVersion {
    handle: Handle,
    size: u64,
    modified: SystemTime,
}

pub(crate) struct AudioSource {
    storage: Storage,
    version: Option<FileVersion>,
}

impl AudioSource {
    async fn version(storage: &Storage, relative: &str) -> anyhow::Result<Option<FileVersion>> {
        let path = storage.resolve(relative)?;
        let open = tokio::task::spawn_blocking(move || {
            match path.metadata() {
                Ok(metadata) if metadata.is_file() => {}
                Ok(_) => return Ok(None),
                Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(None),
                Err(err) => return Err(err.into()),
            }
            let file = File::open(path)?;
            let metadata = file.metadata()?;
            Ok(Some(FileVersion {
                handle: Handle::from_file(file)?,
                size: metadata.len(),
                modified: metadata.modified()?,
            }))
        });
        // A slow mount must not pin the database transaction indefinitely.
        // The blocking task owns only the path and can finish independently.
        tokio::time::timeout(OPEN_TIMEOUT, open).await.context("Timed out opening the track file")??
    }

    /// Consume the transaction so no caller can keep its row lock while reading.
    pub(crate) async fn open(
        storage: &Storage,
        relative: &str,
        reading: Transaction<'_, Postgres>,
    ) -> anyhow::Result<Self> {
        let version = Self::version(storage, relative).await?;
        reading.rollback().await?;
        Ok(Self { storage: storage.clone(), version })
    }

    pub(crate) fn reader(&self) -> anyhow::Result<Option<File>> {
        Ok(self.version.as_ref().map(|v| v.handle.as_file().try_clone()).transpose()?)
    }

    pub(crate) async fn matches(&self, relative: &str) -> anyhow::Result<bool> {
        Ok(self.version == Self::version(&self.storage, relative).await?)
    }

    /// Keep the short publication lock until the caller has installed the result.
    pub(crate) async fn lock_current(
        &self,
        db: &mut PgConnection,
        id: Uuid,
        content_hash: &str,
    ) -> anyhow::Result<bool> {
        let current: Option<String> =
            sqlx::query_scalar("SELECT file_path FROM readable_tracks WHERE id=$1 AND content_hash=$2 FOR SHARE")
                .bind(id)
                .bind(content_hash)
                .fetch_optional(db)
                .await?;
        match current {
            Some(path) => self.matches(&path).await,
            None => Ok(false),
        }
    }
}
