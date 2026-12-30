// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::HashMap;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use super::connect::Account;
use crate::{AppError, AppResult};
use tokio::sync::Notify;
use uuid::Uuid;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Takeover {
    pub device_id: String,
    pub device_name: String,
}

pub struct Holder {
    pub device_id: String,
    pub device_name: String,
    displaced: Notify,
    displaced_by: Mutex<Option<Takeover>>,
}

impl Holder {
    fn displace(&self, by: &Holder) {
        if let Ok(mut slot) = self.displaced_by.lock() {
            *slot = Some(Takeover { device_id: by.device_id.clone(), device_name: by.device_name.clone() });
        }
        self.displaced.notify_one();
    }

    pub async fn displaced_within(&self, within: Duration) -> Option<Takeover> {
        if tokio::time::timeout(within, self.displaced.notified()).await.is_err() {
            return None;
        }
        self.displaced_by.lock().ok().and_then(|slot| slot.clone())
    }
}

#[derive(Clone)]
pub struct PlaybackRegistry {
    accounts: Arc<Mutex<HashMap<Uuid, Account>>>,
    pub(super) epoch: Uuid,
}

impl Default for PlaybackRegistry {
    fn default() -> Self {
        Self { accounts: Arc::default(), epoch: Uuid::now_v7() }
    }
}

impl PlaybackRegistry {
    pub(super) fn lock(&self) -> AppResult<MutexGuard<'_, HashMap<Uuid, Account>>> {
        self.accounts.lock().map_err(|_| AppError::Internal(anyhow::anyhow!("Playback registry is unavailable")))
    }

    pub fn claim(&self, user: Uuid, device_id: &str, device_name: &str) -> Arc<Holder> {
        let holder = Arc::new(Holder {
            device_id: device_id.to_owned(),
            device_name: device_name.to_owned(),
            displaced: Notify::new(),
            displaced_by: Mutex::new(None),
        });

        let previous = self
            .lock()
            .ok()
            .and_then(|mut accounts| accounts.entry(user).or_default().holder.replace(Arc::clone(&holder)));
        if let Some(previous) = previous
            && previous.device_id != device_id
        {
            previous.displace(&holder);
        }
        holder
    }

    pub fn release(&self, user: Uuid, holder: &Arc<Holder>) {
        if let Ok(mut accounts) = self.lock()
            && let Some(account) = accounts.get_mut(&user)
            && account.holder.as_ref().is_some_and(|current| Arc::ptr_eq(current, holder))
        {
            account.holder = None;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn new_session_on_another_device_displaces_the_holder() {
        let registry = PlaybackRegistry::default();
        let user = Uuid::now_v7();
        let phone = registry.claim(user, "phone", "Phone");
        let _laptop = registry.claim(user, "laptop", "Laptop");

        let takeover = phone.displaced_within(Duration::from_millis(50)).await;

        assert_eq!(takeover, Some(Takeover { device_id: "laptop".to_owned(), device_name: "Laptop".to_owned() }));
    }

    #[test]
    fn closing_a_replaced_session_does_not_release_the_new_holder() {
        let registry = PlaybackRegistry::default();
        let user = Uuid::now_v7();
        let old = registry.claim(user, "phone", "Phone");
        let current = registry.claim(user, "phone", "Phone");
        registry.release(user, &old);
        assert!(Arc::ptr_eq(registry.lock().unwrap()[&user].holder.as_ref().unwrap(), &current));
        registry.release(user, &current);
        assert!(registry.lock().unwrap()[&user].holder.is_none());
    }
}
