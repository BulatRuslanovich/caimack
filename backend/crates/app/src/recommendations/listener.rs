// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

use chrono::{DateTime, Utc};
use moka::sync::Cache;
use reco::listening;
use reco::rules::Rules;
use reco::{Listener, TrackSignal};
use sqlx::PgPool;
use uuid::Uuid;

use crate::AppResult;
use crate::library::history::THRESHOLD_SECONDS;

pub const EVENT_RETENTION_DAYS: i32 = 180;
const HALF_LIFE_DAYS: f64 = 45.0;

const FAVORITE_SCORE: f64 = 1.5;

pub const BROWSED_SOURCES: [&str; 12] = [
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
    let browsed: Vec<String> = BROWSED_SOURCES.iter().map(|&source| source.to_owned()).collect();
    let rows = sqlx::query_as::<_, (Uuid, f64, i32, i32, Option<chrono::DateTime<Utc>>, i32)>(
        r#"WITH events AS (
               SELECT track_id, type, listened_seconds, occurred_at, source,
                      power(0.5, EXTRACT(EPOCH FROM ($2 - occurred_at))::float8 / 86400.0 / $5::float8) AS decay,
                      type = 4 AND listened_seconds < $10
                          AND listened_seconds::float8 / NULLIF(duration_seconds, 0) < $9 AS early,
                      type IN (3, 4) AND listened_seconds::float8 / NULLIF(duration_seconds, 0) >= $7 AS near_complete,
                      type IN (3, 4) AND listened_seconds::float8 / NULLIF(duration_seconds, 0) >= $8 AS mostly,
                      COALESCE(source = ANY($3), false) AS browsed
               FROM playback_events
               WHERE user_id = $1 AND track_id IS NOT NULL AND occurred_at >= $2 - make_interval(days => $6)
           )
           SELECT track_id,
                  SUM(decay * CASE
                      WHEN near_complete THEN 1.0
                      WHEN early AND browsed THEN -0.05
                      WHEN early THEN -0.1
                      WHEN mostly THEN 0.3
                      WHEN type = 6 THEN 0.8
                      WHEN type = 7 THEN 1.5
                      WHEN type = 8 THEN -1.5
                      WHEN type = 9 THEN 1.0
                      WHEN type = 10 THEN -0.3
                      WHEN type = 11 THEN 0.3
                      ELSE 0 END)::float8,
                  (COUNT(*) FILTER (WHERE type IN (3, 4) AND listened_seconds >= $4))::int,
                  (COUNT(*) FILTER (WHERE early AND NOT browsed))::int,
                  MAX(occurred_at) FILTER (WHERE type IN (1, 3, 4)),
                  (COUNT(*) FILTER (WHERE near_complete))::int
           FROM events GROUP BY track_id"#,
    )
    .bind(user)
    .bind(now)
    .bind(&browsed)
    .bind(THRESHOLD_SECONDS)
    .bind(HALF_LIFE_DAYS)
    .bind(EVENT_RETENTION_DAYS)
    .bind(listening::NEAR_COMPLETE)
    .bind(listening::PARTIAL)
    .bind(listening::EARLY)
    .bind(listening::EARLY_SECONDS)
    .fetch_all(db)
    .await?;

    let mut tracks: HashMap<Uuid, TrackSignal> = rows
        .into_iter()
        .map(|(track, score, plays, early_skips, last_played, near_completions)| {
            let signal = TrackSignal {
                score,
                plays,
                early_skips,
                near_completions,
                last_played: last_played.map(|at| at.timestamp()),
            };
            (track, signal)
        })
        .collect();

    let favorites =
        sqlx::query_scalar!("SELECT track_id FROM favorites WHERE user_id = $1", user).fetch_all(db).await?;
    for track in favorites {
        tracks.entry(track).or_default().score += FAVORITE_SCORE;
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

    Ok(Listener { user, now: now.timestamp(), day: local_day(db, user).await?, tracks, rules })
}
