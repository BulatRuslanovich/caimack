// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

use chrono::{DateTime, Utc};
use futures_util::TryStreamExt;
use moka::sync::Cache;
use reco::history::{Listen, Transitions, decay};
use reco::listening::End;
use reco::rules::Rules;
use reco::{Listener, TrackSignal};
use sqlx::PgPool;
use uuid::Uuid;

use crate::AppResult;

pub const EVENT_RETENTION_DAYS: i32 = 180;

const FAVORITE_SCORE: f64 = 1.5;

pub const BROWSED_SOURCES: [&str; 14] = [
    "search",
    "queue",
    "album",
    "artist",
    "playlist",
    "favorites",
    "history",
    "listening",
    "tracks",
    "genre",
    "genres",
    "downloads",
    "mix:new",
    "mix:top",
];

#[derive(Clone)]
pub struct Listeners(Arc<Cache<Uuid, Arc<Listener>>>);

impl Default for Listeners {
    fn default() -> Self {
        Self(Arc::new(Cache::builder().max_capacity(1_000).time_to_live(Duration::from_secs(30)).build()))
    }
}

impl Listeners {
    pub async fn get(&self, db: &PgPool, user: Uuid) -> AppResult<Arc<Listener>> {
        if let Some(cached) = self.0.get(&user) {
            return Ok(cached);
        }
        let listener = Arc::new(load(db, user, Utc::now()).await?);
        self.0.insert(user, Arc::clone(&listener));
        Ok(listener)
    }

    pub fn forget(&self, user: Uuid) {
        self.0.invalidate(&user);
    }

    pub(super) fn forget_tracks(&self, removed: &[Uuid]) {
        for (user, listener) in self.0.iter() {
            if removed.iter().any(|id| listener.tracks.contains_key(id)) {
                self.forget(*user);
            }
        }
    }
}

pub async fn local_day(db: &PgPool, user: Uuid) -> AppResult<i64> {
    let day = sqlx::query_scalar!(
        r#"SELECT ((now() AT TIME ZONE COALESCE((SELECT time_zone FROM user_settings WHERE user_id = $1), 'UTC'))::date
                   - DATE '2000-01-01')::bigint AS "day!""#,
        user
    )
    .fetch_one(db)
    .await?;
    Ok(day)
}

pub async fn load(db: &PgPool, user: Uuid, now: DateTime<Utc>) -> AppResult<Listener> {
    let mut tracks = HashMap::<Uuid, TrackSignal>::new();
    let mut transitions = Transitions::default();
    // Stream only starts, outcomes and explicit choices. The saved favourite
    // state below is authoritative, even after event retention or offline sync.
    {
        let mut rows = sqlx::query!(
            r#"WITH zone AS (
                SELECT COALESCE((SELECT time_zone FROM user_settings WHERE user_id = $1), 'UTC') AS tz
            ), history AS (
                SELECT e.track_id, e.type, e.session_id, e.source, e.occurred_at, e.id, e.duration_seconds,
                       COALESCE(i.listened_seconds,e.listened_seconds) AS listened,
                       e.occurred_at AT TIME ZONE tz AS local_at,
                       $2::timestamptz AT TIME ZONE tz AS local_now
                FROM playback_events e CROSS JOIN zone
                LEFT JOIN recommendation_impressions i ON i.id=e.impression_id
                    AND e.user_id=i.user_id AND e.attempt_id=i.attempt_id AND i.measured
                WHERE e.user_id=$1 AND e.track_id IS NOT NULL AND e.occurred_at <= $2
                    AND e.occurred_at >= $2 - make_interval(days => $3)
                    AND (e.type IN (1,3,4,9,10,11) OR e.end_reason='interrupted')
            )
            SELECT track_id AS "track!", type AS "kind!", session_id AS "session!", source,
                   occurred_at AS "at!", duration_seconds AS "duration!", listened AS "seconds!",
                   (EXTRACT(hour FROM local_at)::int / 6 = EXTRACT(hour FROM local_now)::int / 6
                   AND (EXTRACT(isodow FROM local_at)>5) = (EXTRACT(isodow FROM local_now)>5)) AS "same_period!"
            FROM history ORDER BY occurred_at,id"#,
            user,
            now,
            EVENT_RETENTION_DAYS
        )
        .fetch(db);
        while let Some(row) = rows.try_next().await? {
            let at = row.at.timestamp();
            let signal = tracks.entry(row.track).or_default();
            let source = row.source.as_deref().unwrap_or_default();
            let age = now.timestamp() - at;
            match row.kind {
                1 => signal.last_played = Some(at),
                2 => transitions.interrupt(row.session),
                3 | 4 => {
                    let play = Listen {
                        track: row.track,
                        session: row.session,
                        at,
                        end: if row.kind == 3 { End::Completed } else { End::Skipped },
                        seconds: row.seconds,
                        duration: row.duration,
                        browsed: BROWSED_SOURCES.contains(&source),
                        radio: source.starts_with("radio"),
                        same_period: row.same_period,
                    };
                    let grade = play.record(signal, now.timestamp());
                    transitions.observe(play, grade, now.timestamp());
                }
                9 => signal.score += decay(age),
                10 => signal.score -= 0.3 * decay(age),
                11 => signal.score += 0.3 * decay(age),
                _ => {}
            }
        }
    }

    let favorites =
        sqlx::query_scalar!("SELECT track_id FROM favorites WHERE user_id = $1", user).fetch_all(db).await?;
    for track in favorites {
        let signal = tracks.entry(track).or_default();
        signal.favorite = true;
        signal.score += FAVORITE_SCORE;
    }

    let rules = sqlx::query!(
        "SELECT action, target_id FROM taste_rules WHERE user_id = $1 AND (until IS NULL OR until > $2)",
        user,
        now
    )
    .fetch_all(db)
    .await?;
    let (downranked, blocked): (Vec<_>, Vec<_>) =
        rules.into_iter().partition(|rule| rule.action == super::rules::Action::Downrank as i16);
    let rules =
        Rules::new(blocked.into_iter().map(|rule| rule.target_id), downranked.into_iter().map(|rule| rule.target_id));

    Ok(Listener {
        user,
        now: now.timestamp(),
        day: local_day(db, user).await?,
        tracks,
        rules,
        sequences: transitions.finish(),
    })
}
