// SPDX-License-Identifier: AGPL-3.0-only

use std::sync::LazyLock;
use std::time::Duration;

use anyhow::Context;
use tokio::sync::Semaphore;

use crate::{AppError, AppResult};

const COST: u32 = 12;
const MAX_WAIT: Duration = Duration::from_secs(2);
static BCRYPT: Budget = Budget::new(2, 8);

struct Budget {
    workers: Semaphore,
    queue: Semaphore,
}

impl Budget {
    const fn new(workers: usize, queue: usize) -> Self {
        Self { workers: Semaphore::const_new(workers), queue: Semaphore::const_new(queue) }
    }

    async fn run<T: Send + 'static>(&'static self, work: impl FnOnce() -> T + Send + 'static) -> AppResult<T> {
        let busy = || super::throttle::retry_after(Duration::from_secs(1));
        let permit = match self.workers.try_acquire() {
            Ok(permit) => permit,
            Err(_) => {
                let _waiting = self.queue.try_acquire().map_err(|_| busy())?;
                tokio::time::timeout(MAX_WAIT, self.workers.acquire())
                    .await
                    .map_err(|_| busy())?
                    .context("Password workers stopped")?
            }
        };
        tokio::task::spawn_blocking(move || {
            // A cancelled request cannot stop bcrypt once it has started.
            let _permit = permit;
            work()
        })
        .await
        .context("Password computation was interrupted")
        .map_err(AppError::internal)
    }
}

static ABSENT_ACCOUNT_HASH: LazyLock<String> =
    LazyLock::new(|| bcrypt::hash(uuid::Uuid::new_v4().to_string(), COST).unwrap_or_default());

pub fn validate(password: &str) -> AppResult<()> {
    if password.chars().count() < 8 || password.len() > 72 {
        return Err(AppError::validation(
            "The password must contain at least 8 characters and at most 72 UTF-8 bytes.",
        ));
    }
    Ok(())
}

pub async fn hash(password: String) -> AppResult<String> {
    validate(&password)?;
    let hashed = BCRYPT.run(move || bcrypt::hash(password, COST)).await?.context("Could not hash the password")?;
    Ok(hashed)
}

pub async fn verify(password: String, hash: Option<String>) -> AppResult<bool> {
    BCRYPT
        .run(move || match hash.filter(|h| !h.is_empty()) {
            Some(hash) => bcrypt::verify(&password, &hash).unwrap_or(false),
            None => {
                let _ = bcrypt::verify(&password, &ABSENT_ACCOUNT_HASH);
                false
            }
        })
        .await
}

#[cfg(test)]
mod tests {
    use super::*;

    const PREFIX_2A_HASH: &str = "$2a$04$UuTkLRZZ6QofpDOlMz32MuuxEHA43WOemOYHPz6.SjsVsyO1tDU96";

    #[tokio::test]
    async fn verifies_hash_from_previous_backend() -> AppResult<()> {
        assert!(verify("password".to_owned(), Some(PREFIX_2A_HASH.to_owned())).await?);
        Ok(())
    }

    #[tokio::test]
    async fn rejects_wrong_password() -> AppResult<()> {
        assert!(!verify("wrong".to_owned(), Some(PREFIX_2A_HASH.to_owned())).await?);
        Ok(())
    }

    #[tokio::test]
    async fn rejects_missing_account() -> AppResult<()> {
        assert!(!verify("password".to_owned(), None).await?);
        Ok(())
    }

    #[tokio::test]
    async fn hash_round_trips() -> AppResult<()> {
        let hashed = hash("correct horse".to_owned()).await?;
        assert!(verify("correct horse".to_owned(), Some(hashed)).await?);
        Ok(())
    }

    #[tokio::test(start_paused = true)]
    async fn queue_is_bounded_and_times_out_without_running_the_work() -> anyhow::Result<()> {
        static BUDGET: Budget = Budget::new(1, 1);
        let worker = BUDGET.workers.acquire().await?;
        let queued = BUDGET.run(|| panic!("timed-out work must not start"));
        tokio::pin!(queued);
        assert!(futures_util::poll!(&mut queued).is_pending());
        assert_eq!(BUDGET.queue.available_permits(), 0);
        let overflow = BUDGET.run(|| ()).await;
        assert_eq!(overflow.err().and_then(|e| e.retry_after()), Some(Duration::from_secs(1)));
        tokio::time::advance(MAX_WAIT).await;
        assert!(matches!(queued.await, Err(AppError::TooManyRequests { .. })));
        assert_eq!(BUDGET.queue.available_permits(), 1);
        drop(worker);
        BUDGET.run(|| ()).await?;
        Ok(())
    }

    #[tokio::test]
    async fn cancelling_the_request_keeps_the_worker_until_the_job_finishes() -> anyhow::Result<()> {
        static BUDGET: Budget = Budget::new(1, 1);
        let (started, ready) = tokio::sync::oneshot::channel();
        let (finish, wait) = std::sync::mpsc::channel();
        let task = tokio::spawn(BUDGET.run(move || {
            let _ = started.send(());
            let _ = wait.recv();
        }));
        ready.await?;
        task.abort();
        assert!(task.await.is_err());
        assert_eq!(BUDGET.workers.available_permits(), 0);
        finish.send(())?;
        BUDGET.run(|| ()).await?;
        Ok(())
    }

    #[tokio::test]
    async fn rejects_passwords_outside_the_policy_before_hashing() {
        for password in [String::new(), "short".to_owned(), "я".repeat(4), "é".repeat(37)] {
            assert!(matches!(hash(password).await, Err(crate::AppError::Validation(_))));
        }
    }

    #[test]
    fn accepts_passwords_at_the_utf8_length_boundaries() {
        for password in ["password".to_owned(), "a".repeat(72), "я".repeat(36), "🔑".repeat(18)] {
            assert!(validate(&password).is_ok());
        }
    }
}
