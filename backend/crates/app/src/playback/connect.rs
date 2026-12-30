// SPDX-License-Identifier: AGPL-3.0-only

//! Account-scoped discovery and acknowledged commands. Audio and listening telemetry
//! are owned by the renderer; connecting a controller never claims playback.

use std::collections::HashMap;
use std::sync::Arc;
use std::time::{Duration, Instant};

use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use tokio::sync::{mpsc, watch};
use uuid::Uuid;

use super::REPEAT_MODES;
use super::registry::{Holder, PlaybackRegistry};
use crate::{AppError, AppResult};

pub const COMMAND_TIMEOUT: Duration = Duration::from_secs(10);
const COMMAND_RETENTION: Duration = Duration::from_secs(120);
const MAX_DEVICES: usize = 32;
const MAX_COMMANDS: usize = 128;
const MAX_QUEUE: usize = 10_000;
const DEVICE_LEASE: Duration = Duration::from_secs(40);

#[derive(Debug, Clone, Deserialize, Serialize, PartialEq)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum PlaybackCollection {
    Album { id: Uuid },
    Playlist { id: Uuid },
}

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Playback {
    pub track_ids: Vec<Uuid>,
    pub index: usize,
    pub order: Vec<usize>,
    pub position_seconds: f64,
    pub is_playing: bool,
    pub buffering: bool,
    pub volume: f64,
    pub muted: bool,
    pub shuffle: bool,
    pub repeat: String,
    pub radio: Option<serde_json::Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub collection: Option<PlaybackCollection>,
    pub crossfade: f64,
    pub smart_transitions: bool,
    pub normalize_volume: bool,
    pub autoplay: bool,
    pub sleep_timer: Option<serde_json::Value>,
}

impl Default for Playback {
    fn default() -> Self {
        Self {
            track_ids: Vec::new(),
            index: 0,
            order: Vec::new(),
            position_seconds: 0.0,
            is_playing: false,
            buffering: false,
            volume: 1.0,
            muted: false,
            shuffle: false,
            repeat: "off".into(),
            radio: None,
            collection: None,
            crossfade: 0.0,
            smart_transitions: true,
            normalize_volume: false,
            autoplay: true,
            sleep_timer: None,
        }
    }
}

// A queue may contain the same recording more than once. Only positions must be unique.
fn valid_queue(len: usize, index: usize, order: Option<&[usize]>) -> bool {
    if len > MAX_QUEUE || index >= len.max(1) {
        return false;
    }
    let Some(order) = order else { return true };
    if order.len() != len {
        return false;
    }
    let mut seen = vec![false; len];
    order.iter().all(|&i| i < len && !std::mem::replace(&mut seen[i], true))
}

fn valid_position(seconds: f64) -> bool {
    seconds.is_finite() && seconds >= 0.0
}

impl Playback {
    fn validate(&self) -> AppResult<()> {
        if !valid_queue(self.track_ids.len(), self.index, Some(&self.order))
            || (self.track_ids.is_empty() && self.is_playing)
            || !valid_position(self.position_seconds)
            || !self.volume.is_finite()
            || !(0.0..=1.0).contains(&self.volume)
            || !self.crossfade.is_finite()
            || !(0.0..=30.0).contains(&self.crossfade)
            || !REPEAT_MODES.contains(&self.repeat.as_str())
            || self.radio.as_ref().is_some_and(|value| !value.get("reasons").is_some_and(serde_json::Value::is_object))
            || self.radio.as_ref().is_some_and(|value| value.to_string().len() > 256_000)
            || self.sleep_timer.as_ref().is_some_and(|value| value.to_string().len() > 256)
        {
            return Err(AppError::validation("Invalid playback state."));
        }
        Ok(())
    }
}

#[derive(Debug, Clone, Deserialize, Serialize, PartialEq)]
#[serde(tag = "type", rename_all = "camelCase", rename_all_fields = "camelCase")]
pub enum Command {
    SetPlaying {
        playing: bool,
    },
    Next,
    Previous,
    Seek {
        position_seconds: f64,
    },
    SetVolume {
        volume: f64,
    },
    SetMuted {
        muted: bool,
    },
    SetShuffle {
        shuffle: bool,
    },
    SetRepeat {
        repeat: String,
    },
    Play {
        track_ids: Vec<Uuid>,
        index: usize,
        position_seconds: f64,
        playing: bool,
        shuffle: bool,
        repeat: String,
        source: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        collection: Option<PlaybackCollection>,
        order: Option<Vec<usize>>,
        radio: Option<serde_json::Value>,
    },
    PlayAudiobook {
        book_id: Uuid,
        chapter_id: Uuid,
        position_ms: u64,
        playing: bool,
        #[serde(default)]
        keep_position: bool,
    },
    Enqueue {
        track_id: Uuid,
        next: bool,
    },
    Remove {
        index: usize,
        track_id: Uuid,
    },
    Move {
        from: usize,
        to: usize,
        track_id: Uuid,
    },
    Jump {
        index: usize,
        track_id: Uuid,
    },
    SkipQueueTo {
        index: usize,
        track_id: Uuid,
    },
    Clear,
    ClearUpcoming,
    StartRadio {
        seed_track_id: Option<Uuid>,
    },
    SetRadioFocus {
        focus: String,
    },
    SetCrossfade {
        seconds: f64,
    },
    SetSmartTransitions {
        enabled: bool,
    },
    SetNormalizeVolume {
        enabled: bool,
    },
    SetAutoplay {
        enabled: bool,
    },
    SetSleepTimer {
        minutes: Option<u32>,
        track_end: bool,
    },
}

impl Command {
    fn validate(&self) -> AppResult<()> {
        let valid = match self {
            Self::Seek { position_seconds } => valid_position(*position_seconds),
            Self::SetVolume { volume } => volume.is_finite() && (0.0..=1.0).contains(volume),
            Self::SetCrossfade { seconds } => seconds.is_finite() && (0.0..=30.0).contains(seconds),
            Self::SetRepeat { repeat } => REPEAT_MODES.contains(&repeat.as_str()),
            Self::Play { track_ids, index, position_seconds, repeat, source, order, radio, .. } => {
                !track_ids.is_empty()
                    && valid_queue(track_ids.len(), *index, order.as_deref())
                    && valid_position(*position_seconds)
                    && REPEAT_MODES.contains(&repeat.as_str())
                    && source.as_ref().is_none_or(|source| source.len() <= 128)
                    && radio.as_ref().is_none_or(|value| value.is_object() && value.to_string().len() <= 256_000)
            }
            Self::PlayAudiobook { position_ms, .. } => *position_ms <= i64::MAX as u64,
            Self::SetRadioFocus { focus } => ["closer", "balanced", "wider"].contains(&focus.as_str()),
            Self::SetSleepTimer { minutes, .. } => minutes.is_none_or(|minutes| (1..=1440).contains(&minutes)),
            _ => true,
        };
        if valid { Ok(()) } else { Err(AppError::validation("Invalid playback command.")) }
    }

    fn edits_queue(&self) -> bool {
        matches!(self, Self::Remove { .. } | Self::Move { .. } | Self::Jump { .. } | Self::SkipQueueTo { .. })
    }
}

#[derive(Debug, Clone, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct CommandRequest {
    pub id: Uuid,
    pub connection_id: Uuid,
    pub device_id: String,
    pub queue_revision: Option<u64>,
    pub command: Command,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Envelope {
    pub id: Uuid,
    pub connection_id: Uuid,
    pub expires_at: DateTime<Utc>,
    pub queue_revision: Option<u64>,
    pub command: Command,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Device {
    pub id: String,
    pub name: String,
    pub connection_id: Uuid,
    pub kind: String,
    pub audiobooks: bool,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ActivePlayback {
    pub device_id: String,
    pub queue_revision: u64,
    pub reported_at: DateTime<Utc>,
    #[serde(flatten)]
    pub state: Playback,
}

#[derive(Debug, Clone, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BookPlayback {
    pub book_id: Uuid,
    pub chapter_id: Uuid,
    pub position_ms: u64,
    pub playing: bool,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ActiveBook {
    pub device_id: String,
    pub reported_at: DateTime<Utc>,
    #[serde(flatten)]
    pub state: BookPlayback,
}

#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Snapshot {
    pub epoch: Uuid,
    pub version: u64,
    pub devices: Vec<Device>,
    pub playback: Option<ActivePlayback>,
    pub audiobook: Option<ActiveBook>,
}

type Outcome = Option<Result<(), String>>;

struct Pending {
    request: CommandRequest,
    created: Instant,
    outcome: watch::Sender<Outcome>,
}

struct Connected {
    device: Device,
    commands: mpsc::Sender<Envelope>,
    seen: Instant,
}

pub(super) struct Account {
    pub(super) holder: Option<Arc<Holder>>,
    devices: HashMap<String, Connected>,
    playback: Option<ActivePlayback>,
    audiobook: Option<ActiveBook>,
    media_known: bool,
    version: u64,
    changed: watch::Sender<u64>,
    pending: HashMap<Uuid, Pending>,
    touched: Instant,
}

impl Default for Account {
    fn default() -> Self {
        Self {
            holder: None,
            devices: HashMap::new(),
            playback: None,
            audiobook: None,
            media_known: false,
            version: 0,
            changed: watch::channel(0).0,
            pending: HashMap::new(),
            touched: Instant::now(),
        }
    }
}

fn disconnected() -> AppError {
    AppError::conflict("Playback device disconnected.")
}

impl Account {
    fn connection(&mut self, device: &str, connection: Uuid) -> AppResult<&mut Connected> {
        self.devices
            .get_mut(device)
            .filter(|entry| entry.device.connection_id == connection && entry.seen.elapsed() < DEVICE_LEASE)
            .ok_or_else(disconnected)
    }

    fn expire_devices(&mut self) {
        let expired: Vec<_> = self
            .devices
            .values()
            .filter(|device| device.seen.elapsed() >= DEVICE_LEASE)
            .map(|device| (device.device.id.clone(), device.device.connection_id))
            .collect();
        for (device, connection) in expired {
            self.disconnect(&device, connection);
        }
    }

    fn notify(&mut self) {
        self.version += 1;
        self.touched = Instant::now();
        self.changed.send_replace(self.version);
    }

    fn disconnect(&mut self, device_id: &str, connection_id: Uuid) {
        if !self.devices.get(device_id).is_some_and(|device| device.device.connection_id == connection_id) {
            return;
        }
        self.devices.remove(device_id);
        if self.devices.len() < 2 || self.playback.as_ref().is_some_and(|active| active.device_id == device_id) {
            self.playback = None;
        }
        if let Some(book) = self.audiobook.as_mut().filter(|book| book.device_id == device_id) {
            book.device_id.clear();
            book.reported_at = Utc::now();
            book.state.playing = false;
        }
        for pending in self.pending.values() {
            if pending.request.connection_id == connection_id && pending.outcome.borrow().is_none() {
                pending.outcome.send_replace(Some(Err("Playback device disconnected.".into())));
            }
        }
        self.notify();
    }
}

pub struct Connection {
    pub id: Uuid,
    pub commands: mpsc::Receiver<Envelope>,
    pub changed: watch::Receiver<u64>,
}

impl PlaybackRegistry {
    // A session change, reconnect and state update must observe the same account.
    pub fn report_connected(&self, user: Uuid, device_id: &str, connection_id: Uuid, state: Playback) -> AppResult<()> {
        state.validate()?;
        let mut accounts = self.lock()?;
        let account = accounts.get_mut(&user).ok_or_else(disconnected)?;
        account.connection(device_id, connection_id)?;
        let can_report = match &account.holder {
            Some(holder) => holder.device_id == device_id,
            None => state.is_playing || account.playback.as_ref().is_none_or(|active| active.device_id == device_id),
        };
        if !can_report {
            return Err(AppError::conflict("Another device holds playback."));
        }
        if state.is_playing {
            account.media_known = true;
            account.audiobook = None;
        }
        let previous = account.playback.as_ref();
        let changed = previous.is_none_or(|previous| {
            previous.device_id != device_id
                || previous.state.track_ids != state.track_ids
                || previous.state.order != state.order
        });
        // Keep revisions increasing across disconnects, even when there is no saved playback.
        let queue_revision =
            previous.filter(|_| !changed).map_or(account.version + 1, |previous| previous.queue_revision);
        account.playback =
            Some(ActivePlayback { device_id: device_id.to_owned(), queue_revision, reported_at: Utc::now(), state });
        account.notify();
        Ok(())
    }

    pub fn register(&self, user: Uuid, device_id: &str, name: &str) -> AppResult<Connection> {
        self.register_device(user, device_id, name, "web", false)
    }

    pub fn register_device(
        &self,
        user: Uuid,
        device_id: &str,
        name: &str,
        kind: &str,
        audiobooks: bool,
    ) -> AppResult<Connection> {
        super::require_device(Some(device_id))?;
        if device_id.len() > 128 {
            return Err(AppError::validation("Invalid deviceId."));
        }
        let mut accounts = self.lock()?;
        accounts.retain(|_, account| {
            account.holder.is_some() || !account.devices.is_empty() || account.touched.elapsed() < COMMAND_RETENTION
        });
        let account = accounts.entry(user).or_default();
        account.expire_devices();
        if account.devices.len() >= MAX_DEVICES && !account.devices.contains_key(device_id) {
            return Err(AppError::conflict("Too many connected playback devices."));
        }
        if let Some(previous) = account.devices.get(device_id) {
            account.disconnect(device_id, previous.device.connection_id);
        }
        if account.devices.len() == 1 {
            // A report sent before the peer disconnected may have arrived while this device was alone.
            account.playback = None;
        }
        let id = Uuid::now_v7();
        let (commands, receiver) = mpsc::channel(32);
        account.devices.insert(
            device_id.to_owned(),
            Connected {
                device: Device {
                    id: device_id.to_owned(),
                    name: super::device_name(Some(name)),
                    connection_id: id,
                    audiobooks,
                    kind: if kind == "android" { "android" } else { "web" }.to_owned(),
                },
                commands,
                seen: Instant::now(),
            },
        );
        account.notify();
        Ok(Connection { id, commands: receiver, changed: account.changed.subscribe() })
    }

    pub fn unregister(&self, user: Uuid, device_id: &str, connection_id: Uuid) {
        if let Ok(mut accounts) = self.lock()
            && let Some(account) = accounts.get_mut(&user)
        {
            account.disconnect(device_id, connection_id);
        }
    }

    pub fn heartbeat(&self, user: Uuid, device_id: &str, connection_id: Uuid) -> AppResult<()> {
        let mut accounts = self.lock()?;
        let device = accounts.get_mut(&user).ok_or_else(disconnected)?.connection(device_id, connection_id)?;
        device.seen = Instant::now();
        Ok(())
    }

    pub fn snapshot(&self, user: Uuid) -> AppResult<Snapshot> {
        let mut accounts = self.lock()?;
        let Some(account) = accounts.get_mut(&user) else {
            return Ok(Snapshot { epoch: self.epoch, ..Snapshot::default() });
        };
        account.expire_devices();
        let mut devices: Vec<_> = account.devices.values().map(|device| device.device.clone()).collect();
        devices.sort_by(|a, b| a.name.cmp(&b.name).then_with(|| a.id.cmp(&b.id)));
        Ok(Snapshot {
            epoch: self.epoch,
            version: account.version,
            devices,
            playback: account.playback.clone(),
            audiobook: account.audiobook.clone(),
        })
    }

    pub async fn restore_book(&self, db: &sqlx::PgPool, user: Uuid) -> AppResult<()> {
        if self.lock()?.get(&user).is_none_or(|account| account.media_known) {
            return Ok(());
        }
        // A delayed offline bookmark must not replace music that was played more recently.
        let last: Option<(Uuid, Uuid, i64)> = sqlx::query_as(
            "SELECT book_id, chapter_id, position_ms FROM audiobook_state
             WHERE user_id = $1 AND chapter_id IS NOT NULL
               AND NOT EXISTS (SELECT 1 FROM playback_events e WHERE e.user_id = $1
                 AND e.type IN (1,2,3,4,6) AND e.occurred_at >= to_timestamp(updated_at_ms / 1000.0))
             ORDER BY updated_at_ms DESC LIMIT 1",
        )
        .bind(user)
        .fetch_optional(db)
        .await?;
        let mut accounts = self.lock()?;
        if let Some(account) = accounts.get_mut(&user).filter(|a| !a.media_known) {
            account.media_known = true;
            if let Some((book_id, chapter_id, position_ms)) = last {
                account.audiobook = Some(ActiveBook {
                    device_id: String::new(),
                    reported_at: Utc::now(),
                    state: BookPlayback { book_id, chapter_id, position_ms: position_ms as u64, playing: false },
                });
                account.notify();
            }
        }
        Ok(())
    }

    pub fn clear_books(&self) -> AppResult<()> {
        for account in self.lock()?.values_mut() {
            if account.audiobook.take().is_some() {
                account.notify();
            }
        }
        Ok(())
    }

    pub fn report_book(
        &self,
        user: Uuid,
        device: &str,
        connection: Uuid,
        state: Option<BookPlayback>,
        claim: bool,
    ) -> AppResult<()> {
        let mut accounts = self.lock()?;
        let account = accounts.get_mut(&user).ok_or_else(disconnected)?;
        if !account.connection(device, connection)?.device.audiobooks {
            return Err(disconnected());
        }
        let owns = account.audiobook.as_ref().is_some_and(|book| book.device_id == device);
        if !owns && !(claim && state.is_some()) {
            return Ok(());
        }
        if state.as_ref().is_some_and(|book| book.position_ms > i64::MAX as u64) {
            return Err(AppError::validation("Invalid audiobook position."));
        }
        account.media_known = true;
        account.audiobook =
            state.map(|state| ActiveBook { device_id: device.to_owned(), reported_at: Utc::now(), state });
        account.notify();
        Ok(())
    }

    pub fn send(&self, user: Uuid, request: CommandRequest) -> AppResult<watch::Receiver<Outcome>> {
        request.command.validate()?;
        let mut accounts = self.lock()?;
        let account = accounts.get_mut(&user).ok_or_else(|| AppError::not_found("Playback device is offline."))?;
        account.pending.retain(|_, pending| pending.created.elapsed() < COMMAND_RETENTION);
        if let Some(pending) = account.pending.get(&request.id) {
            if pending.request != request {
                return Err(AppError::conflict("Command ID was already used."));
            }
            if pending.created.elapsed() > COMMAND_TIMEOUT && pending.outcome.borrow().is_none() {
                pending.outcome.send_replace(Some(Err("Playback command expired.".into())));
            }
            return Ok(pending.outcome.subscribe());
        }
        if account.pending.len() >= MAX_COMMANDS {
            let oldest = account
                .pending
                .iter()
                .filter(|(_, pending)| pending.outcome.borrow().is_some())
                .min_by_key(|(_, pending)| pending.created)
                .map(|(id, _)| *id);
            if let Some(id) = oldest {
                account.pending.remove(&id);
            } else {
                return Err(AppError::conflict("Too many playback commands."));
            }
        }
        let device = account
            .devices
            .get(&request.device_id)
            .filter(|device| device.seen.elapsed() < DEVICE_LEASE)
            .ok_or_else(|| AppError::not_found("Playback device is offline."))?;
        if request.connection_id != device.device.connection_id {
            return Err(disconnected());
        }
        if matches!(request.command, Command::PlayAudiobook { .. }) && !device.device.audiobooks {
            return Err(AppError::conflict("This device cannot play audiobooks."));
        }
        if request.command.edits_queue()
            && !account.playback.as_ref().is_some_and(|active| {
                active.device_id == request.device_id && Some(active.queue_revision) == request.queue_revision
            })
        {
            return Err(AppError::conflict("The playback queue changed. Try again."));
        }
        let envelope = Envelope {
            id: request.id,
            connection_id: request.connection_id,
            expires_at: Utc::now() + chrono::Duration::seconds(COMMAND_TIMEOUT.as_secs() as i64),
            queue_revision: request.queue_revision,
            command: request.command.clone(),
        };
        device.commands.try_send(envelope).map_err(|_| AppError::conflict("Playback device is not responding."))?;
        let (outcome, receipt) = watch::channel(None);
        account.pending.insert(request.id, Pending { request, created: Instant::now(), outcome });
        Ok(receipt)
    }

    pub fn acknowledge(
        &self,
        user: Uuid,
        device_id: &str,
        connection_id: Uuid,
        id: Uuid,
        error: Option<String>,
    ) -> AppResult<()> {
        let mut accounts = self.lock()?;
        let pending = accounts
            .get_mut(&user)
            .and_then(|account| account.pending.get_mut(&id))
            .filter(|pending| pending.request.device_id == device_id && pending.request.connection_id == connection_id)
            .ok_or_else(|| AppError::not_found("Playback command is no longer available."))?;
        if pending.created.elapsed() > COMMAND_TIMEOUT {
            return Err(AppError::conflict("Playback command expired."));
        }
        if pending.outcome.borrow().is_none() {
            pending.outcome.send_replace(Some(error.map_or(Ok(()), |error| Err(error.chars().take(256).collect()))));
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn play() -> Command {
        Command::SetPlaying { playing: true }
    }

    fn request(target: &str, connection_id: Uuid) -> CommandRequest {
        CommandRequest {
            id: Uuid::now_v7(),
            connection_id,
            device_id: target.into(),
            queue_revision: None,
            command: play(),
        }
    }

    #[tokio::test]
    async fn discovery_does_not_steal_playback_and_is_scoped_to_the_account() {
        let hub = PlaybackRegistry::default();
        let user = Uuid::now_v7();
        let _phone = hub.register(user, "phone", "Phone").unwrap();
        let _computer = hub.register(user, "computer", "Computer").unwrap();
        let snapshot = hub.snapshot(user).unwrap();
        assert_eq!(snapshot.devices.len(), 2);
        assert!(snapshot.playback.is_none());
        assert!(hub.snapshot(Uuid::now_v7()).unwrap().devices.is_empty());
    }

    #[tokio::test]
    async fn a_replaced_connection_cannot_remove_the_new_device_or_ack_its_commands() {
        let hub = PlaybackRegistry::default();
        let user = Uuid::now_v7();
        let old = hub.register(user, "phone", "Phone").unwrap();
        let mut new = hub.register(user, "phone", "Phone").unwrap();
        hub.unregister(user, "phone", old.id);
        assert!(hub.send(user, request("phone", old.id)).is_err());
        assert!(new.commands.try_recv().is_err());
        let command = request("phone", new.id);
        let _receipt = hub.send(user, command.clone()).unwrap();
        let received = new.commands.recv().await.unwrap();
        assert_eq!(received.id, command.id);
        assert!(hub.acknowledge(user, "phone", old.id, command.id, None).is_err());
        assert!(hub.acknowledge(user, "phone", new.id, command.id, None).is_ok());
    }

    #[tokio::test]
    async fn audiobook_transfer_requires_a_capable_device_and_keeps_the_music_queue_intact() {
        let hub = PlaybackRegistry::default();
        let user = Uuid::now_v7();
        let music_only = hub.register(user, "phone", "Phone").unwrap();
        let mut transfer = request("phone", music_only.id);
        transfer.command = Command::PlayAudiobook {
            book_id: Uuid::now_v7(),
            chapter_id: Uuid::now_v7(),
            position_ms: 23_141,
            playing: false,
            keep_position: false,
        };
        assert!(hub.send(user, transfer.clone()).is_err());
        hub.unregister(user, "phone", music_only.id);
        let mut phone = hub.register_device(user, "phone", "Phone", "android", true).unwrap();
        transfer.connection_id = phone.id;
        let _receipt = hub.send(user, transfer.clone()).unwrap();
        assert_eq!(phone.commands.recv().await.unwrap().command, transfer.command);
        assert!(hub.snapshot(user).unwrap().playback.is_none());
    }

    #[test]
    fn last_book_survives_idle_music_reports_and_disconnect_until_music_actually_plays() {
        let hub = PlaybackRegistry::default();
        let user = Uuid::now_v7();
        let phone = hub.register_device(user, "phone", "Phone", "android", true).unwrap();
        let web = hub.register_device(user, "web", "Browser", "web", true).unwrap();
        let mut music =
            Playback { track_ids: vec![Uuid::now_v7()], order: vec![0], is_playing: true, ..Default::default() };
        hub.report_connected(user, "phone", phone.id, music.clone()).unwrap();
        let mut book =
            BookPlayback { book_id: Uuid::now_v7(), chapter_id: Uuid::now_v7(), position_ms: 42_310, playing: true };
        hub.report_book(user, "web", web.id, Some(book.clone()), true).unwrap();
        music.is_playing = false;
        hub.report_connected(user, "phone", phone.id, music.clone()).unwrap();
        hub.clear_books().unwrap();
        assert_eq!(hub.snapshot(user).unwrap().playback.unwrap().state.track_ids, music.track_ids);
        assert!(hub.snapshot(user).unwrap().audiobook.is_none());
        hub.report_book(user, "web", web.id, Some(book.clone()), true).unwrap();
        hub.report_book(user, "phone", phone.id, None, false).unwrap();
        assert_eq!(hub.snapshot(user).unwrap().audiobook.unwrap().state, book);
        hub.unregister(user, "web", web.id);
        book.playing = false;
        let remembered = hub.snapshot(user).unwrap().audiobook.unwrap();
        assert!(remembered.device_id.is_empty());
        assert_eq!(remembered.state, book);
        assert!(hub.report_book(user, "web", web.id, Some(book), true).is_err());
        music.is_playing = true;
        hub.report_connected(user, "phone", phone.id, music).unwrap();
        assert!(hub.snapshot(user).unwrap().audiobook.is_none());
    }

    #[tokio::test]
    async fn retrying_a_command_id_delivers_it_once_and_reuses_the_result() {
        let hub = PlaybackRegistry::default();
        let user = Uuid::now_v7();
        let mut device = hub.register(user, "phone", "Phone").unwrap();
        let command = request("phone", device.id);
        let first = hub.send(user, command.clone()).unwrap();
        let retry = hub.send(user, command.clone()).unwrap();
        assert_eq!(device.commands.recv().await.unwrap().id, command.id);
        assert!(device.commands.try_recv().is_err());
        hub.acknowledge(user, "phone", device.id, command.id, None).unwrap();
        assert_eq!(*first.borrow(), Some(Ok(())));
        assert_eq!(*retry.borrow(), Some(Ok(())));
        let mut reused = command;
        reused.command = Command::Next;
        assert!(hub.send(user, reused).is_err());
    }

    #[tokio::test]
    async fn commands_cannot_reach_another_account_or_an_offline_device() {
        let hub = PlaybackRegistry::default();
        let user = Uuid::now_v7();
        let device = hub.register(user, "phone", "Phone").unwrap();
        assert!(hub.send(Uuid::now_v7(), request("phone", device.id)).is_err());
        hub.unregister(user, "phone", device.id);
        assert!(hub.send(user, request("phone", device.id)).is_err());
    }

    #[tokio::test]
    async fn disconnect_fails_pending_commands_instead_of_replaying_them_on_reconnect() {
        let hub = PlaybackRegistry::default();
        let user = Uuid::now_v7();
        let device = hub.register(user, "phone", "Phone").unwrap();
        let receipt = hub.send(user, request("phone", device.id)).unwrap();
        hub.unregister(user, "phone", device.id);
        assert!(receipt.borrow().as_ref().unwrap().is_err());
        let mut reconnected = hub.register(user, "phone", "Phone").unwrap();
        assert!(reconnected.commands.try_recv().is_err());
    }

    #[test]
    fn queue_order_addresses_occurrences_and_must_be_a_permutation() {
        assert!(valid_queue(0, 0, Some(&[])));
        assert!(valid_queue(3, 2, None));
        assert!(valid_queue(3, 2, Some(&[2, 0, 1])));
        assert!(!valid_queue(3, 2, Some(&[0, 2, 2])));
        assert!(!valid_queue(3, 2, Some(&[0, 2, 3])));
        assert!(!valid_queue(MAX_QUEUE + 1, 0, None));
        assert!(!valid_queue(2, 2, None));
    }

    #[test]
    fn playback_validation_rejects_invalid_order_and_non_finite_positions() {
        let mut state =
            Playback { track_ids: vec![Uuid::now_v7(), Uuid::now_v7()], order: vec![0, 0], ..Default::default() };
        assert!(state.validate().is_err());
        state.order = vec![1, 0];
        assert!(state.validate().is_ok());
        state.position_seconds = f64::NAN;
        assert!(state.validate().is_err());
    }

    #[test]
    fn expired_presence_cannot_receive_commands_or_be_revived_with_an_old_heartbeat() {
        let hub = PlaybackRegistry::default();
        let user = Uuid::now_v7();
        let connection = hub.register(user, "phone", "Phone").unwrap();
        hub.lock().unwrap().get_mut(&user).unwrap().devices.get_mut("phone").unwrap().seen =
            Instant::now() - DEVICE_LEASE;
        assert!(hub.send(user, request("phone", connection.id)).is_err());
        assert!(hub.heartbeat(user, "phone", connection.id).is_err());
        let state = Playback { track_ids: vec![Uuid::nil()], order: vec![0], is_playing: true, ..Default::default() };
        assert!(hub.report_connected(user, "phone", connection.id, state).is_err());
        assert!(hub.snapshot(user).unwrap().playback.is_none());
        assert!(hub.snapshot(user).unwrap().devices.is_empty());
    }

    #[test]
    fn only_the_current_renderer_can_publish_and_disconnect_clears_its_queue_for_all_peers() {
        let hub = PlaybackRegistry::default();
        let user = Uuid::now_v7();
        let phone = hub.register(user, "phone", "Phone").unwrap();
        let web = hub.register(user, "web", "Web").unwrap();
        let _desktop = hub.register(user, "desktop", "Desktop").unwrap();
        let state =
            Playback { track_ids: vec![Uuid::now_v7()], order: vec![0], is_playing: true, ..Default::default() };
        let _owner = hub.claim(user, "phone", "Phone");
        hub.report_connected(user, "phone", phone.id, state.clone()).unwrap();
        let _new_owner = hub.claim(user, "web", "Web");
        hub.report_connected(user, "web", web.id, state.clone()).unwrap();
        assert!(hub.report_connected(user, "phone", phone.id, state).is_err());
        assert_eq!(hub.snapshot(user).unwrap().playback.unwrap().device_id, "web");
        hub.unregister(user, "web", web.id);
        let snapshot = hub.snapshot(user).unwrap();
        assert_eq!(snapshot.devices.len(), 2);
        assert!(snapshot.playback.is_none());
    }

    #[test]
    fn progress_reports_do_not_invalidate_queue_edits_but_reordering_does() {
        let hub = PlaybackRegistry::default();
        let user = Uuid::now_v7();
        let connection = hub.register(user, "phone", "Phone").unwrap();
        let mut playback =
            Playback { track_ids: vec![Uuid::now_v7(), Uuid::now_v7()], order: vec![0, 1], ..Default::default() };
        hub.report_connected(user, "phone", connection.id, playback.clone()).unwrap();
        let revision = hub.snapshot(user).unwrap().playback.unwrap().queue_revision;
        let skip = CommandRequest {
            command: Command::SkipQueueTo { index: 1, track_id: playback.track_ids[1] },
            queue_revision: Some(revision),
            ..request("phone", connection.id)
        };
        playback.position_seconds = 42.0;
        hub.report_connected(user, "phone", connection.id, playback.clone()).unwrap();
        assert_eq!(hub.snapshot(user).unwrap().playback.unwrap().queue_revision, revision);
        playback.order.reverse();
        hub.report_connected(user, "phone", connection.id, playback).unwrap();
        assert!(hub.snapshot(user).unwrap().playback.unwrap().queue_revision > revision);
        assert!(hub.send(user, skip).is_err());
    }

    #[test]
    fn new_peer_waits_for_fresh_playback_after_the_previous_peer_disconnects() {
        let hub = PlaybackRegistry::default();
        let user = Uuid::now_v7();
        let phone = hub.register(user, "phone", "Phone").unwrap();
        let web = hub.register(user, "web", "Web").unwrap();
        let mut playback = Playback { track_ids: vec![Uuid::now_v7()], order: vec![0], ..Default::default() };
        hub.report_connected(user, "phone", phone.id, playback.clone()).unwrap();
        let last = hub.snapshot(user).unwrap().playback.unwrap();

        hub.unregister(user, "web", web.id);
        assert!(hub.snapshot(user).unwrap().playback.is_none());
        // An in-flight report can still arrive after the peer leaves.
        hub.report_connected(user, "phone", phone.id, playback.clone()).unwrap();
        let _peer = hub.register(user, "desktop", "Desktop").unwrap();
        assert!(hub.snapshot(user).unwrap().playback.is_none());

        playback.position_seconds = 42.0;
        hub.report_connected(user, "phone", phone.id, playback).unwrap();
        let fresh = hub.snapshot(user).unwrap().playback.unwrap();
        assert!(fresh.queue_revision > last.queue_revision);
        assert_eq!(fresh.state.position_seconds, 42.0);
    }
}
