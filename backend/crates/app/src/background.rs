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

/// Wait after each completed pass so slow jobs never overlap or accumulate missed ticks.
pub(crate) async fn periodic<F: Future<Output = ()>>(
    cancel: &CancellationToken,
    first: Duration,
    interval: Duration,
    pass: impl Fn() -> F,
) {
    let mut delay = first;
    loop {
        tokio::select! {
            biased;
            () = cancel.cancelled() => return,
            () = tokio::time::sleep(delay) => {}
        }
        pass().await;
        delay = interval;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn cancellation_stops_periodic_work_between_passes() {
        let cancel = CancellationToken::new();
        let passes = std::cell::Cell::new(0);
        periodic(&cancel, Duration::ZERO, Duration::ZERO, || async {
            passes.set(passes.get() + 1);
            cancel.cancel();
        })
        .await;
        periodic(&cancel, Duration::ZERO, Duration::ZERO, || async {
            passes.set(passes.get() + 1);
        })
        .await;
        assert_eq!(passes.get(), 1);
    }
}
