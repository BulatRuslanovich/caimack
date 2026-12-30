// SPDX-License-Identifier: AGPL-3.0-only

use serde::Serialize;
use sqlx::{PgConnection, PgPool};
use uuid::Uuid;

use crate::{AppResult, storage::Storage};

#[derive(Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Status {
    pub status_version: u8,
    pub server_id: Uuid,
    pub user_id: Uuid,
    pub catalog_revision: String,
    pub state_revision: String,
}

pub async fn status(db: &mut PgConnection, user: Uuid, recommendations: Option<&str>) -> AppResult<Status> {
    // One statement is also a consistent MVCC read outside an export transaction.
    // Use the same day boundary as recommendations::listener::local_day.
    let (server_id, catalog, shared, personal, day): (Uuid, i64, i64, i64, i32) = sqlx::query_as(
        "SELECT id,
            (SELECT COALESCE(sum(changes),0)::bigint FROM sync_revision_counters WHERE scope='catalog'),
            (SELECT COALESCE(sum(changes),0)::bigint FROM sync_revision_counters WHERE scope='public'),
            (SELECT COALESCE(sum(changes),0)::bigint FROM sync_revision_counters WHERE scope=$1::uuid::text),
            (now() AT TIME ZONE COALESCE((SELECT time_zone FROM user_settings WHERE user_id=$1),'UTC'))::date
                - DATE '2000-01-01'
         FROM sync_identity",
    )
    .bind(user)
    .fetch_one(db)
    .await?;
    Ok(Status {
        status_version: 1,
        server_id,
        user_id: user,
        catalog_revision: format!("c1-{catalog}"),
        state_revision: format!("s1-{shared}-{personal}-{day}-{}", recommendations.unwrap_or("off")),
    })
}

pub(super) async fn fingerprint(storage: &Storage, file: &str) -> Option<String> {
    let path = storage.resolve(file).ok()?;
    tokio::task::spawn_blocking(move || crate::storage::hash_file(&path)).await.ok()?.ok().map(|(_, hash)| hash)
}

/// The scanner, never status, handles edits made outside the application.
pub async fn scan_images(db: &PgPool, storage: &Storage) -> AppResult<()> {
    let images: Vec<(String, String, Option<String>)> = sqlx::query_as(
        "SELECT path, audience, fingerprint FROM (
           SELECT cover_path AS path, 'catalog' AS audience FROM albums
           UNION ALL SELECT image_path,'catalog' FROM artists
           UNION ALL SELECT cover_path,CASE WHEN is_public THEN 'public' ELSE user_id::text END FROM playlists
         ) images LEFT JOIN sync_image_index USING(path) WHERE path IS NOT NULL",
    )
    .fetch_all(db)
    .await?;
    for (path, scope, prior) in images {
        let version = fingerprint(storage, &path).await.unwrap_or_default();
        if prior.as_ref() == Some(&version) {
            continue;
        }
        let mut tx = db.begin().await?;
        sqlx::query(
            "INSERT INTO sync_image_index(path,fingerprint) VALUES($1,$2)
                     ON CONFLICT(path) DO UPDATE SET fingerprint=EXCLUDED.fingerprint",
        )
        .bind(path)
        .bind(version)
        .execute(&mut *tx)
        .await?;
        sqlx::query("SELECT bump_sync_revision($1)").bind(scope).execute(&mut *tx).await?;
        tx.commit().await?;
    }
    sqlx::query(
        "DELETE FROM sync_image_index WHERE path NOT IN (
        SELECT cover_path FROM albums WHERE cover_path IS NOT NULL UNION ALL
        SELECT image_path FROM artists WHERE image_path IS NOT NULL UNION ALL
        SELECT cover_path FROM playlists WHERE cover_path IS NOT NULL)",
    )
    .execute(db)
    .await?;
    Ok(())
}
