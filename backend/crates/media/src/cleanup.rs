// SPDX-License-Identifier: AGPL-3.0-only

//! Best-effort cleanup of unpublished files and committed catalog deletions.
//! Keep cleanup independent of heavy jobs: an importer may still hold its
//! heavy-job permit when it drops its staging directory.
use std::path::Path;

use tokio::sync::Semaphore;

static SLOTS: Semaphore = Semaphore::const_new(2);

async fn execute(job: impl FnOnce() + Send + 'static) {
    let Ok(slot) = SLOTS.acquire().await else { return };
    if let Err(error) = tokio::task::spawn_blocking(move || {
        let _slot = slot;
        job();
    })
    .await
    {
        tracing::error!(%error, "File cleanup task failed");
    }
}

/// A cancelled HTTP request must not cancel cleanup of an already committed deletion.
pub async fn run(job: impl FnOnce() + Send + 'static) {
    if let Err(error) = tokio::spawn(execute(job)).await {
        tracing::error!(%error, "File cleanup interrupted");
    }
}

/// Drop cannot await the filesystem. Outside Tokio the caller is synchronous.
pub fn defer(job: impl FnOnce() + Send + 'static) {
    if let Ok(runtime) = tokio::runtime::Handle::try_current() {
        runtime.spawn(execute(job));
    } else {
        job();
    }
}

pub fn remove_dir(path: &Path) {
    if let Err(error) = std::fs::remove_dir_all(path)
        && error.kind() != std::io::ErrorKind::NotFound
    {
        tracing::warn!(path = %path.display(), %error, "Could not remove directory");
    }
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use super::*;

    #[tokio::test]
    async fn queued_cleanup_survives_caller_cancellation() -> anyhow::Result<()> {
        let busy = SLOTS.acquire_many(2).await?;
        let (sent, received) = tokio::sync::oneshot::channel();
        let cleanup = run(move || {
            let _ = sent.send(());
        });
        assert!(tokio::time::timeout(Duration::from_millis(10), cleanup).await.is_err());
        drop(busy);
        tokio::time::timeout(Duration::from_secs(3), received).await??;
        Ok(())
    }
}
