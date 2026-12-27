// SPDX-License-Identifier: AGPL-3.0-only

use std::time::Duration;

use sqlx::PgPool;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use super::index::EmbeddingIndex;
use super::listener::EVENT_RETENTION_DAYS;

const STARTUP_DELAY: Duration = Duration::from_secs(60);
const INTERVAL: Duration = Duration::from_secs(6 * 60 * 60);
const RECENT_DAYS: i32 = 30;

pub fn spawn(db: PgPool, index: EmbeddingIndex, cancel: CancellationToken) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        let mut schedule = crate::background::Schedule::new(STARTUP_DELAY, INTERVAL);
        while schedule.wait(&cancel).await {
            match refresh_track_stats(&db, None).await {
                Ok(changed) if changed > 0 => index.request_reload(),
                Ok(_) => {}
                Err(error) => tracing::error!("Refreshing track statistics failed: {error}"),
            }
            if let Err(error) = prune_events(&db).await {
                tracing::error!("Pruning playback events failed: {error}");
            }
            if let Err(error) = super::ranker::train_weekly(&db).await {
                tracing::error!("Training radio models failed: {error}");
            }
            if let Err(error) = super::impressions::prune(&db, EVENT_RETENTION_DAYS).await {
                tracing::error!("Pruning radio impressions failed: {error}");
            }
            if let Err(error) = super::map::prune(&db).await {
                tracing::error!("Pruning obsolete library maps failed: {error}");
            }
            if let Err(error) = crate::auth::journal::prune(&db, EVENT_RETENTION_DAYS).await {
                tracing::error!("Pruning authentication records failed: {error}");
            }
        }
    })
}

pub(super) async fn refresh_track_stats<'e>(db: impl sqlx::PgExecutor<'e>, track: Option<Uuid>) -> sqlx::Result<u64> {
    let done = sqlx::query!(
        "WITH terminals AS (
             SELECT e.track_id, e.type, e.occurred_at, e.duration_seconds,
                    COALESCE(i.listened_seconds, e.listened_seconds) AS listened_seconds
             FROM playback_events e
             LEFT JOIN recommendation_impressions i ON i.id=e.impression_id
                AND i.user_id=e.user_id AND i.attempt_id=e.attempt_id AND i.measured
             WHERE e.track_id IS NOT NULL AND e.type IN (3, 4)
               AND ($2::uuid IS NULL OR e.track_id=$2)
         ), plays AS (
             SELECT track_id, COUNT(*) AS attempts,
                    COUNT(*) FILTER (WHERE duration_seconds > 0 AND listened_seconds >= LEAST(30, GREATEST(1,duration_seconds-1))
                                       AND occurred_at >= now() - make_interval(days => $1)) AS recent,
                    COUNT(*) FILTER (WHERE duration_seconds > 0 AND listened_seconds >= LEAST(30, GREATEST(1,duration_seconds-1))) AS total,
                    COUNT(*) FILTER (WHERE type = 4 AND duration_seconds > 0 AND listened_seconds < 30
                                       AND occurred_at >= now() - make_interval(days => $1)
                                       AND listened_seconds::float8 / NULLIF(duration_seconds,0) < 0.2) AS drops
             FROM terminals
             GROUP BY track_id
         )
         INSERT INTO track_stats (track_id, play_count, popularity_score, skipped_early_count)
         SELECT t.id, COALESCE(p.attempts, 0)::int,
                (COALESCE(p.recent, 0) * 2 + COALESCE(p.total, 0))::float8
                    / (COALESCE(p.recent, 0) * 2 + COALESCE(p.total, 0) + 10),
                COALESCE(p.drops, 0)::int
         FROM tracks t LEFT JOIN plays p ON p.track_id = t.id
         WHERE $2::uuid IS NULL OR t.id = $2
         ON CONFLICT (track_id) DO UPDATE SET
             play_count = EXCLUDED.play_count,
             popularity_score = EXCLUDED.popularity_score,
             skipped_early_count = EXCLUDED.skipped_early_count
         WHERE track_stats.play_count IS DISTINCT FROM EXCLUDED.play_count
            OR track_stats.popularity_score IS DISTINCT FROM EXCLUDED.popularity_score
            OR track_stats.skipped_early_count IS DISTINCT FROM EXCLUDED.skipped_early_count",
        RECENT_DAYS,
        track
    )
    .execute(db)
    .await?;
    tracing::debug!("Refreshed statistics for {} tracks", done.rows_affected());
    Ok(done.rows_affected())
}

async fn prune_events(db: &PgPool) -> sqlx::Result<()> {
    let done = sqlx::query!(
        "DELETE FROM playback_events WHERE occurred_at < now() - make_interval(days => $1)",
        EVENT_RETENTION_DAYS
    )
    .execute(db)
    .await?;
    if done.rows_affected() > 0 {
        tracing::info!("Pruned {} playback events", done.rows_affected());
    }
    Ok(())
}
