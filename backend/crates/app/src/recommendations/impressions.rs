// SPDX-License-Identifier: AGPL-3.0-only

use chrono::{DateTime, Utc};
use reco::listening;
use reco::radio::Features;
use sqlx::{PgConnection, PgPool, Postgres, QueryBuilder};
use uuid::Uuid;

pub const FEATURES_VERSION: i32 = 8;

pub struct ExactShown {
    pub track: Uuid,
    pub explore: bool,
    pub reference_score: f32,
    pub features: Features,
    pub trainable: bool,
}

pub struct RadioContext {
    pub mode: &'static str,
    pub session_id: Option<Uuid>,
}

pub async fn record_exact(
    db: &PgPool,
    user: Uuid,
    context: &RadioContext,
    shown: &[ExactShown],
) -> sqlx::Result<Vec<Uuid>> {
    if shown.is_empty() {
        return Ok(Vec::new());
    }
    let request = Uuid::now_v7();
    let ids: Vec<_> = shown.iter().map(|_| Uuid::now_v7()).collect();
    let mut query = QueryBuilder::<Postgres>::new(
        "INSERT INTO recommendation_impressions
         (id, request_id, user_id, track_id, explore, features, created_at,
          radio_mode, radio_session_id, feature_version, reference_score) ",
    );
    let now = Utc::now();
    query.push_values(shown.iter().zip(&ids), |mut row, (item, id)| {
        let features = serde_json::json!({
            "version": FEATURES_VERSION,
            "values": item.features,
            "rankerInputs": reco::ranker::inputs(item.features),
        });
        row.push_bind(*id)
            .push_bind(request)
            .push_bind(user)
            .push_bind(item.track)
            .push_bind(item.explore)
            .push_bind(features)
            .push_bind(now)
            .push_bind(context.mode)
            .push_bind(context.session_id)
            .push_bind(item.trainable.then_some(reco::ranker::VERSION))
            .push_bind(item.reference_score);
    });
    query.build().execute(db).await?;
    Ok(ids)
}

/// A terminal event can arrive before the corresponding start.
/// The caller owns the transaction and has already locked the offer.
pub async fn update_exact(
    db: &mut PgConnection,
    id: Uuid,
    started: bool,
    attempt: Uuid,
    at: DateTime<Utc>,
) -> sqlx::Result<()> {
    if started {
        sqlx::query(
            "UPDATE recommendation_impressions SET attempt_id=$2, started_at=LEAST(started_at,$3)
             WHERE id=$1 AND (attempt_id IS NULL OR attempt_id=$2)",
        )
        .bind(id)
        .bind(attempt)
        .bind(at)
        .execute(&mut *db)
        .await?;
    }
    // Each renderer reports its own cumulative progress, even when the Connect snapshot is stale.
    sqlx::query(
        "WITH segments AS (
             SELECT p.id, MAX(e.segment_listened_ms) AS segment_ms, MAX(GREATEST(e.listened_seconds,0)) AS listened,
                    MAX(NULLIF(e.duration_seconds,0)) FILTER (WHERE e.type = 1) AS start_duration
             FROM recommendation_impressions p
             JOIN playback_events e ON e.impression_id=p.id AND e.attempt_id=p.attempt_id
             WHERE p.id=$1 AND p.attempt_id=$2 AND p.started_at IS NOT NULL GROUP BY p.id,e.segment_id
         ), attempt AS (
             SELECT id, LEAST(86400,COALESCE(SUM(segment_ms) / 1000, MAX(listened)))::int AS listened,
                    MAX(start_duration) AS start_duration FROM segments GROUP BY id
         ), outcome AS (
             SELECT a.id, a.listened, terminal.type, terminal.end_reason,
                    COALESCE(NULLIF(terminal.duration_seconds,0), a.start_duration) AS duration
             FROM attempt a LEFT JOIN LATERAL (
                 SELECT e.type,e.end_reason,e.duration_seconds FROM playback_events e
                 WHERE e.impression_id=a.id AND e.attempt_id=$2 AND e.end_reason IS NOT NULL
                 ORDER BY e.occurred_at,e.id LIMIT 1
             ) terminal ON true
         )
         UPDATE recommendation_impressions p
         SET listened_seconds=GREATEST(o.listened,0),
             measured=COALESCE(o.duration > 0 AND o.end_reason IN ('completed','skip'),false),
             outcome=CASE
                 WHEN o.end_reason IS NULL THEN NULL
                 WHEN o.duration IS NULL OR o.end_reason NOT IN ('completed','skip') THEN 6
                 WHEN o.listened::float8 / o.duration >= $3 THEN 1
                 WHEN o.listened::float8 / o.duration >= $4 THEN 2
                 WHEN o.type=4 AND o.end_reason='skip' AND o.listened<$5
                     AND o.listened::float8 / o.duration < $6 THEN 3
                 ELSE 6 END
         FROM outcome o WHERE p.id=o.id",
    )
    .bind(id)
    .bind(attempt)
    .bind(listening::NEAR_COMPLETE)
    .bind(listening::PARTIAL)
    .bind(listening::EARLY_SECONDS)
    .bind(listening::EARLY)
    .execute(db)
    .await?;
    Ok(())
}

pub async fn prune(db: &PgPool, days: i32) -> sqlx::Result<()> {
    sqlx::query!("DELETE FROM recommendation_impressions WHERE created_at < now() - make_interval(days => $1)", days)
        .execute(db)
        .await?;
    Ok(())
}
