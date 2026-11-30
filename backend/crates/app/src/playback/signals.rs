// SPDX-License-Identifier: AGPL-3.0-only

use std::sync::LazyLock;

use chrono::{DateTime, Duration, Utc};
use regex::Regex;
use serde::{Deserialize, Serialize};
use sqlx::{PgConnection, PgPool, Postgres, QueryBuilder};
use uuid::Uuid;

use crate::AppResult;

const MAX_BACKLOG: Duration = Duration::days(7);
const MAX_SECONDS: i32 = 86_400;
const MAX_EVENTS_PER_REQUEST: usize = 100;
const MAX_SOURCE_LENGTH: usize = 64;

static SOURCE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new("^[A-Za-z0-9:_-]+$").unwrap_or_else(|error| unreachable!("valid pattern: {error}")));

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EventType {
    TrackStarted = 1,
    TrackPlayed = 2,
    TrackCompleted = 3,
    TrackSkipped = 4,
    TrackReplayed = 6,
    TrackLiked = 7,
    TrackUnliked = 8,
    TrackAddedToPlaylist = 9,
    TrackRemovedFromPlaylist = 10,
    TrackAddedToQueue = 11,
    ArtistOpened = 12,
    AlbumOpened = 13,

    ShelfShown = 15,
    RadioQueueAccepted = 16,
}

impl EventType {
    const ALL: [Self; 14] = [
        Self::TrackStarted,
        Self::TrackPlayed,
        Self::TrackCompleted,
        Self::TrackSkipped,
        Self::TrackReplayed,
        Self::TrackLiked,
        Self::TrackUnliked,
        Self::TrackAddedToPlaylist,
        Self::TrackRemovedFromPlaylist,
        Self::TrackAddedToQueue,
        Self::ArtistOpened,
        Self::AlbumOpened,
        Self::ShelfShown,
        Self::RadioQueueAccepted,
    ];

    fn name(self) -> &'static str {
        match self {
            Self::TrackStarted => "trackstarted",
            Self::TrackPlayed => "trackplayed",
            Self::TrackCompleted => "trackcompleted",
            Self::TrackSkipped => "trackskipped",
            Self::TrackReplayed => "trackreplayed",
            Self::TrackLiked => "trackliked",
            Self::TrackUnliked => "trackunliked",
            Self::TrackAddedToPlaylist => "trackaddedtoplaylist",
            Self::TrackRemovedFromPlaylist => "trackremovedfromplaylist",
            Self::TrackAddedToQueue => "trackaddedtoqueue",
            Self::ArtistOpened => "artistopened",
            Self::AlbumOpened => "albumopened",
            Self::ShelfShown => "shelfshown",
            Self::RadioQueueAccepted => "radioqueueaccepted",
        }
    }

    pub fn parse(value: &str) -> Option<Self> {
        let value = value.trim();
        if let Ok(number) = value.parse::<i32>() {
            return Self::ALL.into_iter().find(|kind| *kind as i32 == number);
        }
        let lower = value.to_ascii_lowercase();
        Self::ALL.into_iter().find(|kind| kind.name() == lower)
    }

    pub fn about_track(self) -> bool {
        !matches!(self, Self::ArtistOpened | Self::AlbumOpened | Self::ShelfShown)
    }
}

pub fn normalize_source(source: Option<&str>) -> Option<String> {
    let trimmed = source?.trim();
    (!trimmed.is_empty() && trimmed.chars().count() <= MAX_SOURCE_LENGTH && SOURCE.is_match(trimmed))
        .then(|| trimmed.to_owned())
}

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PlaybackEventRequest {
    #[serde(rename = "type")]
    pub kind: Option<String>,
    pub track_id: Option<Uuid>,
    pub entity_id: Option<Uuid>,
    pub occurred_at: Option<DateTime<Utc>>,
    pub position_seconds: Option<i32>,
    pub listened_seconds: Option<i32>,
    pub duration_seconds: Option<i32>,
    pub session_id: Option<Uuid>,
    pub source: Option<String>,
    pub event_id: Option<Uuid>,
    pub impression_id: Option<Uuid>,
    pub attempt_id: Option<Uuid>,
    pub segment_id: Option<Uuid>,
    pub segment_listened_ms: Option<i32>,
    pub end_reason: Option<String>,
}

#[derive(Debug, Deserialize)]
pub struct RecordEventsRequest {
    pub events: Option<Vec<PlaybackEventRequest>>,
}

#[derive(Debug, Serialize, PartialEq, Eq)]
pub struct RecordEventsResult {
    pub accepted: usize,
    pub rejected: usize,
}

struct Event {
    kind: EventType,
    track_id: Option<Uuid>,
    entity_id: Option<Uuid>,
    occurred_at: DateTime<Utc>,
    position: i32,
    listened: i32,
    duration: i32,
    session_id: Uuid,
    source: Option<String>,
    event_id: Option<Uuid>,
    impression_id: Option<Uuid>,
    attempt_id: Option<Uuid>,
    segment: Option<(Uuid, i32)>,
    end_reason: Option<&'static str>,
}

fn clamp_seconds(value: Option<i32>) -> i32 {
    value.filter(|&v| v >= 0).map_or(0, |v| v.min(MAX_SECONDS))
}

fn validate(item: PlaybackEventRequest, now: DateTime<Utc>) -> Option<Event> {
    let kind = EventType::parse(item.kind.as_deref()?)?;
    let source = normalize_source(item.source.as_deref());
    let needs_track = kind.about_track();
    if (needs_track && item.track_id.is_none())
        || (kind == EventType::ShelfShown && source.is_none())
        || (matches!(kind, EventType::ArtistOpened | EventType::AlbumOpened) && item.entity_id.is_none())
    {
        return None;
    }

    let floor = now - MAX_BACKLOG;
    let at = item.occurred_at.unwrap_or(now);
    Some(event(item, kind, source, at.clamp(floor, now)))
}

fn event(item: PlaybackEventRequest, kind: EventType, source: Option<String>, at: DateTime<Utc>) -> Event {
    let end_reason = match (kind, item.end_reason.as_deref()) {
        (EventType::TrackCompleted, Some("completed")) => Some("completed"),
        (EventType::TrackSkipped, Some("skip")) => Some("skip"),
        (EventType::TrackPlayed, Some("interrupted")) => Some("interrupted"),
        _ => None,
    };
    Event {
        kind,
        track_id: if kind.about_track() { item.track_id } else { None },
        entity_id: item.entity_id,
        occurred_at: at,
        position: clamp_seconds(item.position_seconds),
        listened: clamp_seconds(item.listened_seconds),
        duration: clamp_seconds(item.duration_seconds),
        session_id: item.session_id.unwrap_or(Uuid::nil()),
        source,
        event_id: item.event_id.filter(|id| !id.is_nil()),
        impression_id: item.impression_id,
        attempt_id: item.attempt_id.filter(|id| !id.is_nil()),
        segment: item
            .segment_id
            .filter(|id| !id.is_nil())
            .zip(item.segment_listened_ms.map(|ms| ms.clamp(0, MAX_SECONDS * 1_000))),
        end_reason,
    }
}

pub(crate) async fn record_synced(
    db: &mut PgConnection,
    user: Uuid,
    item: PlaybackEventRequest,
    at: DateTime<Utc>,
) -> AppResult<()> {
    let now = Utc::now();
    let mut event = validate(item, now).ok_or_else(|| crate::AppError::validation("Invalid offline action."))?;
    event.occurred_at = at;
    if let Some(track) = event.track_id {
        let present: bool = sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM tracks WHERE id=$1)")
            .bind(track)
            .fetch_one(&mut *db)
            .await?;
        if !present {
            return Ok(());
        }
    }
    write_event(db, user, event).await?;
    Ok(())
}

async fn write_event(db: &mut PgConnection, user: Uuid, event: Event) -> sqlx::Result<()> {
    let valid_kind = match event.kind {
        EventType::RadioQueueAccepted => true,
        EventType::TrackStarted | EventType::TrackPlayed | EventType::TrackCompleted | EventType::TrackSkipped => {
            event.attempt_id.is_some()
        }
        _ => false,
    };
    let impression = match event.impression_id.filter(|_| valid_kind && event.event_id.is_some()) {
        Some(impression) => {
            sqlx::query_scalar::<_, Uuid>(
                "SELECT id FROM recommendation_impressions WHERE id=$1 AND user_id=$2 AND track_id=$3
             AND radio_mode IS NOT NULL FOR UPDATE",
            )
            .bind(impression)
            .bind(user)
            .bind(event.track_id)
            .fetch_optional(&mut *db)
            .await?
        }
        None => None,
    };
    if event.kind == EventType::RadioQueueAccepted && impression.is_none() {
        return Ok(());
    }
    let segment = event.segment.filter(|_| impression.is_some() && event.attempt_id.is_some());
    let inserted = sqlx::query(
        "INSERT INTO playback_events (id,user_id,track_id,entity_id,type,occurred_at,position_seconds,
          listened_seconds,duration_seconds,session_id,source,client_event_id,impression_id,attempt_id,end_reason,
          segment_id,segment_listened_ms)
         VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15,$16,$17)
         ON CONFLICT (user_id,client_event_id) WHERE client_event_id IS NOT NULL DO NOTHING",
    )
    .bind(Uuid::now_v7())
    .bind(user)
    .bind(event.track_id)
    .bind(event.entity_id)
    .bind(event.kind as i32)
    .bind(event.occurred_at)
    .bind(event.position)
    .bind(event.listened)
    .bind(event.duration)
    .bind(event.session_id)
    .bind(event.source)
    .bind(event.event_id)
    .bind(impression)
    .bind(event.attempt_id)
    .bind(event.end_reason)
    .bind(segment.map(|(id, _)| id))
    .bind(segment.map(|(_, ms)| ms))
    .execute(&mut *db)
    .await?
    .rows_affected();
    if let Some(impression) = impression.filter(|_| inserted > 0) {
        crate::recommendations::impressions::update_exact(
            db,
            impression,
            event.kind as i32,
            event.attempt_id,
            event.occurred_at,
        )
        .await?;
    }
    Ok(())
}

pub async fn record(db: &PgPool, user: Uuid, request: RecordEventsRequest) -> AppResult<RecordEventsResult> {
    let reported = request.events.unwrap_or_default();
    if reported.is_empty() {
        return Ok(RecordEventsResult { accepted: 0, rejected: 0 });
    }
    let total = reported.len();
    let now = Utc::now();

    let created: Vec<Event> =
        reported.into_iter().take(MAX_EVENTS_PER_REQUEST).filter_map(|item| validate(item, now)).collect();
    let referenced: Vec<Uuid> = created.iter().filter_map(|event| event.track_id).collect();
    let existing: std::collections::HashSet<Uuid> = if referenced.is_empty() {
        std::collections::HashSet::new()
    } else {
        sqlx::query_scalar!("SELECT id FROM tracks WHERE id = ANY($1)", &referenced)
            .fetch_all(db)
            .await?
            .into_iter()
            .collect()
    };
    let accepted: Vec<Event> =
        created.into_iter().filter(|event| event.track_id.is_none_or(|id| existing.contains(&id))).collect();

    let count = accepted.len();
    if count > 0 {
        let mut tx = db.begin().await?;
        if accepted.iter().any(|event| event.event_id.is_some()) {
            sqlx::query("SELECT pg_advisory_xact_lock(hashtextextended($1, 6))")
                .bind(user.to_string())
                .execute(&mut *tx)
                .await?;
        }
        let (exact, general): (Vec<_>, Vec<_>) = accepted
            .into_iter()
            .partition(|event| event.impression_id.is_some() || event.kind == EventType::RadioQueueAccepted);
        if !general.is_empty() {
            let mut query = QueryBuilder::<Postgres>::new(
                "INSERT INTO playback_events (id,user_id,track_id,entity_id,type,occurred_at,position_seconds,
                 listened_seconds,duration_seconds,session_id,source,client_event_id,attempt_id,end_reason) ",
            );
            query.push_values(general, |mut row, event| {
                row.push_bind(Uuid::now_v7())
                    .push_bind(user)
                    .push_bind(event.track_id)
                    .push_bind(event.entity_id)
                    .push_bind(event.kind as i32)
                    .push_bind(event.occurred_at)
                    .push_bind(event.position)
                    .push_bind(event.listened)
                    .push_bind(event.duration)
                    .push_bind(event.session_id)
                    .push_bind(event.source)
                    .push_bind(event.event_id)
                    .push_bind(event.attempt_id)
                    .push_bind(event.end_reason);
            });
            query.push(" ON CONFLICT (user_id,client_event_id) WHERE client_event_id IS NOT NULL DO NOTHING");
            query.build().execute(&mut *tx).await?;
        }
        for event in exact {
            write_event(&mut tx, user, event).await?;
        }
        tx.commit().await?;
    }

    let rejected = total - count;
    if rejected > 0 {
        tracing::debug!("Discarded {rejected} of {total} reported events");
    }
    Ok(RecordEventsResult { accepted: count, rejected })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn event_types_parse_by_name_or_number() {
        assert_eq!(
            [
                EventType::parse("trackCompleted"),
                EventType::parse("3"),
                EventType::parse("5"),
                EventType::parse("Unknown")
            ],
            [Some(EventType::TrackCompleted), Some(EventType::TrackCompleted), None, None]
        );
    }

    #[test]
    fn sources_are_restricted_to_keys() {
        assert_eq!(
            [normalize_source(Some(" home:forYou ")), normalize_source(Some("bad source")), normalize_source(Some(""))],
            [Some("home:forYou".to_owned()), None, None]
        );
    }

    #[test]
    fn old_events_are_clamped_to_a_week() {
        let now = Utc::now();
        let item = PlaybackEventRequest {
            kind: Some("TrackPlayed".to_owned()),
            track_id: Some(Uuid::nil()),
            entity_id: None,
            occurred_at: Some(now - Duration::days(30)),
            position_seconds: Some(-5),
            listened_seconds: Some(100_000),
            duration_seconds: None,
            session_id: None,
            source: None,
            ..PlaybackEventRequest::default()
        };
        let event = validate(item, now).unwrap();
        assert_eq!((event.occurred_at, event.position, event.listened), (now - MAX_BACKLOG, 0, MAX_SECONDS));
    }
}
