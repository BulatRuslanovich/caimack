// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::HashMap;
use std::sync::{Arc, Mutex, MutexGuard};

use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use serde_with::skip_serializing_none;
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use crate::i18n::Lang;
use crate::{AppError, AppResult, json};

const KEPT_JOBS: usize = 20;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ImportKind {
    Likes,
    Album,
    Track,
    Playlist,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
pub enum ImportStatus {
    Queued,
    Running,
    Finished,
    Failed,
    Cancelled,
}

#[derive(Debug, Clone, Serialize)]
pub struct ImportFailure {
    pub title: String,
    pub reason: String,
}

#[skip_serializing_none]
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportDto {
    pub id: Uuid,
    pub kind: ImportKind,
    pub title: Option<String>,
    pub status: ImportStatus,
    pub error: Option<String>,
    pub total: usize,
    pub done: usize,
    pub added: usize,
    pub skipped: usize,
    pub playlist_id: Option<Uuid>,
    pub current: Option<String>,
    pub failures: Vec<ImportFailure>,
    #[serde(serialize_with = "json::time")]
    pub created_at: DateTime<Utc>,
}

pub struct ImportJob {
    pub id: Uuid,
    pub user_id: Uuid,
    pub kind: ImportKind,
    pub source_id: Option<String>,
    pub token: String,

    pub lang: Lang,
    pub created_at: DateTime<Utc>,
    pub cancelled: CancellationToken,
    progress: Mutex<Progress>,
}

struct Progress {
    status: ImportStatus,
    title: Option<String>,
    error: Option<String>,
    current: Option<String>,
    total: usize,
    done: usize,
    added: usize,
    skipped: usize,
    playlist_id: Option<Uuid>,
    failures: Vec<ImportFailure>,
}

impl ImportJob {
    fn progress(&self) -> MutexGuard<'_, Progress> {
        self.progress.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    pub fn is_active(&self) -> bool {
        matches!(self.progress().status, ImportStatus::Queued | ImportStatus::Running)
    }

    pub fn start(&self, title: Option<String>, total: usize) {
        let mut progress = self.progress();
        progress.status = ImportStatus::Running;
        progress.title = title;
        progress.total = total;
    }

    pub fn importing(&self, track: &str) {
        self.progress().current = Some(track.to_owned());
    }

    pub fn added(&self) {
        let mut progress = self.progress();
        progress.added += 1;
        progress.step();
    }

    pub fn skipped(&self) {
        let mut progress = self.progress();
        progress.skipped += 1;
        progress.step();
    }

    pub fn track_failed(&self, track: &str, reason: String) {
        let mut progress = self.progress();
        progress.failures.push(ImportFailure { title: track.to_owned(), reason });
        progress.step();
    }

    pub fn record_playlist(&self, id: Uuid) {
        self.progress().playlist_id = Some(id);
    }

    pub fn finish(&self) {
        let mut progress = self.progress();
        progress.status = if progress.playlist_id.is_none() && self.cancelled.is_cancelled() {
            ImportStatus::Cancelled
        } else {
            ImportStatus::Finished
        };
        progress.current = None;
    }

    pub fn fail(&self, error: String) {
        let mut progress = self.progress();
        progress.status = ImportStatus::Failed;
        progress.error = Some(error);
        progress.current = None;
    }

    pub fn dto(&self) -> ImportDto {
        let progress = self.progress();
        ImportDto {
            id: self.id,
            kind: self.kind,
            title: progress.title.clone(),
            status: progress.status,
            error: progress.error.clone(),
            total: progress.total,
            done: progress.done,
            added: progress.added,
            skipped: progress.skipped,
            playlist_id: progress.playlist_id,
            current: progress.current.clone(),
            failures: progress.failures.clone(),
            created_at: self.created_at,
        }
    }
}

impl Progress {
    fn step(&mut self) {
        self.done += 1;
        self.current = None;
    }
}

#[derive(Clone)]
pub struct ImportQueue {
    sender: mpsc::UnboundedSender<Arc<ImportJob>>,
    jobs: Arc<Mutex<HashMap<Uuid, Arc<ImportJob>>>>,
}

impl ImportQueue {
    pub fn new() -> (Self, mpsc::UnboundedReceiver<Arc<ImportJob>>) {
        let (sender, receiver) = mpsc::unbounded_channel();
        (Self { sender, jobs: Arc::default() }, receiver)
    }

    fn jobs(&self) -> MutexGuard<'_, HashMap<Uuid, Arc<ImportJob>>> {
        self.jobs.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    pub fn enqueue(
        &self,
        user_id: Uuid,
        kind: ImportKind,
        source_id: Option<String>,
        token: String,
        lang: Lang,
    ) -> AppResult<ImportDto> {
        let mut jobs = self.jobs();
        if jobs
            .values()
            .any(|job| job.user_id == user_id && job.is_active() && job.kind == kind && job.source_id == source_id)
        {
            return Err(AppError::conflict("This import is already running."));
        }

        let job = Arc::new(ImportJob {
            id: Uuid::now_v7(),
            user_id,
            kind,
            source_id,
            token,
            lang,
            created_at: Utc::now(),
            cancelled: CancellationToken::new(),
            progress: Mutex::new(Progress {
                status: ImportStatus::Queued,
                title: None,
                error: None,
                current: None,
                total: 0,
                done: 0,
                added: 0,
                skipped: 0,
                playlist_id: None,
                failures: Vec::new(),
            }),
        });
        let dto = job.dto();
        self.sender
            .send(job.clone())
            .map_err(|_| AppError::internal(anyhow::anyhow!("The Yandex Music import worker is not running")))?;
        jobs.insert(job.id, job);
        forget_oldest(&mut jobs);
        Ok(dto)
    }

    pub fn list(&self, user: Uuid) -> Vec<ImportDto> {
        let mut list: Vec<ImportDto> =
            self.jobs().values().filter(|job| job.user_id == user).map(|job| job.dto()).collect();
        list.sort_by(|a, b| b.created_at.cmp(&a.created_at).then(b.id.cmp(&a.id)));
        list
    }

    pub fn remove(&self, user: Uuid, id: Uuid) -> bool {
        let mut jobs = self.jobs();
        let Some(job) = jobs.get(&id).filter(|job| job.user_id == user) else { return false };
        if job.is_active() {
            job.cancelled.cancel();
        } else {
            jobs.remove(&id);
        }
        true
    }
}

fn forget_oldest(jobs: &mut HashMap<Uuid, Arc<ImportJob>>) {
    let mut finished: Vec<(DateTime<Utc>, Uuid)> =
        jobs.values().filter(|job| !job.is_active()).map(|job| (job.created_at, job.id)).collect();
    finished.sort_by(|a, b| b.cmp(a));
    for (_, id) in finished.into_iter().skip(KEPT_JOBS) {
        jobs.remove(&id);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn queue() -> (ImportQueue, mpsc::UnboundedReceiver<Arc<ImportJob>>) {
        ImportQueue::new()
    }

    #[test]
    fn the_same_source_cannot_run_twice() {
        let (queue, _receiver) = queue();
        let user = Uuid::now_v7();
        let first = queue.enqueue(user, ImportKind::Album, Some("1".into()), "t".into(), Lang::En);
        assert!(first.is_ok());
        let again = queue.enqueue(user, ImportKind::Album, Some("1".into()), "t".into(), Lang::En);
        assert!(matches!(again, Err(AppError::Conflict(_))));
        assert!(queue.enqueue(user, ImportKind::Album, Some("2".into()), "t".into(), Lang::En).is_ok());
    }

    #[test]
    fn a_stopped_worker_cannot_accept_an_import() {
        let (queue, receiver) = queue();
        drop(receiver);
        let user = Uuid::now_v7();
        assert!(queue.enqueue(user, ImportKind::Likes, None, "t".into(), Lang::En).is_err());
        assert!(queue.list(user).is_empty());
    }

    #[test]
    fn removing_cancels_a_running_import_and_forgets_a_finished_one() -> AppResult<()> {
        let (queue, mut receiver) = queue();
        let user = Uuid::now_v7();
        let dto = queue.enqueue(user, ImportKind::Likes, None, "t".into(), Lang::En)?;
        let job = receiver.try_recv().map_err(AppError::internal)?;

        assert!(!queue.remove(Uuid::nil(), dto.id));
        assert!(queue.list(Uuid::nil()).is_empty());
        assert!(queue.remove(user, dto.id));
        assert!(job.cancelled.is_cancelled());
        job.finish();
        assert_eq!(queue.list(user)[0].status, ImportStatus::Cancelled);

        assert!(queue.remove(user, dto.id));
        assert!(queue.list(user).is_empty());
        assert!(!queue.remove(user, dto.id));
        Ok(())
    }

    #[test]
    fn progress_counts_every_track_once() -> AppResult<()> {
        let (queue, mut receiver) = queue();
        queue.enqueue(Uuid::nil(), ImportKind::Likes, None, "t".into(), Lang::En)?;
        let job = receiver.try_recv().map_err(AppError::internal)?;

        job.start(Some("Likes".into()), 3);
        job.importing("A — 1");
        job.added();
        job.skipped();
        job.track_failed("A — 3", "nope".into());
        job.finish();

        let dto = job.dto();
        assert_eq!((dto.status, dto.total, dto.done, dto.added, dto.skipped), (ImportStatus::Finished, 3, 3, 1, 1));
        assert_eq!(dto.current, None);
        assert_eq!(dto.failures[0].reason, "nope");
        Ok(())
    }
}
