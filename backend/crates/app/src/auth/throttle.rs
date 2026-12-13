// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::HashMap;
use std::net::IpAddr;
use std::sync::Mutex;
use std::time::Duration;

use sha2::{Digest, Sha256};
use tokio::time::Instant;
use uuid::Uuid;

use crate::{AppError, AppResult};

const WINDOW: Duration = Duration::from_secs(60);
const PER_ACCOUNT: u32 = 5;
const PER_ADDRESS: u32 = 20;
const PER_PASSWORD_CHANGE: u32 = 5;
const MAX_TRACKED: usize = 10_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
enum Key {
    // Keep storage bounded even for arbitrary login input.
    Account([u8; 32]),
    Address(IpAddr),
    PasswordChange(Uuid),
}

impl Key {
    fn limit(self) -> u32 {
        match self {
            Self::Account(_) => PER_ACCOUNT,
            Self::Address(_) => PER_ADDRESS,
            Self::PasswordChange(_) => PER_PASSWORD_CHANGE,
        }
    }
}

#[derive(Debug, Default)]
struct Window {
    first_failure: Option<Instant>,
    failures: u32,
    pending: u32,
}

impl Window {
    fn expire(&mut self, now: Instant) {
        if self.first_failure.is_some_and(|first| now.duration_since(first) >= WINDOW) {
            self.first_failure = None;
            self.failures = 0;
        }
    }

    fn active(&self) -> bool {
        self.pending > 0 || self.failures > 0
    }

    fn wait(&mut self, now: Instant, limit: u32) -> Option<Duration> {
        self.expire(now);
        if self.failures >= limit {
            return self.first_failure.map(|first| WINDOW.saturating_sub(now.duration_since(first)));
        }
        (self.failures + self.pending >= limit).then_some(Duration::from_secs(1))
    }
}

#[derive(Debug, Default)]
struct State {
    windows: HashMap<Key, Window>,
    last_cleanup: Option<Instant>,
}

#[derive(Debug, Default)]
pub struct Throttle {
    state: Mutex<State>,
}

impl Throttle {
    pub fn login(&self, username: &str, address: Option<IpAddr>) -> AppResult<Reservation<'_>> {
        let mut keys = vec![Key::Account(Sha256::digest(username).into())];
        keys.extend(address.map(Key::Address));
        self.reserve(keys)
    }

    pub fn registration(&self, address: Option<IpAddr>) -> AppResult<Reservation<'_>> {
        self.reserve(address.map(Key::Address).into_iter().collect())
    }

    pub fn password_change(&self, user: Uuid) -> AppResult<Reservation<'_>> {
        self.reserve(vec![Key::PasswordChange(user)])
    }

    fn reserve(&self, keys: Vec<Key>) -> AppResult<Reservation<'_>> {
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let now = Instant::now();
        let wait = keys.iter().filter_map(|key| state.windows.get_mut(key)?.wait(now, key.limit())).max();
        if let Some(wait) = wait {
            return Err(retry_after(wait));
        }

        // Never evict active address limits to make room for a new account.
        let fits = |state: &State| {
            state.windows.len() + keys.iter().filter(|key| !state.windows.contains_key(key)).count() <= MAX_TRACKED
        };
        if !fits(&state) {
            if state.last_cleanup.is_none_or(|last| now.duration_since(last) >= Duration::from_secs(1)) {
                state.windows.retain(|_, window| {
                    window.expire(now);
                    window.active()
                });
                state.last_cleanup = Some(now);
            }
            if !fits(&state) {
                return Err(retry_after(Duration::from_secs(1)));
            }
        }
        for &key in &keys {
            state.windows.entry(key).or_default().pending += 1;
        }
        Ok(Reservation { throttle: self, keys, outcome: Outcome::Cancelled })
    }
}

enum Outcome {
    Cancelled,
    Failed,
    Succeeded,
}

#[must_use]
pub struct Reservation<'a> {
    throttle: &'a Throttle,
    keys: Vec<Key>,
    outcome: Outcome,
}

impl Reservation<'_> {
    pub fn failed(mut self) {
        self.outcome = Outcome::Failed;
    }

    pub fn succeeded(mut self) {
        self.outcome = Outcome::Succeeded;
    }
}

impl Drop for Reservation<'_> {
    fn drop(&mut self) {
        let mut state = self.throttle.state.lock().unwrap_or_else(|e| e.into_inner());
        let now = Instant::now();
        for key in &self.keys {
            let Some(window) = state.windows.get_mut(key) else { continue };
            window.pending -= 1;
            window.expire(now);
            match self.outcome {
                Outcome::Failed => {
                    window.first_failure.get_or_insert(now);
                    window.failures += 1;
                }
                Outcome::Succeeded if !matches!(key, Key::Address(_)) => {
                    window.failures = 0;
                    window.first_failure = None;
                }
                _ => {}
            }
            if !window.active() {
                state.windows.remove(key);
            }
        }
    }
}

pub(super) fn retry_after(wait: Duration) -> AppError {
    let seconds = wait.as_secs() + u64::from(wait.subsec_nanos() > 0);
    AppError::too_many_requests("Too many attempts. Try again in {0} s.", Duration::from_secs(seconds)).arg(seconds)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn address(last: u8) -> Option<IpAddr> {
        Some(IpAddr::from([203, 0, 113, last]))
    }

    #[tokio::test(start_paused = true)]
    async fn account_is_blocked_until_the_window_from_the_first_failure_expires() -> AppResult<()> {
        let throttle = Throttle::default();
        for _ in 0..PER_ACCOUNT {
            throttle.login("anna", address(1))?.failed();
        }
        tokio::time::advance(Duration::from_secs(45)).await;
        let error = throttle.login("anna", address(2)).err();
        assert_eq!(error.and_then(|e| e.retry_after()), Some(Duration::from_secs(15)));
        tokio::time::advance(Duration::from_secs(15)).await;
        assert!(throttle.login("anna", address(2)).is_ok());
        Ok(())
    }

    #[test]
    fn pending_attempts_share_the_limit_and_cancellation_returns_capacity() -> AppResult<()> {
        let throttle = Throttle::default();
        let mut pending =
            (0..PER_ACCOUNT).map(|_| throttle.login("anna", address(1))).collect::<AppResult<Vec<_>>>()?;
        assert!(throttle.login("anna", address(2)).is_err());
        pending.pop();
        throttle.login("anna", address(2))?.succeeded();
        let _another = throttle.login("anna", address(1))?;
        assert!(throttle.login("anna", None).is_err());
        Ok(())
    }

    #[test]
    fn login_and_registration_share_address_failures_even_after_account_success() -> AppResult<()> {
        let throttle = Throttle::default();
        for _ in 1..PER_ACCOUNT {
            throttle.login("anna", address(1))?.failed();
        }
        throttle.login("anna", address(1))?.succeeded();
        throttle.login("anna", address(2))?.failed();
        assert!(throttle.login("anna", address(2)).is_ok());
        for _ in (PER_ACCOUNT - 1)..PER_ADDRESS {
            throttle.registration(address(1))?.failed();
        }
        assert!(throttle.login("boris", address(1)).is_err());
        assert!(throttle.registration(address(1)).is_err());
        assert!(throttle.login("anna", address(2)).is_ok());
        Ok(())
    }

    #[test]
    fn password_change_is_limited_per_user() -> AppResult<()> {
        let throttle = Throttle::default();
        let (anna, boris) = (Uuid::now_v7(), Uuid::now_v7());
        for _ in 0..PER_PASSWORD_CHANGE - 1 {
            throttle.password_change(anna)?.failed();
        }
        let last = throttle.password_change(anna)?;
        assert!(throttle.password_change(anna).is_err());
        assert!(throttle.password_change(boris).is_ok());
        last.succeeded();
        throttle.password_change(anna)?.failed();
        assert!(throttle.password_change(anna).is_ok());
        Ok(())
    }

    #[tokio::test(start_paused = true)]
    async fn capacity_is_hard_and_cleanup_preserves_active_reservations() -> AppResult<()> {
        let throttle = Throttle::default();
        let held = throttle.registration(address(1))?;
        for _ in 1..MAX_TRACKED {
            throttle.password_change(Uuid::now_v7())?.failed();
        }
        assert!(throttle.login("new", address(2)).is_err());
        assert_eq!(throttle.state.lock().unwrap().windows.len(), MAX_TRACKED);
        tokio::time::advance(WINDOW).await;
        throttle.login("new", address(2))?.succeeded();
        held.failed();
        assert_eq!(throttle.state.lock().unwrap().windows.len(), 1);
        Ok(())
    }
}
