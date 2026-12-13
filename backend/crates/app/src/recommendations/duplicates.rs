// SPDX-License-Identifier: AGPL-3.0-only

use chrono::Utc;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::{Recommendations, sound};
use crate::catalog::dto::TrackDto;
use crate::catalog::{edit, tracks};
use crate::storage::Storage;
use crate::{AppError, AppResult, json};

#[serde_with::skip_serializing_none]
#[derive(Debug, Serialize)]
pub struct DuplicateGroupDto {
    pub tracks: Vec<TrackDto>,
    #[serde(serialize_with = "json::optional_number")]
    pub similarity: Option<f64>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DuplicateReportDto {
    pub groups: Vec<DuplicateGroupDto>,
    pub compared_tracks: i64,
    pub total_tracks: i64,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DismissDuplicatesRequest {
    pub track_ids: Option<Vec<Uuid>>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MergeDuplicatesRequest {
    pub keep_id: Uuid,
    pub remove_ids: Option<Vec<Uuid>>,
}

impl Recommendations {
    pub async fn duplicates(&self, user: Uuid) -> AppResult<DuplicateReportDto> {
        let (found, changed) = self.index.sound.refresh(&self.db).await?;
        if changed {
            self.index.request_reload();
        }
        let dismissed = sound::dismissed(&self.db).await?;
        let counts = sqlx::query!(
            r#"SELECT (SELECT count(*) FROM tracks) AS "total!",
                      (SELECT count(*) FROM track_fingerprints) AS "compared!""#
        )
        .fetch_one(&self.db)
        .await?;

        let groups = sound::groups(&found, &dismissed);
        let ids: Vec<Uuid> = groups.iter().flat_map(|group| group.tracks.iter().copied()).collect();
        let found = tracks::by_ids(&self.db, user, &ids).await?;

        let groups = groups
            .into_iter()
            .map(|group| DuplicateGroupDto {
                tracks: best_first(group.tracks.iter().filter_map(|id| found.get(id).cloned()).collect()),
                similarity: group.similarity.map(|similarity| (f64::from(similarity) * 1000.0).round() / 1000.0),
            })
            .filter(|group| group.tracks.len() > 1)
            .collect();

        Ok(DuplicateReportDto {
            groups,
            compared_tracks: counts.compared.min(counts.total),
            total_tracks: counts.total,
        })
    }

    pub async fn dismiss_duplicates(&self, track_ids: &[Uuid]) -> AppResult<()> {
        let ids = crate::ids::distinct(track_ids.iter().copied());
        if ids.len() < 2 {
            return Err(AppError::validation("Select at least two tracks."));
        }
        sqlx::query!(
            "INSERT INTO duplicate_dismissals (first_track_id, second_track_id, dismissed_at)
             SELECT LEAST(a.id, b.id), GREATEST(a.id, b.id), $2
             FROM tracks a JOIN tracks b ON a.id < b.id
             WHERE a.id = ANY($1) AND b.id = ANY($1)
             ON CONFLICT DO NOTHING",
            &ids,
            Utc::now()
        )
        .execute(&self.db)
        .await?;
        self.index.request_reload();
        Ok(())
    }

    pub async fn merge_duplicates(&self, storage: &Storage, keep: Uuid, remove: &[Uuid]) -> AppResult<()> {
        let remove = crate::ids::distinct(remove.iter().copied().filter(|id| *id != keep));
        if remove.is_empty() {
            return Err(AppError::validation("Select the tracks to remove."));
        }
        let mut tx = self.db.begin().await?;
        // Serialize overlapping merges before transferring any track references.
        let locked: Vec<Uuid> =
            sqlx::query_scalar("SELECT id FROM tracks WHERE id=$1 OR id=ANY($2) ORDER BY id FOR UPDATE")
                .bind(keep)
                .bind(&remove)
                .fetch_all(&mut *tx)
                .await?;
        if !locked.contains(&keep) {
            return Err(AppError::not_found("Track not found."));
        }

        sqlx::query!(
            "UPDATE playlist_tracks SET track_id = $1
             WHERE id IN (SELECT DISTINCT ON (playlist_id) id FROM playlist_tracks
                          WHERE track_id = ANY($2)
                            AND playlist_id NOT IN (SELECT playlist_id FROM playlist_tracks WHERE track_id = $1)
                          ORDER BY playlist_id, position)",
            keep,
            &remove
        )
        .execute(&mut *tx)
        .await?;
        sqlx::query!(
            "INSERT INTO favorites (user_id, track_id, created_at)
             SELECT user_id, $1, min(created_at) FROM favorites WHERE track_id = ANY($2) GROUP BY user_id
             ON CONFLICT (user_id, track_id) DO NOTHING",
            keep,
            &remove
        )
        .execute(&mut *tx)
        .await?;
        sqlx::query!("UPDATE listening_history SET track_id = $1 WHERE track_id = ANY($2)", keep, &remove)
            .execute(&mut *tx)
            .await?;
        let (_, leftovers) = edit::delete_track_rows(&mut tx, &remove).await?;
        tx.commit().await?;
        self.index.request_reload();
        leftovers.remove(storage).await;
        Ok(())
    }
}

fn best_first(mut tracks: Vec<TrackDto>) -> Vec<TrackDto> {
    const LOSSLESS: [&str; 7] = ["flac", "alac", "wav", "pcm", "aiff", "ape", "wavpack"];
    let lossless =
        |track: &TrackDto| track.codec.as_deref().is_some_and(|c| LOSSLESS.iter().any(|l| l.eq_ignore_ascii_case(c)));
    tracks.sort_by(|a, b| {
        lossless(b)
            .cmp(&lossless(a))
            .then(b.bits_per_sample.unwrap_or(0).cmp(&a.bits_per_sample.unwrap_or(0)))
            .then(b.sample_rate_hz.unwrap_or(0).cmp(&a.sample_rate_hz.unwrap_or(0)))
            .then(b.bitrate_kbps.unwrap_or(0).cmp(&a.bitrate_kbps.unwrap_or(0)))
            .then(a.created_at.cmp(&b.created_at))
    });
    tracks
}

#[cfg(all(test, feature = "integration-tests"))]
mod tests {
    use super::*;
    use sqlx::PgPool;

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn merge_rolls_back_transfers_when_a_track_cannot_be_deleted(db: PgPool) -> anyhow::Result<()> {
        let root = std::env::temp_dir().join(format!("caimack-merge-{}", Uuid::now_v7()));
        let storage = Storage::open(&root)?;
        let reco = Recommendations::new(db.clone());
        let (artist, user, keep, remove) = (Uuid::now_v7(), Uuid::now_v7(), Uuid::now_v7(), Uuid::now_v7());
        sqlx::query("INSERT INTO artists (id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
            .bind(artist)
            .execute(&db)
            .await?;
        sqlx::query("INSERT INTO users (id,username,password_hash,created_at) VALUES ($1,'listener','unused',now())")
            .bind(user)
            .execute(&db)
            .await?;
        for track in [keep, remove] {
            sqlx::query(
                "INSERT INTO tracks (id,title,normalized_title,artist_id,duration_seconds,file_path,
                original_file_name,mime_type,file_size,content_hash,created_at)
                VALUES ($1,'Song','song',$2,10,$3,$3,'audio/mpeg',1,$3,now())",
            )
            .bind(track)
            .bind(artist)
            .bind(track.to_string())
            .execute(&db)
            .await?;
        }
        sqlx::query("INSERT INTO favorites(user_id,track_id,created_at) VALUES ($1,$2,now())")
            .bind(user)
            .bind(remove)
            .execute(&db)
            .await?;
        sqlx::query("CREATE TABLE held_track (id uuid REFERENCES tracks(id))").execute(&db).await?;
        sqlx::query("INSERT INTO held_track VALUES ($1)").bind(remove).execute(&db).await?;

        let favorites = || sqlx::query_scalar::<_, Uuid>("SELECT track_id FROM favorites").fetch_all(&db);
        assert!(reco.merge_duplicates(&storage, keep, &[remove]).await.is_err());
        assert_eq!(favorites().await?, [remove]);

        sqlx::query("DELETE FROM held_track").execute(&db).await?;
        for _ in 0..2 {
            reco.merge_duplicates(&storage, keep, &[keep, remove, remove]).await?;
            assert_eq!(favorites().await?, [keep]);
            assert_eq!(sqlx::query_scalar::<_, Uuid>("SELECT id FROM tracks").fetch_all(&db).await?, [keep]);
        }
        let missing = Uuid::now_v7();
        let result = edit::delete_tracks(&db, &storage, &[missing, keep, missing, keep]).await?;
        assert_eq!((result.deleted, result.missing), (1, vec![missing]));
        std::fs::remove_dir_all(root)?;
        Ok(())
    }
}
