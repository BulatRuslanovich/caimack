// SPDX-License-Identifier: AGPL-3.0-only

use std::{sync::Arc, time::Duration};

use moka::sync::Cache;
use reco::ranker::{self, Example, Model};
use sqlx::{PgPool, types::Json};
use uuid::Uuid;

#[derive(Clone)]
pub(super) struct Models(Cache<Uuid, Option<Arc<Published>>>);

pub(super) struct Published {
    pub revision: i32,
    pub model: Model,
}

impl Default for Models {
    fn default() -> Self {
        Self(Cache::builder().max_capacity(4_096).time_to_live(Duration::from_secs(300)).build())
    }
}

impl Models {
    pub async fn get(&self, db: &PgPool, user: Uuid) -> sqlx::Result<Option<Arc<Published>>> {
        if let Some(cached) = self.0.get(&user) {
            return Ok(cached);
        }
        let row: Option<(i32, serde_json::Value)> = sqlx::query_as(
            "SELECT revision, artifact FROM recommendation_ranker_models
             WHERE user_id=$1 AND feature_version=$2 AND trained_at >= now()-interval '14 days'",
        )
        .bind(user)
        .bind(ranker::VERSION)
        .fetch_optional(db)
        .await?;
        let published = row.and_then(|(revision, artifact)| {
            let model = serde_json::from_value::<Model>(artifact).ok()?;
            model.compatible().then(|| Arc::new(Published { revision, model }))
        });
        self.0.insert(user, published.clone());
        Ok(published)
    }
}

#[derive(sqlx::FromRow)]
struct TrainingRow {
    at: i64,
    session: Uuid,
    inputs: Json<[f64; 8]>,
    reference: f32,
    positive: bool,
}

pub(super) async fn train_weekly(db: &PgPool) -> crate::AppResult<()> {
    let mut guard = db.begin().await?;
    let run: bool = sqlx::query_scalar(
        "SELECT pg_try_advisory_xact_lock(923161702) AND NOT EXISTS
            (SELECT 1 FROM recommendation_ranker_job WHERE completed_at > now()-interval '7 days')",
    )
    .fetch_one(&mut *guard)
    .await?;
    if !run {
        return Ok(());
    }
    let users: Vec<Uuid> = sqlx::query_scalar(
        "SELECT user_id FROM recommendation_impressions WHERE feature_version=$1 AND measured
         AND outcome IN (1,3) AND started_at >= now()-interval '180 days'
         AND radio_mode IS NOT NULL GROUP BY user_id HAVING count(*) >= $2",
    )
    .bind(ranker::VERSION)
    .bind(ranker::MIN_LABELS as i64)
    .fetch_all(&mut *guard)
    .await?;
    for user in users {
        let examples: Vec<TrainingRow> = sqlx::query_as(
            "WITH playback AS (
                SELECT id,started_at,features,reference_score,outcome,measured,feature_version,
                       COALESCE(radio_session_id,request_id) AS device_session
                FROM recommendation_impressions WHERE user_id=$1 AND radio_mode IS NOT NULL
                    AND started_at >= now()-interval '180 days'
            ), boundaries AS (
                SELECT *, lag(started_at) OVER (PARTITION BY device_session ORDER BY started_at,id) AS previous
                FROM playback
            ), episodes AS (
                SELECT *, count(*) FILTER (WHERE previous IS NULL OR started_at-previous >= interval '20 minutes')
                    OVER (PARTITION BY device_session ORDER BY started_at,id) AS episode
                FROM boundaries
            ), grouped AS (
                SELECT *, first_value(id) OVER (PARTITION BY device_session,episode ORDER BY started_at,id) AS session
                FROM episodes
            )
            SELECT EXTRACT(EPOCH FROM started_at)::bigint AS at, session,
                   features->'rankerInputs' AS inputs, reference_score AS reference, outcome=1 AS positive
            FROM grouped WHERE feature_version=$2 AND measured AND outcome IN (1,3)
                AND reference_score IS NOT NULL AND features ? 'rankerInputs' ORDER BY started_at,id",
        )
        .bind(user)
        .bind(ranker::VERSION)
        .fetch_all(&mut *guard)
        .await?;
        let model = tokio::task::spawn_blocking(move || {
            ranker::train(
                examples
                    .into_iter()
                    .map(|row| Example {
                        at: row.at,
                        session: row.session,
                        features: row.inputs.0,
                        reference: f64::from(row.reference),
                        positive: row.positive,
                    })
                    .collect(),
            )
        })
        .await
        .map_err(crate::AppError::internal)?;
        if let Some(model) = model {
            sqlx::query(
                "INSERT INTO recommendation_ranker_models (user_id,feature_version,artifact)
                 VALUES ($1,$2,$3) ON CONFLICT(user_id) DO UPDATE
                 SET feature_version=EXCLUDED.feature_version, revision=EXCLUDED.revision,
                     artifact=EXCLUDED.artifact,trained_at=now()",
            )
            .bind(user)
            .bind(ranker::VERSION)
            .bind(Json(model))
            .execute(&mut *guard)
            .await?;
        }
    }
    sqlx::query("DELETE FROM recommendation_ranker_models WHERE trained_at < now()").execute(&mut *guard).await?;
    sqlx::query(
        "INSERT INTO recommendation_ranker_job (id,completed_at) VALUES (true,now())
         ON CONFLICT(id) DO UPDATE SET completed_at=EXCLUDED.completed_at",
    )
    .execute(&mut *guard)
    .await?;
    guard.commit().await?;
    Ok(())
}

#[cfg(all(test, feature = "integration-tests"))]
mod tests {
    use super::*;

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn weekly_job_publishes_a_model_for_one_profile_and_reuses_the_schedule(db: PgPool) -> anyhow::Result<()> {
        let (user, artist, track, session) = (Uuid::now_v7(), Uuid::now_v7(), Uuid::now_v7(), Uuid::now_v7());
        sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES($1,'model-test','test',now())")
            .bind(user)
            .execute(&db)
            .await?;
        sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES($1,'model','model',now())")
            .bind(artist)
            .execute(&db)
            .await?;
        sqlx::query(
            "INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,
                mime_type,file_size,content_hash,created_at) VALUES($1,'Track','track',$2,200,'model.mp3',
                'model.mp3','audio/mpeg',1,'model-hash',now())",
        )
        .bind(track)
        .bind(artist)
        .execute(&db)
        .await?;
        sqlx::query(
            "INSERT INTO recommendation_impressions
                (id,request_id,user_id,track_id,source,position,explore,score,features,created_at,radio_mode,
                 radio_session_id,feature_version,reference_score,started_at,measured,outcome)
             SELECT gen_random_uuid(),$4,$1,$2,'radio:autoplay',0,false,0.5,
                jsonb_build_object('rankerInputs',jsonb_build_array(0.5,0.5,n%2,0.5,0.0,0.5,0,1)),
                event_time,'autoplay',$4,$3,0.5,event_time,true,CASE WHEN n%2=1 THEN 1 ELSE 3 END
             FROM generate_series(1,2000) n
             CROSS JOIN LATERAL (SELECT now()-interval '100 days'
                + make_interval(days=>n/25, mins=>(n%25)*3) AS event_time) times",
        )
        .bind(user)
        .bind(track)
        .bind(ranker::VERSION)
        .bind(session)
        .execute(&db)
        .await?;
        train_weekly(&db).await?;
        let published = Models::default().get(&db, user).await?.expect("dataset contains a learnable signal");
        assert_eq!(published.revision, 1);
        assert!(published.model.correction(reco::radio::Features { fit: 1.0, ..Default::default() }, 0.5) > 0.05);
        train_weekly(&db).await?;
        let same = Models::default().get(&db, user).await?.expect("weekly job kept the same artifact");
        assert_eq!(same.revision, 1);
        assert!(Models::default().get(&db, Uuid::now_v7()).await?.is_none());
        // Simulate a later weekly run with only 130 remaining labels spread
        // over distinct episodes. The query must not enforce the old 1500 gate.
        sqlx::query("DELETE FROM recommendation_ranker_job").execute(&db).await?;
        sqlx::query(
            "DELETE FROM recommendation_impressions WHERE id IN
            (SELECT id FROM recommendation_impressions ORDER BY started_at OFFSET 130)",
        )
        .execute(&db)
        .await?;
        sqlx::query(
            "WITH times AS (SELECT id, row_number() over(order by started_at) AS n
                     FROM recommendation_impressions)
                     UPDATE recommendation_impressions i SET started_at=now()-interval '40 days'
                        + times.n*interval '4 hours' FROM times WHERE times.id=i.id",
        )
        .execute(&db)
        .await?;
        train_weekly(&db).await?;
        let compact = Models::default().get(&db, user).await?.expect("regularized small model");
        assert_eq!(compact.revision, 2);
        let score = compact.model.correction(reco::radio::Features { fit: 1.0, ..Default::default() }, 0.5);
        assert!(score > 0.0 && score < 0.04);
        Ok(())
    }
}
