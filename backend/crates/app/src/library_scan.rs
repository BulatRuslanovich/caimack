// SPDX-License-Identifier: AGPL-3.0-only

mod artwork;
#[cfg(all(test, feature = "integration-tests"))]
mod retry_tests;

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use chrono::{DateTime, Utc};
use media::formats;
use serde::Serialize;
use sqlx::{Acquire, PgPool};
use tokio::sync::Notify;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use crate::catalog::edit;
use crate::error::Message;
use crate::i18n::Lang;
use crate::storage::{self, LIBRARY_DIRECTORY, Storage, StoredFile};
use crate::upload::Uploads;
use crate::{AppError, json};

const STARTUP_DELAY: Duration = Duration::from_secs(15);
const MISSING_GRACE: chrono::Duration = chrono::Duration::days(30);
const RETRY_DELAY: chrono::Duration = chrono::Duration::minutes(5);
const MAX_PROBLEMS: usize = 50;
const OTHER_AUDIO: [&str; 12] = ["m4a", "aac", "ogg", "opus", "wav", "aif", "aiff", "ape", "wma", "wv", "alac", "dsf"];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Status {
    Linked = 1,
    Removed = 2,
    Skipped = 3,
    Failed = 4,
    // These states retain the original track ID. A cleared FK means the user removed it.
    Conflict = 5,
    RetryChange = 6,
}

impl Status {
    fn from_db(value: i16) -> Self {
        match value {
            1 => Self::Linked,
            2 => Self::Removed,
            3 => Self::Skipped,
            5 => Self::Conflict,
            6 => Self::RetryChange,
            _ => Self::Failed,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ScanProblemDto {
    pub path: String,
    pub reason: String,
}

#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ScanStatusDto {
    pub configured: bool,
    pub running: bool,
    #[serde(serialize_with = "json::optional_time")]
    pub started_at: Option<DateTime<Utc>>,
    #[serde(serialize_with = "json::optional_time")]
    pub finished_at: Option<DateTime<Utc>>,
    pub files: u64,
    pub checked: u64,
    pub added: u64,
    pub moved: u64,
    pub renamed: u64,
    pub exported: u64,
    pub updated: u64,
    pub skipped: u64,
    pub failed: u64,
    pub missing: u64,
    pub removed: u64,
    pub unsupported: u64,
    pub problems: Vec<ScanProblemDto>,
}

#[derive(Debug, Default)]
struct Progress {
    status: ScanStatusDto,
    problems: Vec<(String, Message)>,
}

#[derive(Debug, Clone)]
struct DiskFile {
    path: String,
    size: i64,
    modified: DateTime<Utc>,
}

impl DiskFile {
    async fn inspect<T: Send + 'static>(
        &self,
        path: PathBuf,
        read: impl FnOnce(&Path) -> crate::AppResult<T> + Send + 'static,
    ) -> Result<(String, T), Message> {
        let (expected_size, modified) = (self.size, self.modified.timestamp_micros());
        let result = tokio::task::spawn_blocking(move || -> crate::AppResult<_> {
            let (size, hash) = storage::hash_file(&path).map_err(AppError::internal)?;
            let data = read(&path)?;
            let meta = std::fs::metadata(&path).map_err(AppError::internal)?;
            let stamp = DateTime::<Utc>::from(meta.modified().map_err(AppError::internal)?);
            if size != expected_size || meta.len() != size as u64 || stamp.timestamp_micros() != modified {
                return Err(AppError::validation("The file changed while it was being read."));
            }
            Ok((hash, data))
        })
        .await
        .map_err(AppError::internal)
        .and_then(|result| result);
        result.map_err(|error| {
            tracing::warn!(file = %self.path, %error, "Cannot inspect library file");
            error.message().cloned().unwrap_or_else(|| message("The file could not be read."))
        })
    }
}

#[derive(Debug, Default)]
struct Walked {
    files: Vec<DiskFile>,
    unsupported: u64,
    unusable: Vec<String>,
    unreadable: HashSet<PathBuf>,
}

impl Walked {
    fn could_inspect(&self, path: &str) -> bool {
        Path::new(path).ancestors().all(|parent| !self.unreadable.contains(parent))
    }

    fn read_error(&mut self, root: &Path, path: &Path, error: impl std::fmt::Display) {
        tracing::warn!(path = %path.display(), %error, "Could not inspect a music folder entry");
        self.unreadable.insert(path.strip_prefix(root).unwrap_or(Path::new("")).to_owned());
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ScanTrigger {
    Automatic,
    Manual,
}

enum Action {
    Unchanged,
    Removed { content_hash: Option<String> },
    Changed { track: Uuid },
    Deferred,
    Added,
}

#[derive(Debug)]
struct Known {
    size: i64,
    modified: DateTime<Utc>,
    content_hash: Option<String>,
    track_id: Option<Uuid>,
    status: Status,
    missing_since: Option<DateTime<Utc>>,
    next_attempt_at: Option<DateTime<Utc>>,
    consistent: bool,
}

impl Known {
    fn action(&self, file: &DiskFile, trigger: ScanTrigger) -> Action {
        let same = self.size == file.size && self.modified == file.modified && self.missing_since.is_none();
        if self.status == Status::Removed {
            return if same { Action::Unchanged } else { Action::Removed { content_hash: self.content_hash.clone() } };
        }
        if same {
            if self.consistent && (self.status == Status::Linked || trigger == ScanTrigger::Automatic) {
                return Action::Unchanged;
            }
            if trigger == ScanTrigger::Automatic && self.next_attempt_at.is_some_and(|at| at > Utc::now()) {
                return Action::Deferred;
            }
        }
        match self.track_id {
            Some(track) => Action::Changed { track },
            None => Action::Added,
        }
    }
}

#[derive(Clone)]
pub struct LibraryScanner {
    db: PgPool,
    storage: Storage,
    uploads: Uploads,
    progress: Arc<Mutex<Progress>>,
    wake: Arc<Notify>,
    rename_files: bool,
    export_metadata: bool,
}

impl LibraryScanner {
    pub fn new(db: PgPool, storage: Storage, uploads: Uploads) -> Self {
        Self {
            db,
            storage,
            uploads,
            progress: Arc::default(),
            wake: Arc::new(Notify::new()),
            rename_files: false,
            export_metadata: false,
        }
    }

    pub fn with_file_renaming(mut self, enabled: bool) -> Self {
        self.rename_files = enabled;
        self
    }

    pub fn with_metadata_export(mut self, enabled: bool) -> Self {
        self.export_metadata = enabled;
        self
    }

    pub fn status(&self, lang: Lang) -> ScanStatusDto {
        let mut status = self
            .progress
            .lock()
            .map(|progress| {
                let mut status = progress.status.clone();
                status.problems = progress
                    .problems
                    .iter()
                    .map(|(path, reason)| ScanProblemDto { path: path.clone(), reason: reason.localized(lang) })
                    .collect();
                status
            })
            .unwrap_or_default();
        status.configured = self.storage.library_root().is_some();
        status
    }

    pub fn request(&self) {
        self.wake.notify_one();
    }

    pub fn spawn(self, interval: Option<Duration>, cancel: CancellationToken) -> tokio::task::JoinHandle<()> {
        tokio::spawn(async move {
            let mut next_scan = tokio::time::Instant::now() + STARTUP_DELAY;
            let mut first = true;
            loop {
                let trigger = tokio::select! {
                    () = cancel.cancelled() => return,
                    () = tokio::time::sleep(Duration::from_secs(30)), if (self.rename_files || self.export_metadata) && !first => {
                        self.maintain(&cancel).await;
                        continue;
                    }
                    () = self.wake.notified() => ScanTrigger::Manual,
                    () = tokio::time::sleep_until(next_scan), if first || interval.is_some() => ScanTrigger::Automatic,
                };
                first = false;
                next_scan = tokio::time::Instant::now() + interval.unwrap_or(STARTUP_DELAY);
                if let Some(root) = self.storage.library_root() {
                    self.scan(&root, &cancel, trigger).await;
                } else if self.rename_files || self.export_metadata {
                    self.maintain(&cancel).await;
                }
            }
        })
    }

    #[tracing::instrument(name = "library_scan", level = "error", skip_all, fields(scan_id = %Uuid::now_v7()))]
    async fn scan(&self, root: &Path, cancel: &CancellationToken, trigger: ScanTrigger) {
        self.update(|progress| {
            *progress = Progress::default();
            progress.status.running = true;
            progress.status.started_at = Some(Utc::now());
        });
        let started = std::time::Instant::now();
        tracing::info!(folder = %root.display(), "Music folder scan started");
        let result = self.run(root, cancel, trigger).await;
        if let Err(error) = &result {
            tracing::error!(error = %format!("{error:#}"), "Music folder scan failed");
            self.problem(String::new(), message("The music folder could not be scanned."));
        } else if self.rename_files || self.export_metadata {
            self.maintain(cancel).await;
        }
        let status = self.status(Lang::En);
        let outcome = if cancel.is_cancelled() {
            "cancelled"
        } else if result.is_err() {
            "failed"
        } else {
            "completed"
        };
        tracing::info!(
            outcome,
            elapsed_ms = started.elapsed().as_millis() as u64,
            files = status.files,
            checked = status.checked,
            added = status.added,
            moved = status.moved,
            updated = status.updated,
            renamed = status.renamed,
            exported = status.exported,
            skipped = status.skipped,
            failed = status.failed,
            missing = status.missing,
            removed = status.removed,
            unsupported = status.unsupported,
            "Music folder scan finished"
        );
        self.update(|progress| {
            progress.status.running = false;
            progress.status.finished_at = Some(Utc::now());
        });
    }

    async fn run(&self, root: &Path, cancel: &CancellationToken, trigger: ScanTrigger) -> anyhow::Result<()> {
        let Some(_lock) = crate::file_names::lock(&self.storage)? else {
            tracing::debug!("Music folder scan skipped: another process holds the library lock");
            return Ok(());
        };
        let exported = crate::metadata_export::recover(&self.db, &self.storage).await?;
        self.update(|p| p.status.exported += exported.exported);
        anyhow::ensure!(exported.problems.is_empty(), "Pending metadata exports must be recovered before scanning");
        let recovered = crate::file_names::recover(&self.db, &self.storage).await?;
        self.update(|p| p.status.renamed += recovered.renamed);
        anyhow::ensure!(recovered.problems.is_empty(), "Pending file renames must be recovered before scanning");
        sqlx::query!(
            "UPDATE library_files SET status = $1, next_attempt_at = NULL, problem = NULL
             WHERE status IN ($2, $3, $4) AND track_id IS NULL",
            Status::Removed as i16,
            Status::Linked as i16,
            Status::Conflict as i16,
            Status::RetryChange as i16
        )
        .execute(&self.db)
        .await?;

        let walk_root = root.to_path_buf();
        let walked = tokio::task::spawn_blocking(move || walk(&walk_root)).await?;
        self.update(|progress| {
            progress.status.files = walked.files.len() as u64;
            progress.status.unsupported = walked.unsupported;
        });
        for path in &walked.unusable {
            self.failed(path, message("The file name contains ':', which the player cannot serve."));
        }

        for path in &walked.unreadable {
            self.failed(&path.to_string_lossy(), message("The file could not be read."));
        }

        let mut known: HashMap<String, Known> = sqlx::query!(
            r#"SELECT f.path, f.size_bytes, f.modified_at, f.content_hash, f.track_id, f.status, f.missing_since,
                      f.next_attempt_at,
                      CASE WHEN f.status = $1 THEN
                               t.id IS NOT NULL AND t.id = f.track_id AND t.file_path = 'library/' || f.path
                               AND t.file_size = f.size_bytes AND f.problem IS NULL
                           WHEN f.status = $2 THEN
                               t.id IS NOT NULL AND t.file_path <> 'library/' || f.path
                           ELSE false END AS "consistent!"
               FROM library_files f LEFT JOIN tracks t ON t.content_hash = f.content_hash"#,
            Status::Linked as i16,
            Status::Skipped as i16
        )
        .fetch_all(&self.db)
        .await?
        .into_iter()
        .map(|row| {
            let known = Known {
                size: row.size_bytes,
                modified: row.modified_at,
                content_hash: row.content_hash,
                track_id: row.track_id,
                status: Status::from_db(row.status),
                missing_since: row.missing_since,
                next_attempt_at: row.next_attempt_at,
                consistent: row.consistent,
            };
            (row.path, known)
        })
        .collect();

        if walked.files.is_empty() && known.values().any(|row| row.track_id.is_some()) {
            tracing::warn!("The music folder is empty: assuming it is not mounted and keeping every track");
            self.problem(String::new(), message("The music folder is empty. Is the drive connected?"));
            return Ok(());
        }

        let on_disk: HashSet<&str> = walked.files.iter().map(|file| file.path.as_str()).collect();
        let missing = |path: &str| !on_disk.contains(path) && walked.could_inspect(path);
        let mut gone: HashMap<String, (String, Uuid)> = known
            .iter()
            .filter(|(path, row)| missing(path) && row.status == Status::Linked && row.consistent)
            .filter_map(|(path, row)| Some((row.content_hash.clone()?, (path.clone(), row.track_id?))))
            .collect();

        let mut reported = std::time::Instant::now();
        for file in &walked.files {
            if cancel.is_cancelled() {
                return Ok(());
            }
            self.update(|progress| progress.status.checked += 1);
            if reported.elapsed() >= Duration::from_secs(30) {
                let status = self.status(Lang::En);
                tracing::info!(
                    files = status.files,
                    checked = status.checked,
                    added = status.added,
                    updated = status.updated,
                    failed = status.failed,
                    "Music folder scan progress"
                );
                reported = std::time::Instant::now();
            }
            let action = known.get(&file.path).map_or(Action::Added, |row| row.action(file, trigger));
            match action {
                Action::Unchanged => {}
                Action::Deferred => self.failed(&file.path, message("The file is waiting for another scan.")),
                Action::Removed { content_hash } => {
                    Self::remember(&self.db, file, content_hash.as_deref(), None, Status::Removed, None).await?;
                }
                Action::Changed { track } => self.changed(root, file, track).await?,
                Action::Added => self.added(root, file, &mut gone, &mut known).await?,
            }
        }

        let now = Utc::now();
        for (path, row) in &known {
            if cancel.is_cancelled() {
                return Ok(());
            }
            if !missing(path) {
                continue;
            }
            let track = row.track_id;
            if track.is_none() && row.status != Status::Removed {
                sqlx::query!("DELETE FROM library_files WHERE path = $1", path).execute(&self.db).await?;
                continue;
            }
            match row.missing_since {
                None => {
                    sqlx::query!("UPDATE library_files SET missing_since = $2 WHERE path = $1", path, now)
                        .execute(&self.db)
                        .await?;
                    if track.is_some() {
                        self.update(|progress| progress.status.missing += 1);
                    }
                }
                Some(since) if now - since >= MISSING_GRACE => {
                    if let Some(track) = track {
                        let still_here = sqlx::query_scalar!(
                            r#"SELECT EXISTS (SELECT 1 FROM tracks WHERE id = $1 AND file_path = $2) AS "exists!""#,
                            track,
                            library_path(path)
                        )
                        .fetch_one(&self.db)
                        .await?;
                        if still_here {
                            edit::delete_tracks(&self.db, &self.storage, &[track]).await?;
                        }
                        self.update(|progress| progress.status.removed += 1);
                    }
                    sqlx::query!("DELETE FROM library_files WHERE path = $1", path).execute(&self.db).await?;
                }
                Some(_) if track.is_some() => self.update(|progress| progress.status.missing += 1),
                Some(_) => {}
            }
        }
        artwork::fill_missing(&self.db, &self.storage, root, cancel).await
    }

    async fn maintain(&self, cancel: &CancellationToken) {
        if self.rename_files {
            self.rename(cancel).await;
        }
        if self.export_metadata {
            match crate::metadata_export::run(&self.db, &self.storage, cancel).await {
                Ok(report) => {
                    if report.exported > 0 {
                        tracing::info!(
                            exported = report.exported,
                            failed = report.problems.len(),
                            "Artwork and lyrics export finished"
                        );
                    }
                    self.update(|p| p.status.exported += report.exported);
                    for path in report.problems {
                        self.failed(
                            &path,
                            message(
                                "Artwork and lyrics could not be exported. Check write permissions and the server log.",
                            ),
                        );
                    }
                }
                Err(error) => {
                    tracing::error!(error = %format!("{error:#}"), "Artwork and lyrics export failed");
                    self.problem(
                        String::new(),
                        message(
                            "Artwork and lyrics could not be exported. Check write permissions and the server log.",
                        ),
                    );
                }
            }
        }
    }

    async fn rename(&self, cancel: &CancellationToken) {
        match crate::file_names::run(&self.db, &self.storage, cancel).await {
            Ok(report) => {
                if report.renamed > 0 {
                    tracing::info!(
                        renamed = report.renamed,
                        failed = report.problems.len(),
                        "Music file renaming finished"
                    );
                }
                self.update(|p| p.status.renamed += report.renamed);
                for path in report.problems {
                    self.failed(
                        &path,
                        message("The file could not be renamed. Check folder write permissions and the server log."),
                    );
                }
            }
            Err(error) => {
                tracing::error!(error = %format!("{error:#}"), "Music file renaming failed");
                self.problem(
                    String::new(),
                    message("The file could not be renamed. Check folder write permissions and the server log."),
                );
            }
        }
    }

    async fn changed(&self, root: &Path, file: &DiskFile, track: Uuid) -> anyhow::Result<()> {
        let Some(format) = formats::for_file_name(&file.path) else { return Ok(()) };
        let path = root.join(&file.path);
        let inspected = file.inspect(path, move |path| crate::upload::read_metadata(path, format)).await;

        // Lock only after reading the file. A concurrent delete or replacement wins.
        let mut tx = self.db.begin().await?;
        let current: Option<(String, String)> = sqlx::query_as(
            "SELECT content_hash, COALESCE(media_cache_hash, content_hash)
             FROM tracks WHERE id=$1 AND file_path=$2 FOR UPDATE",
        )
        .bind(track)
        .bind(library_path(&file.path))
        .fetch_optional(&mut *tx)
        .await?;
        let Some((previous, cache)) = current else { return Ok(()) };
        let (hash, metadata) = match inspected {
            Ok(result) => result,
            Err(reason) => {
                Self::remember(&mut *tx, file, Some(&previous), Some(track), Status::RetryChange, Some(&reason))
                    .await?;
                tx.commit().await?;
                self.uploads.hashes.forget(track);
                self.failed(&file.path, reason);
                return Ok(());
            }
        };

        // Roll back a rejected hash to a savepoint without releasing the lock on the original.
        let mut update = tx.begin().await?;
        let result = sqlx::query(
            "UPDATE tracks SET content_hash=$2, file_size=$3, duration_seconds=$4, codec=$5,
                    bitrate_kbps=$6, sample_rate_hz=$7, bits_per_sample=$8, mime_type=$9,
                    media_cache_hash=CASE WHEN content_hash=$2 THEN media_cache_hash END
             WHERE id=$1 AND file_path=$10",
        )
        .bind(track)
        .bind(&hash)
        .bind(file.size)
        .bind(metadata.duration_seconds)
        .bind(metadata.codec.unwrap_or_else(|| format.codec()))
        .bind(metadata.bitrate_kbps)
        .bind(metadata.sample_rate_hz)
        .bind(metadata.bits_per_sample)
        .bind(format.mime_type)
        .bind(library_path(&file.path))
        .execute(&mut *update)
        .await;
        match result {
            Ok(updated) => {
                anyhow::ensure!(updated.rows_affected() == 1, "Library track changed during scan");
                update.commit().await?;
                Self::remember(&mut *tx, file, Some(&hash), Some(track), Status::Linked, None).await?;
                tx.commit().await?;
                if previous != hash {
                    self.storage.delete_transcodes(&cache);
                    self.uploads.hashes.forget(track);
                    self.update(|progress| progress.status.updated += 1);
                }
            }
            Err(error) => {
                update.rollback().await?;
                let (status, reason) = if error.as_database_error().is_some_and(|e| e.is_unique_violation()) {
                    (Status::Conflict, message("The file now has the same content as another track."))
                } else {
                    tracing::error!(file = %file.path, %error, "Updating library track failed");
                    (Status::RetryChange, message("The file could not be processed."))
                };
                Self::remember(&mut *tx, file, Some(&previous), Some(track), status, Some(&reason)).await?;
                tx.commit().await?;
                self.uploads.hashes.forget(track);
                self.failed(&file.path, reason);
            }
        }
        Ok(())
    }

    async fn added(
        &self,
        root: &Path,
        file: &DiskFile,
        gone: &mut HashMap<String, (String, Uuid)>,
        known: &mut HashMap<String, Known>,
    ) -> anyhow::Result<()> {
        let Some(format) = formats::for_file_name(&file.path) else { return Ok(()) };
        let hash = match file.inspect(root.join(&file.path), |_| Ok(())).await {
            Ok((hash, ())) => hash,
            Err(reason) => {
                self.failed(&file.path, reason.clone());
                return Self::remember(&self.db, file, None, None, Status::Failed, Some(&reason)).await;
            }
        };

        if let Some((old_path, track)) = gone.remove(&hash) {
            let mut tx = self.db.begin().await?;
            let moved = sqlx::query!(
                "UPDATE tracks SET file_path = $2, original_file_name = $3 WHERE id = $1 AND file_path = $4",
                track,
                library_path(&file.path),
                file_name(&file.path),
                library_path(&old_path)
            )
            .execute(&mut *tx)
            .await?;
            if moved.rows_affected() == 1 {
                sqlx::query!("DELETE FROM library_files WHERE path = $1", old_path).execute(&mut *tx).await?;
                Self::remember(&mut *tx, file, Some(&hash), Some(track), Status::Linked, None).await?;
                tx.commit().await?;
                known.remove(&old_path);
                self.update(|progress| progress.status.moved += 1);
                return Ok(());
            }
        }

        let stored =
            StoredFile { relative_path: library_path(&file.path), size_bytes: file.size, content_hash: hash.clone() };
        let directory = root.join(&file.path).parent().map(Path::to_path_buf);
        let cover = match directory {
            Some(directory) => {
                tokio::task::spawn_blocking(move || artwork::folder_cover(&directory)).await.unwrap_or(None)
            }
            None => None,
        };
        match self.uploads.import(file_name(&file.path), &stored, format, cover).await {
            Ok(imported) => {
                self.update(|progress| progress.status.added += 1);
                Self::remember(&self.db, file, Some(&hash), Some(imported.id), Status::Linked, None).await
            }
            Err(AppError::Conflict(reason)) => {
                // A previous scan may have committed the import and stopped before linking the file.
                let imported: Option<Uuid> =
                    sqlx::query_scalar("SELECT id FROM tracks WHERE file_path=$1 AND content_hash=$2")
                        .bind(&stored.relative_path)
                        .bind(&hash)
                        .fetch_optional(&self.db)
                        .await?;
                if let Some(track) = imported {
                    return Self::remember(&self.db, file, Some(&hash), Some(track), Status::Linked, None).await;
                }
                self.update(|progress| progress.status.skipped += 1);
                Self::remember(&self.db, file, Some(&hash), None, Status::Skipped, Some(&reason)).await
            }
            Err(error) => {
                let reason = match error.message() {
                    Some(reason) => reason.clone(),
                    None => {
                        tracing::error!(file = %file.path, error = %format!("{error:#}"), "Importing library file failed");
                        message("The file could not be processed.")
                    }
                };
                self.failed(&file.path, reason.clone());
                Self::remember(&self.db, file, Some(&hash), None, Status::Failed, Some(&reason)).await
            }
        }
    }

    async fn remember<'e>(
        db: impl sqlx::PgExecutor<'e>,
        file: &DiskFile,
        content_hash: Option<&str>,
        track: Option<Uuid>,
        status: Status,
        problem: Option<&Message>,
    ) -> anyhow::Result<()> {
        sqlx::query!(
            "INSERT INTO library_files (path, size_bytes, modified_at, content_hash, track_id, status, problem,
                                        missing_since, scanned_at, next_attempt_at)
             VALUES ($1, $2, $3, $4, $5, $6, $7, NULL, $8, $9)
             ON CONFLICT (path) DO UPDATE SET
                 size_bytes = EXCLUDED.size_bytes, modified_at = EXCLUDED.modified_at,
                 content_hash = EXCLUDED.content_hash, track_id = EXCLUDED.track_id, status = EXCLUDED.status,
                 problem = EXCLUDED.problem, missing_since = NULL, scanned_at = EXCLUDED.scanned_at,
                 next_attempt_at = EXCLUDED.next_attempt_at",
            file.path,
            file.size,
            file.modified,
            content_hash,
            track,
            status as i16,
            problem.map(|reason| reason.to_string().chars().take(300).collect::<String>()),
            Utc::now(),
            matches!(status, Status::Failed | Status::RetryChange).then(|| Utc::now() + RETRY_DELAY)
        )
        .execute(db)
        .await?;
        Ok(())
    }

    fn failed(&self, path: &str, reason: Message) {
        self.update(|progress| progress.status.failed += 1);
        self.problem(path.to_owned(), reason);
    }

    fn problem(&self, path: String, reason: Message) {
        self.update(|progress| {
            if progress.problems.len() < MAX_PROBLEMS {
                progress.problems.push((path, reason));
            }
        });
    }

    fn update(&self, change: impl FnOnce(&mut Progress)) {
        if let Ok(mut progress) = self.progress.lock() {
            change(&mut progress);
        }
    }
}

pub async fn release(db: &PgPool, relative: &str) -> sqlx::Result<()> {
    let Some(path) = relative.strip_prefix(LIBRARY_DIRECTORY).and_then(|rest| rest.strip_prefix('/')) else {
        return Ok(());
    };
    sqlx::query!(
        "UPDATE library_files SET status = $2, track_id = NULL, next_attempt_at = NULL, problem = NULL WHERE path = $1",
        path,
        Status::Removed as i16
    )
    .execute(db)
    .await?;
    Ok(())
}

fn message(template: &'static str) -> Message {
    Message { template, args: Vec::new() }
}

fn library_path(path: &str) -> String {
    format!("{LIBRARY_DIRECTORY}/{path}")
}

fn file_name(path: &str) -> &str {
    path.rsplit('/').next().unwrap_or(path)
}

fn walk(root: &Path) -> Walked {
    let mut walked = Walked::default();
    let entries = walkdir::WalkDir::new(root)
        .follow_links(true)
        .into_iter()
        .filter_entry(|entry| entry.depth() == 0 || !entry.file_name().to_string_lossy().starts_with('.'));
    for entry in entries {
        let entry = match entry {
            Ok(entry) => entry,
            Err(error) => {
                walked.read_error(root, error.path().unwrap_or(root), &error);
                continue;
            }
        };
        if !entry.file_type().is_file() {
            continue;
        }
        let Ok(relative) = entry.path().strip_prefix(root) else { continue };
        let Some(path) = relative.to_str().map(|path| path.replace('\\', "/")) else { continue };
        if formats::for_file_name(&path).is_none() {
            let extension = Path::new(&path).extension().and_then(|e| e.to_str()).map(str::to_ascii_lowercase);
            if extension.is_some_and(|extension| OTHER_AUDIO.contains(&extension.as_str())) {
                walked.unsupported += 1;
            }
            continue;
        }
        if path.contains(':') {
            walked.unusable.push(path);
            continue;
        }
        let modified_and_size = || -> anyhow::Result<_> {
            let metadata = entry.metadata()?;
            Ok((DateTime::<Utc>::from(metadata.modified()?), metadata.len()))
        };
        let (modified, size) = match modified_and_size() {
            Ok(result) => result,
            Err(error) => {
                walked.read_error(root, entry.path(), error);
                continue;
            }
        };
        let Some(modified) = DateTime::from_timestamp_micros(modified.timestamp_micros()) else {
            walked.read_error(root, entry.path(), "Invalid modification time");
            continue;
        };
        walked.files.push(DiskFile { path, size: i64::try_from(size).unwrap_or(i64::MAX), modified });
    }
    walked.files.sort_by(|a, b| a.path.cmp(&b.path));
    walked
}

#[cfg(test)]
mod tests {
    use super::*;

    pub(super) fn folder() -> PathBuf {
        let dir = std::env::temp_dir().join(format!("caimack-library-{}", Uuid::now_v7().simple()));
        std::fs::create_dir_all(&dir).unwrap_or_default();
        dir
    }

    fn touch(dir: &Path, relative: &str, bytes: &[u8]) {
        let path = dir.join(relative);
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent).unwrap_or_default();
        }
        std::fs::write(path, bytes).unwrap_or_default();
    }

    #[test]
    fn walking_keeps_supported_audio_and_counts_the_rest() {
        let dir = folder();
        touch(&dir, "Artist/Album/01 Song.mp3", b"a");
        touch(&dir, "Artist/Album/02 Song.FLAC", b"bb");
        touch(&dir, "Artist/Album/03 Song.m4a", b"c");
        touch(&dir, "Artist/Album/cover.jpg", b"img");
        touch(&dir, "Artist/Album/._01 Song.mp3", b"junk");
        touch(&dir, ".hidden/secret.mp3", b"x");

        let walked = walk(&dir);
        let paths: Vec<&str> = walked.files.iter().map(|file| file.path.as_str()).collect();

        assert_eq!(paths, ["Artist/Album/01 Song.mp3", "Artist/Album/02 Song.FLAC"]);
        assert_eq!(walked.files[1].size, 2);
        assert_eq!(walked.unsupported, 1);
        std::fs::remove_dir_all(dir).unwrap_or_default();
    }

    #[cfg(feature = "integration-tests")]
    pub(super) fn uploads(db: &PgPool, storage: &Storage) -> Uploads {
        Uploads {
            db: db.clone(),
            storage: storage.clone(),
            hashes: Default::default(),
            transcodes: crate::transcode::TranscodeQueue::new().0,
            enrichment: crate::integrations::enrichment::EnrichmentQueue::new().0,
        }
    }

    #[cfg(feature = "integration-tests")]
    pub(super) fn tone(path: &Path, frequency: u32, album: &str) -> anyhow::Result<Vec<u8>> {
        let status = std::process::Command::new("ffmpeg")
            .args(["-nostdin", "-loglevel", "error", "-f", "lavfi", "-i"])
            .arg(format!("sine=frequency={frequency}:duration=8"))
            .args(["-metadata", "artist=Band", "-metadata", "title=Song", "-metadata"])
            .arg(format!("album={album}"))
            .arg(path)
            .status()?;
        anyhow::ensure!(status.success());
        Ok(std::fs::read(path)?)
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn matching_tags_preserve_both_recordings_across_scans_and_uploads(db: PgPool) -> anyhow::Result<()> {
        let root = folder();
        let storage = Storage::open(&root)?;
        let library = root.join("library");
        std::fs::create_dir(&library)?;
        let mp3 = tone(&root.join("one.mp3"), 440, "One")?;
        let flac = tone(&library.join("two.flac"), 880, "Two")?;
        let client = uploads(&db, &storage);
        let result = client.upload(Uuid::nil(), "one.mp3", None, &mp3[..], Lang::En).await;
        let original = result.uploaded[0].id;
        let original_path: String =
            sqlx::query_scalar("SELECT file_path FROM tracks WHERE id=$1").bind(original).fetch_one(&db).await?;

        let cancel = CancellationToken::new();
        let scanner = LibraryScanner::new(db.clone(), storage.clone(), client.clone());
        let other = tone(&root.join("other.flac"), 660, "One")?;
        let (scan, upload) = tokio::join!(
            scanner.run(&library, &cancel, ScanTrigger::Automatic),
            client.upload(Uuid::nil(), "other.flac", None, &other[..], Lang::En)
        );
        scan?;
        let uploaded = upload.uploaded[0].id;
        let scanned: Uuid =
            sqlx::query_scalar("SELECT track_id FROM library_files WHERE path='two.flac'").fetch_one(&db).await?;
        assert_ne!(original, scanned);
        assert_ne!(original, uploaded);

        scanner.run(&library, &cancel, ScanTrigger::Automatic).await?;
        let reopened = Storage::open(&root)?;
        LibraryScanner::new(db.clone(), reopened.clone(), uploads(&db, &reopened))
            .run(&library, &cancel, ScanTrigger::Automatic)
            .await?;
        assert_eq!(sqlx::query_scalar::<_, i64>("SELECT count(*) FROM tracks").fetch_one(&db).await?, 3);
        for (id, expected, album) in [(original, mp3, "One"), (scanned, flac, "Two"), (uploaded, other, "One")] {
            let (path, hash, title): (String, String, String) = sqlx::query_as(
                "SELECT t.file_path,t.content_hash,a.title FROM tracks t JOIN albums a ON a.id=t.album_id WHERE t.id=$1",
            )
            .bind(id)
            .fetch_one(&db)
            .await?;
            if id == original {
                assert_eq!(path, original_path);
            } else if id == scanned {
                assert_eq!(path, "library/two.flac");
            }
            let file = storage.resolve(&path)?;
            assert_eq!(title, album);
            assert_eq!(storage::hash_file(&file)?.1, hash);
            assert!(std::fs::read(file)? == expected);
        }
        std::fs::remove_dir_all(root)?;
        Ok(())
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn only_a_confirmed_replacement_archives_the_original(db: PgPool) -> anyhow::Result<()> {
        use crate::upload::UploadMode;

        let root = folder();
        let storage = Storage::open(&root)?;
        let client = uploads(&db, &storage);
        let mp3 = tone(&root.join("song.mp3"), 440, "One")?;
        let flac = tone(&root.join("song.flac"), 440, "One")?;
        let id = client.upload(Uuid::nil(), "song.mp3", None, &mp3[..], Lang::En).await.uploaded[0].id;
        let (path, hash): (String, String) =
            sqlx::query_as("SELECT file_path,content_hash FROM tracks WHERE id=$1").bind(id).fetch_one(&db).await?;
        let original = storage.resolve(&path)?;
        let replace = |mode| client.upload_single(Uuid::nil(), "song.flac", None, &flac[..], mode);
        for mode in [
            UploadMode::KeepExisting,
            UploadMode::Replace { id, hash: "stale".into() },
            UploadMode::Replace { id: Uuid::now_v7(), hash: hash.clone() },
        ] {
            assert!(matches!(replace(mode).await, Err(AppError::Conflict(_))));
            assert!(std::fs::read(&original)? == mp3);
        }

        let upgraded = replace(UploadMode::Replace { id, hash }).await?;
        assert_eq!(upgraded.id, id);
        assert_eq!(upgraded.codec.as_deref(), Some("flac"));
        assert!(!original.exists());
        let backups = root.join(".track-backups").join(id.to_string());
        let backup = std::fs::read_dir(backups)?.next().ok_or_else(|| anyhow::anyhow!("missing backup"))??;
        assert!(std::fs::read(backup.path().join(original.file_name().unwrap()))? == mp3);
        std::fs::remove_dir_all(root)?;
        Ok(())
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn a_scan_recovers_an_import_without_a_file_record_and_tracks_its_move(db: PgPool) -> anyhow::Result<()> {
        let root = folder();
        let storage = Storage::open(&root)?;
        let library = root.join("library");
        std::fs::create_dir(&library)?;
        let original = library.join("song.flac");
        assert!(
            std::process::Command::new("ffmpeg")
                .args(["-nostdin", "-loglevel", "error", "-f", "lavfi", "-i", "anullsrc", "-t", "1"])
                .arg(&original)
                .status()?
                .success()
        );
        let uploads = uploads(&db, &storage);
        let scanner = LibraryScanner::new(db.clone(), storage, uploads);
        let cancel = CancellationToken::new();
        scanner.run(&library, &cancel, ScanTrigger::Automatic).await?;
        let track: Uuid = sqlx::query_scalar("SELECT id FROM tracks").fetch_one(&db).await?;
        sqlx::query("DELETE FROM library_files").execute(&db).await?;
        scanner.run(&library, &cancel, ScanTrigger::Automatic).await?;
        std::fs::rename(original, library.join("renamed.flac"))?;
        for _ in 0..2 {
            scanner.run(&library, &cancel, ScanTrigger::Automatic).await?;
            let files: Vec<(Uuid, String, String)> =
                sqlx::query_as("SELECT t.id,t.file_path,f.path FROM tracks t JOIN library_files f ON f.track_id=t.id")
                    .fetch_all(&db)
                    .await?;
            assert_eq!(files, [(track, "library/renamed.flac".into(), "renamed.flac".into())]);
        }
        std::fs::remove_dir_all(root)?;
        Ok(())
    }

    #[test]
    fn unreadable_subtrees_cannot_be_treated_as_missing() {
        let root = folder();
        let mut walked = walk(&root.join("disconnected"));
        assert!(!walked.could_inspect("Album/song.mp3"));
        walked = walk(&root);
        walked.read_error(&root, &root.join("Album"), "unreadable directory");
        assert!(!walked.could_inspect("Album/disc/song.mp3"));
        assert!(walked.could_inspect("Album Two/song.mp3"));
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn folder_art_prefers_cover_then_folder_then_front() {
        let dir = folder();
        touch(&dir, "front.png", b"front");
        touch(&dir, "Folder.JPG", b"folder");
        touch(&dir, "Band.jpg", b"band");
        assert_eq!(artwork::folder_cover(&dir).as_deref(), Some(&b"folder"[..]));

        touch(&dir, "cover.jpeg", b"cover");
        assert_eq!(artwork::folder_cover(&dir).as_deref(), Some(&b"cover"[..]));
        std::fs::remove_dir_all(dir).unwrap_or_default();
    }

    #[test]
    fn library_paths_live_under_the_music_folder() {
        assert_eq!(library_path("A/B/c.mp3"), "library/A/B/c.mp3");
        assert_eq!(file_name("A/B/c.mp3"), "c.mp3");
    }
}
