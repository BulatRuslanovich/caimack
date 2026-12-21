// SPDX-License-Identifier: AGPL-3.0-only

use chrono::{DateTime, Utc};
use reco::listening;
use reco::radio::Features;
use serde::Serialize;
use sqlx::{FromRow, PgConnection, PgPool, Postgres, QueryBuilder};
use uuid::Uuid;

pub const FEATURES_VERSION: i32 = 8;

pub struct ExactShown {
    pub track: Uuid,
    pub explore: bool,
    pub score: f32,
    pub reference_score: f32,
    pub features: Features,
    pub category: &'static str,
    pub trainable: bool,
}

pub struct RadioContext {
    pub mode: &'static str,
    pub client: &'static str,
    pub source: &'static str,
    pub session_id: Option<Uuid>,
    pub policy_version: i32,
    pub model_version: Option<i32>,
    pub details: serde_json::Value,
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
         (id, request_id, user_id, track_id, source, position, explore, score, features, created_at,
          radio_mode, radio_client, radio_session_id, policy_version, model_version, feature_version, context, reference_score) ",
    );
    let now = Utc::now();
    query.push_values(shown.iter().zip(&ids).enumerate(), |mut row, (position, (item, id))| {
        let features = serde_json::json!({
            "version": FEATURES_VERSION,
            "values": item.features,
            "rankerInputs": reco::ranker::inputs(item.features),
        });
        let mut details = context.details.clone();
        details["category"] = item.category.into();
        row.push_bind(*id)
            .push_bind(request)
            .push_bind(user)
            .push_bind(item.track)
            .push_bind(context.source)
            .push_bind(i16::try_from(position).unwrap_or(i16::MAX))
            .push_bind(item.explore)
            .push_bind(item.score)
            .push_bind(features)
            .push_bind(now)
            .push_bind(context.mode)
            .push_bind(context.client)
            .push_bind(context.session_id)
            .push_bind(context.policy_version)
            .push_bind(context.model_version)
            .push_bind(item.trainable.then_some(reco::ranker::VERSION))
            .push_bind(details)
            .push_bind(item.reference_score);
    });
    query.build().execute(db).await?;
    Ok(ids)
}

/// A linked start claims the offer, while a terminal or queue receipt can arrive earlier.
/// The caller owns the transaction and has already locked the offer.
pub async fn update_exact(
    db: &mut PgConnection,
    id: Uuid,
    event_kind: i32,
    attempt: Option<Uuid>,
    at: DateTime<Utc>,
) -> sqlx::Result<()> {
    sqlx::query(
        "UPDATE recommendation_impressions
         SET queued_at = CASE WHEN $2 IN (1,16) THEN LEAST(queued_at,$4) ELSE queued_at END,
             attempt_id = CASE WHEN $2 = 1 THEN COALESCE(attempt_id,$3) ELSE attempt_id END,
             started_at = CASE WHEN $2 = 1 AND (attempt_id IS NULL OR attempt_id = $3)
                               THEN LEAST(started_at,$4) ELSE started_at END
         WHERE id = $1",
    )
    .bind(id)
    .bind(event_kind)
    .bind(attempt)
    .bind(at)
    .execute(&mut *db)
    .await?;

    if attempt.is_none() || event_kind == 16 {
        return Ok(());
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
                 ELSE 6 END,
             resolved_at=CASE WHEN o.end_reason IS NOT NULL THEN now() ELSE NULL END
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

#[derive(Debug, Serialize, FromRow)]
#[serde(rename_all = "camelCase")]
pub struct ExactStatsDto {
    pub mode: String,
    pub client: String,
    pub position: i16,
    pub policy_version: i32,
    pub model_version: Option<i32>,
    pub offered: i64,
    pub queued: i64,
    pub started: i64,
    pub discovery_starts: i64,
    pub measured: i64,
    pub finished: i64,
    pub early_skips: i64,
    pub pending: i64,
    pub unplayed: i64,
    pub listened_seconds: i64,
}

pub async fn exact_stats(db: &PgPool, user: Uuid, since: DateTime<Utc>) -> sqlx::Result<Vec<ExactStatsDto>> {
    sqlx::query_as(
        "SELECT radio_mode AS mode, radio_client AS client, LEAST(position + 1,3)::int2 AS position, policy_version, model_version,
            count(*) AS offered, count(queued_at) AS queued, count(started_at) AS started,
            count(started_at) FILTER (WHERE explore) AS discovery_starts,
            count(*) FILTER (WHERE measured) AS measured, count(*) FILTER (WHERE outcome=1) AS finished,
            count(*) FILTER (WHERE outcome=3) AS early_skips,
            count(*) FILTER (WHERE started_at IS NULL AND created_at > now()-interval '24 hours') AS pending,
            count(*) FILTER (WHERE started_at IS NULL AND queued_at IS NOT NULL AND created_at <= now()-interval '24 hours') AS unplayed,
            COALESCE(sum(listened_seconds),0) AS listened_seconds
         FROM recommendation_impressions
         WHERE user_id=$1 AND created_at >= $2 AND radio_mode IS NOT NULL
         GROUP BY radio_mode, radio_client, LEAST(position + 1,3)::int2, policy_version, model_version ORDER BY 1,3,2,4,5",
    ).bind(user).bind(since).fetch_all(db).await
}

pub async fn prune(db: &PgPool, days: i32) -> sqlx::Result<()> {
    sqlx::query!("DELETE FROM recommendation_impressions WHERE created_at < now() - make_interval(days => $1)", days)
        .execute(db)
        .await?;
    Ok(())
}
