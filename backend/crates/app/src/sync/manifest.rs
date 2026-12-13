// SPDX-License-Identifier: AGPL-3.0-only

use std::io::{self, Write};

use futures_util::{Stream, TryStreamExt};
use serde::Serialize;
use tokio::fs::File;
use tokio::io::{AsyncSeekExt, AsyncWriteExt};
use tokio::sync::{Semaphore, SemaphorePermit};
use uuid::Uuid;

use crate::{AppError, AppResult};

// Snapshots and vectors share the same process budget. Never keep this permit
// (or a database connection) while the client is downloading a finished file.
static BUILD: Semaphore = Semaphore::const_new(1);
const MAX_BYTES: usize = 1024 * 1024 * 1024;
const BUFFER: usize = 64 * 1024;

pub struct Export {
    pub file: File,
    pub length: u64,
}

pub struct Manifest {
    file: File,
    buffer: Vec<u8>,
    written: usize,
    limit: usize,
    _permit: SemaphorePermit<'static>,
}

impl Manifest {
    pub(super) async fn start() -> AppResult<Self> {
        let permit = BUILD.acquire().await.map_err(AppError::internal)?;
        let file = tokio::task::spawn_blocking(tempfile::tempfile)
            .await
            .map_err(AppError::internal)?
            .map_err(AppError::internal)?;
        let mut buffer = Vec::with_capacity(BUFFER);
        buffer.extend_from_slice(br#"{"protocol":1"#);
        Ok(Self { file: File::from_std(file), buffer, written: 0, limit: MAX_BYTES, _permit: permit })
    }

    fn encode(&mut self, value: &impl Serialize) -> AppResult<()> {
        serde_json::to_writer(&mut *self, value).map_err(|error| {
            if error.io_error_kind() == Some(io::ErrorKind::FileTooLarge) {
                too_large()
            } else {
                AppError::internal(error)
            }
        })
    }

    fn key(&mut self, name: &str) -> AppResult<()> {
        self.buffer.push(b',');
        self.encode(&name)?;
        self.buffer.push(b':');
        Ok(())
    }

    pub async fn field(&mut self, name: &str, value: &impl Serialize) -> AppResult<()> {
        self.key(name)?;
        self.encode(value)?;
        self.flush_chunk(false).await
    }

    pub(super) async fn array<T: Serialize>(
        &mut self,
        name: &str,
        rows: impl Stream<Item = sqlx::Result<T>>,
    ) -> AppResult<()> {
        self.key(name)?;
        self.buffer.push(b'[');
        let mut first = true;
        tokio::pin!(rows);
        while let Some(row) = rows.try_next().await? {
            self.item(&mut first, &row).await?;
        }
        self.buffer.push(b']');
        Ok(())
    }

    pub(super) async fn object<K: Serialize, V: Serialize>(
        &mut self,
        name: &str,
        rows: impl Stream<Item = sqlx::Result<(K, V)>>,
    ) -> AppResult<()> {
        self.key(name)?;
        self.buffer.push(b'{');
        let mut first = true;
        tokio::pin!(rows);
        while let Some((key, value)) = rows.try_next().await? {
            self.entry(&mut first, &key, &value).await?;
        }
        self.buffer.push(b'}');
        Ok(())
    }

    fn separator(&mut self, first: &mut bool) {
        if !std::mem::take(first) {
            self.buffer.push(b',');
        }
    }

    async fn item(&mut self, first: &mut bool, value: &impl Serialize) -> AppResult<()> {
        self.separator(first);
        self.encode(value)?;
        self.flush_chunk(false).await
    }

    async fn entry(&mut self, first: &mut bool, key: &impl Serialize, value: &impl Serialize) -> AppResult<()> {
        self.separator(first);
        self.encode(key)?;
        self.buffer.push(b':');
        self.encode(value)?;
        self.flush_chunk(false).await
    }

    pub(super) async fn playlist_members(&mut self, db: &mut sqlx::PgConnection, user: Uuid) -> AppResult<()> {
        // Stream each section in playlist order so a single large playlist
        // does not need to be collected in memory. Older entries lack a date.
        for dates in [false, true] {
            let (field, open, close) =
                if dates { ("playlistTrackAddedAt", b'{', b'}') } else { ("playlistTracks", b'[', b']') };
            self.key(field)?;
            self.buffer.push(b'{');
            let mut current = None;
            let mut first = true;
            let mut rows = sqlx::query_as::<_, (Uuid, Uuid, Option<chrono::DateTime<chrono::Utc>>)>(
                "SELECT pt.playlist_id,pt.track_id,pt.added_at FROM playlist_tracks pt
                 JOIN playlists p ON p.id=pt.playlist_id WHERE (p.user_id=$1 OR p.is_public)
                 AND (NOT $2 OR pt.added_at IS NOT NULL) ORDER BY pt.playlist_id,pt.position,pt.id",
            )
            .bind(user)
            .bind(dates)
            .fetch(&mut *db);
            while let Some((playlist, track, added_at)) = rows.try_next().await? {
                if current != Some(playlist) {
                    if current.is_some() {
                        self.buffer.extend_from_slice(&[close, b',']);
                    }
                    self.encode(&playlist)?;
                    self.buffer.extend_from_slice(&[b':', open]);
                    current = Some(playlist);
                    first = true;
                }
                if dates {
                    self.entry(&mut first, &track, &added_at).await?;
                } else {
                    self.item(&mut first, &track).await?;
                }
            }
            if current.is_some() {
                self.buffer.push(close);
            }
            self.buffer.push(b'}');
        }
        Ok(())
    }

    async fn flush_chunk(&mut self, finish: bool) -> AppResult<()> {
        if self.written + self.buffer.len() > self.limit {
            return Err(too_large());
        }
        if finish || self.buffer.len() >= BUFFER {
            self.file.write_all(&self.buffer).await.map_err(AppError::internal)?;
            self.written += self.buffer.len();
            self.buffer.clear();
        }
        Ok(())
    }

    pub async fn finish(mut self) -> AppResult<Export> {
        self.buffer.push(b'}');
        self.flush_chunk(true).await?;
        self.file.flush().await.map_err(AppError::internal)?;
        self.file.rewind().await.map_err(AppError::internal)?;
        Ok(Export { file: self.file, length: self.written as u64 })
    }
}

// Stop even a single oversized value while it is being serialized.
impl Write for Manifest {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        if self.written + self.buffer.len() + bytes.len() > self.limit {
            return Err(io::ErrorKind::FileTooLarge.into());
        }
        self.buffer.extend_from_slice(bytes);
        Ok(bytes.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn too_large() -> AppError {
    AppError::payload_too_large("The offline export exceeds the server size limit.")
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[tokio::test]
    async fn oversized_export_releases_builder_and_next_export_is_complete() -> anyhow::Result<()> {
        let mut out = Manifest::start().await?;
        out.limit = BUFFER + 64;
        out.field("large", &"a".repeat(BUFFER)).await?;
        assert!(matches!(out.field("more", &"b".repeat(64)).await, Err(AppError::PayloadTooLarge(_))));
        drop(out);

        let mut next = Manifest::start().await?;
        next.array("empty", futures_util::stream::empty::<sqlx::Result<String>>()).await?;
        next.object("map", futures_util::stream::iter([Ok(("a\"b", "c\nd"))])).await?;
        let export = next.finish().await?;
        assert_eq!(export.length, export.file.metadata().await?.len());
        let doc: serde_json::Value = serde_json::from_reader(export.file.into_std().await)?;
        assert_eq!(doc, json!({"protocol":1,"empty":[],"map":{"a\"b":"c\nd"}}));
        Ok(())
    }
}
