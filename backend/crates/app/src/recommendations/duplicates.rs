// SPDX-License-Identifier: AGPL-3.0-only

use chrono::Utc;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::{Recommendations, maintenance, sound};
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
        if locked.len() == 1 {
            return Ok(());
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
        // The admin confirmed one recording. Retarget the original offers and events
        // together, leaving ranking inputs, outcomes and attempt IDs as recorded.
        sqlx::query!("UPDATE recommendation_impressions SET track_id = $1 WHERE track_id = ANY($2)", keep, &remove)
            .execute(&mut *tx)
            .await?;
        sqlx::query!("UPDATE playback_events SET track_id = $1 WHERE track_id = ANY($2)", keep, &remove)
            .execute(&mut *tx)
            .await?;
        maintenance::refresh_track_stats(&mut *tx, Some(keep)).await?;
        let (_, leftovers) = edit::delete_track_rows(&mut tx, &remove).await?;
        tx.commit().await?;
        self.listeners.forget_tracks(&remove);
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
    use crate::library::listening;
    use sqlx::PgPool;

    async fn seed(db: &PgPool) -> sqlx::Result<(Uuid, Uuid, Uuid)> {
        let (artist, user, keep, remove) = (Uuid::now_v7(), Uuid::now_v7(), Uuid::now_v7(), Uuid::now_v7());
        sqlx::query("INSERT INTO artists (id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
            .bind(artist)
            .execute(db)
            .await?;
        sqlx::query("INSERT INTO users (id,username,password_hash,created_at) VALUES ($1,'listener','unused',now())")
            .bind(user)
            .execute(db)
            .await?;
        for (track, duration) in [(keep, 42), (remove, 40)] {
            sqlx::query(
                "INSERT INTO tracks (id,title,normalized_title,artist_id,duration_seconds,file_path,
                original_file_name,mime_type,file_size,content_hash,created_at)
                VALUES ($1,'Song','song',$2,$4,$3,$3,'audio/mpeg',1,$3,now())",
            )
            .bind(track)
            .bind(artist)
            .bind(track.to_string())
            .bind(duration)
            .execute(db)
            .await?;
        }
        Ok((user, keep, remove))
    }

    async fn radio_play(db: &PgPool, user: Uuid, track: Uuid) -> sqlx::Result<()> {
        sqlx::query(
            "WITH offer AS (
                INSERT INTO recommendation_impressions
                    (id,request_id,user_id,track_id,source,position,explore,score,features,created_at,
                     radio_mode,radio_client,attempt_id,started_at,measured,outcome,listened_seconds)
                VALUES (gen_random_uuid(),gen_random_uuid(),$1,$2,'radio',2,true,0.75,'{\"version\":7}',now(),
                        'mix','web',gen_random_uuid(),now(),true,1,40)
                RETURNING id,attempt_id
             )
             INSERT INTO playback_events
                (id,user_id,track_id,type,occurred_at,position_seconds,listened_seconds,duration_seconds,
                 session_id,client_event_id,impression_id,attempt_id,segment_id,segment_listened_ms,end_reason)
             SELECT gen_random_uuid(),$1,$2,3,date_trunc('hour',now()),40,40,40,
                    $1,gen_random_uuid(),id,attempt_id,gen_random_uuid(),40000,'completed' FROM offer",
        )
        .bind(user)
        .bind(track)
        .execute(db)
        .await?;
        Ok(())
    }

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn merge_preserves_each_listeners_attempts_and_original_radio_evidence(db: PgPool) -> anyhow::Result<()> {
        let root = tempfile::tempdir()?;
        let storage = Storage::open(root.path())?;
        let reco = Recommendations::new(db.clone());
        let (user, keep, remove) = seed(&db).await?;
        let other = Uuid::now_v7();
        sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES ($1,'other','unused',now())")
            .bind(other)
            .execute(&db)
            .await?;
        // The second listener has two terminal reports with identical counters,
        // session and timestamp, but distinct attempts. No starts are available.
        for (listener, track) in [(user, remove), (other, remove), (other, keep)] {
            radio_play(&db, listener, track).await?;
            sqlx::query("INSERT INTO listening_history VALUES (gen_random_uuid(),$1,$2,now(),40)")
                .bind(listener)
                .bind(track)
                .execute(&db)
                .await?;
        }
        sqlx::query(
            "WITH list AS (
                INSERT INTO playlists(id,user_id,name,is_public,created_at,updated_at)
                VALUES (gen_random_uuid(),$1,'Both',false,now(),now()) RETURNING id
             )
             INSERT INTO playlist_tracks(id,playlist_id,track_id,position)
             SELECT gen_random_uuid(),id,track,position FROM list CROSS JOIN (VALUES ($2::uuid,0),($3::uuid,1)) t(track,position)",
        )
        .bind(other)
        .bind(keep)
        .bind(remove)
        .execute(&db)
        .await?;
        let evidence = || {
            sqlx::query_scalar::<_, serde_json::Value>(
                "SELECT jsonb_agg(jsonb_build_array(to_jsonb(e)-'track_id',to_jsonb(i)-'track_id') ORDER BY e.id)
             FROM playback_events e JOIN recommendation_impressions i
               ON i.id=e.impression_id AND i.attempt_id=e.attempt_id AND i.user_id=e.user_id AND i.track_id=e.track_id",
            )
            .fetch_one(&db)
        };
        let original = evidence().await?;
        assert_eq!(original.as_array().unwrap().len(), 3);
        for (listener, plays) in [(user, 1), (other, 2)] {
            let stats = listening::overview(&db, listener).await?;
            assert_eq!(stats.weeks[0].plays, plays);
            assert_eq!(stats.weeks[0].listened_seconds, i64::from(plays) * 40);
            assert_eq!(reco.listeners.get(&db, listener).await?.tracks[&remove].plays, 1);
        }
        for _ in 0..2 {
            reco.merge_duplicates(&storage, keep, &[remove]).await?;
            assert_eq!(evidence().await?, original);
            assert_eq!(
                sqlx::query_scalar::<_, Uuid>("SELECT track_id FROM playlist_tracks").fetch_all(&db).await?,
                [keep]
            );
            assert_eq!(
                sqlx::query_scalar::<_, Uuid>("SELECT track_id FROM listening_history").fetch_all(&db).await?,
                [keep; 3]
            );
            assert_eq!(sqlx::query_scalar::<_, i32>("SELECT play_count FROM track_stats").fetch_all(&db).await?, [3]);
            for (listener, plays) in [(user, 1), (other, 2)] {
                let stats = listening::overview(&db, listener).await?;
                let week = &stats.weeks[0];
                assert_eq!((week.plays, week.listened_seconds), (plays, i64::from(plays) * 40));
                assert_eq!(week.distinct_tracks, 1);
                assert_eq!(week.top_tracks[0].track.id, keep);
                let profile = reco.listeners.get(&db, listener).await?;
                assert!(!profile.tracks.contains_key(&remove));
                assert_eq!(profile.tracks[&keep].plays, plays);
            }
        }
        Ok(())
    }

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn merge_rolls_back_transfers_when_a_track_cannot_be_deleted(db: PgPool) -> anyhow::Result<()> {
        let root = tempfile::tempdir()?;
        let storage = Storage::open(root.path())?;
        let reco = Recommendations::new(db.clone());
        let (user, keep, remove) = seed(&db).await?;
        radio_play(&db, user, remove).await?;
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
        let linked: (Uuid, Uuid) = sqlx::query_as(
            "SELECT e.track_id,i.track_id FROM playback_events e JOIN recommendation_impressions i ON i.id=e.impression_id",
        ).fetch_one(&db).await?;
        assert_eq!(linked, (remove, remove));
        assert_eq!(sqlx::query_scalar::<_, i64>("SELECT count(*) FROM track_stats").fetch_one(&db).await?, 0);

        sqlx::query("DELETE FROM held_track").execute(&db).await?;
        for _ in 0..2 {
            reco.merge_duplicates(&storage, keep, &[keep, remove, remove]).await?;
            assert_eq!(favorites().await?, [keep]);
            assert_eq!(sqlx::query_scalar::<_, Uuid>("SELECT id FROM tracks").fetch_all(&db).await?, [keep]);
        }
        let missing = Uuid::now_v7();
        let result = edit::delete_tracks(&db, &storage, &[missing, keep, missing, keep]).await?;
        assert_eq!((result.deleted, result.missing), (1, vec![missing]));
        Ok(())
    }
}
