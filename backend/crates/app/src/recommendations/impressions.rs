// SPDX-License-Identifier: AGPL-3.0-only

use chrono::{DateTime, Utc};
use reco::listening;
use reco::radio::Features;
use serde::Serialize;
use sqlx::PgPool;
use uuid::Uuid;

pub const FEATURES_VERSION: i32 = 7;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Outcome {
    Finished = 1,
    Partial = 2,
    EarlySkip = 3,
    Superseded = 4,
    Abandoned = 5,
    Unrated = 6,
}

pub struct Shown {
    pub track: Uuid,
    pub explore: bool,
    pub score: f32,
    pub features: Features,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ImpressionStatsDto {
    pub explore: bool,
    pub shown: i64,
    pub finished: i64,
    pub partial: i64,
    pub early_skips: i64,
    pub unrated: i64,
    pub unplayed: i64,
    pub pending: i64,
}

pub async fn record(db: &PgPool, user: Uuid, source: &str, shown: &[Shown]) -> sqlx::Result<()> {
    let request = Uuid::now_v7();
    let now: DateTime<Utc> = Utc::now();
    let mut tx = db.begin().await?;
    for (position, item) in shown.iter().enumerate() {
        let features = serde_json::json!({ "version": FEATURES_VERSION, "values": item.features });
        sqlx::query!(
            "INSERT INTO recommendation_impressions (id, request_id, user_id, track_id, source, position, explore, score,
                                                     features, created_at)
             VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10)",
            Uuid::now_v7(),
            request,
            user,
            item.track,
            source,
            i16::try_from(position).unwrap_or(i16::MAX),
            item.explore,
            item.score,
            features,
            now
        )
        .execute(&mut *tx)
        .await?;
    }
    tx.commit().await
}

/// Match each radio start to the latest offer for its track and grade its own playback attempt.
pub async fn resolve(db: &PgPool, user: Option<Uuid>) -> sqlx::Result<u64> {
    let done = sqlx::query!(
        r#"WITH resolved AS MATERIALIZED (
               SELECT p.id,
                      CASE
                          WHEN s.id IS NULL AND p.created_at > now() - interval '6 hours' THEN NULL
                          WHEN s.id IS NULL THEN $2::int2
                          WHEN t.fraction >= $7 THEN $3::int2
                          WHEN t.fraction >= $8 THEN $4::int2
                          WHEN t.type = 4 AND t.listened_seconds < $1 AND t.fraction < $9 THEN $5::int2
                          WHEN t.type IS NOT NULL OR s.occurred_at <= now() - interval '6 hours' THEN $6::int2
                      END AS outcome
               FROM recommendation_impressions p
               LEFT JOIN LATERAL (
                   SELECT e.id, e.occurred_at, e.session_id, e.duration_seconds
                   FROM playback_events e
                   WHERE e.user_id = p.user_id AND e.track_id = p.track_id AND e.type = 1
                     AND (e.source = 'radio' OR e.source LIKE 'radio:%')
                     AND e.occurred_at >= p.created_at
                     AND e.occurred_at < p.created_at + interval '6 hours'
                     AND NOT EXISTS (
                         SELECT 1 FROM recommendation_impressions newer
                         WHERE newer.user_id = p.user_id AND newer.track_id = p.track_id
                           AND (newer.created_at, newer.id) > (p.created_at, p.id)
                           AND newer.created_at <= e.occurred_at
                     )
                   ORDER BY e.occurred_at, e.id LIMIT 1
               ) s ON true
               LEFT JOIN LATERAL (
                   SELECT e.type, e.listened_seconds,
                          CASE WHEN e.listened_seconds >= 0 AND duration.seconds > 0
                               THEN e.listened_seconds::float8 / duration.seconds END AS fraction
                   FROM playback_events e
                   CROSS JOIN LATERAL (SELECT COALESCE(NULLIF(e.duration_seconds, 0), s.duration_seconds) AS seconds) duration
                   WHERE e.user_id = p.user_id AND e.track_id = p.track_id AND e.session_id = s.session_id
                     AND e.type IN (3, 4) AND (e.occurred_at, e.id) > (s.occurred_at, s.id)
                     AND e.occurred_at < s.occurred_at + interval '1 day'
                     AND NOT EXISTS (
                         SELECT 1 FROM playback_events next
                         WHERE next.user_id = p.user_id AND next.session_id = s.session_id AND next.type = 1
                           AND next.occurred_at BETWEEN s.occurred_at AND e.occurred_at
                           AND (next.occurred_at, next.id) > (s.occurred_at, s.id)
                           AND (next.occurred_at, next.id) < (e.occurred_at, e.id)
                     )
                   ORDER BY e.occurred_at, e.id LIMIT 1
               ) t ON s.id IS NOT NULL
               WHERE p.outcome IS NULL AND ($10::uuid IS NULL OR p.user_id = $10)
           )
           UPDATE recommendation_impressions i SET outcome = r.outcome, resolved_at = now()
           FROM resolved r
           WHERE i.id = r.id AND i.outcome IS NULL AND r.outcome IS NOT NULL"#,
        listening::EARLY_SECONDS,
        Outcome::Abandoned as i16,
        Outcome::Finished as i16,
        Outcome::Partial as i16,
        Outcome::EarlySkip as i16,
        Outcome::Unrated as i16,
        listening::NEAR_COMPLETE,
        listening::PARTIAL,
        listening::EARLY,
        user
    )
    .execute(db)
    .await?;
    Ok(done.rows_affected())
}

pub async fn stats(db: &PgPool, user: Uuid, since: DateTime<Utc>) -> sqlx::Result<Vec<ImpressionStatsDto>> {
    let rows = sqlx::query!(
        r#"SELECT explore,
                  count(*) AS "shown!",
                  count(*) FILTER (WHERE outcome = $3) AS "finished!",
                  count(*) FILTER (WHERE outcome = $4) AS "partial!",
                  count(*) FILTER (WHERE outcome = $5) AS "early_skips!",
                  count(*) FILTER (WHERE outcome = $8) AS "unrated!",
                  count(*) FILTER (WHERE outcome IN ($6, $7)) AS "unplayed!",
                  count(*) FILTER (WHERE outcome IS NULL) AS "pending!"
           FROM recommendation_impressions
           WHERE user_id = $1 AND created_at >= $2
           GROUP BY explore ORDER BY explore"#,
        user,
        since,
        Outcome::Finished as i16,
        Outcome::Partial as i16,
        Outcome::EarlySkip as i16,
        Outcome::Superseded as i16,
        Outcome::Abandoned as i16,
        Outcome::Unrated as i16
    )
    .fetch_all(db)
    .await?;
    Ok(rows
        .into_iter()
        .map(|row| ImpressionStatsDto {
            explore: row.explore,
            shown: row.shown,
            finished: row.finished,
            partial: row.partial,
            early_skips: row.early_skips,
            unrated: row.unrated,
            unplayed: row.unplayed,
            pending: row.pending,
        })
        .collect())
}

pub async fn prune(db: &PgPool, days: i32) -> sqlx::Result<()> {
    sqlx::query!("DELETE FROM recommendation_impressions WHERE created_at < now() - make_interval(days => $1)", days)
        .execute(db)
        .await?;
    Ok(())
}
