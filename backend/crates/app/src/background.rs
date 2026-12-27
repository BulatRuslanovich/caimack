// SPDX-License-Identifier: AGPL-3.0-only

use std::sync::{Arc, OnceLock};
use std::time::Duration;
use tokio::sync::{AcquireError, OwnedSemaphorePermit, Semaphore};
use tokio_util::sync::CancellationToken;

static HEAVY: OnceLock<Arc<Semaphore>> = OnceLock::new();

pub fn capacity() -> usize {
    std::env::var("BACKGROUND_HEAVY_JOBS")
        .ok()
        .and_then(|value| value.parse().ok())
        .unwrap_or_else(|| std::thread::available_parallelism().map_or(1, |cores| (cores.get() / 2).clamp(1, 4)))
        .clamp(1, 16)
}

pub async fn permit() -> Result<OwnedSemaphorePermit, AcquireError> {
    HEAVY.get_or_init(|| Arc::new(Semaphore::new(capacity()))).clone().acquire_owned().await
}

/// Delays are measured from the end of the last pass, so a slow pass
/// never accumulates missed ticks.
pub(crate) struct Schedule {
    delay: Duration,
    interval: Duration,
}

impl Schedule {
    pub(crate) fn new(first: Duration, interval: Duration) -> Self {
        Self { delay: first, interval }
    }

    pub(crate) async fn wait(&mut self, cancel: &CancellationToken) -> bool {
        tokio::select! {
            biased;
            () = cancel.cancelled() => false,
            () = tokio::time::sleep(self.delay) => {
                self.delay = self.interval;
                true
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn cancellation_stops_periodic_work_between_passes() {
        let cancel = CancellationToken::new();
        let mut schedule = Schedule::new(Duration::ZERO, Duration::from_secs(60));
        assert!(schedule.wait(&cancel).await);
        cancel.cancel();
        assert!(!schedule.wait(&cancel).await);
        assert!(!Schedule::new(Duration::ZERO, Duration::ZERO).wait(&cancel).await);
    }
}
