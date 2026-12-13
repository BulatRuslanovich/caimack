// SPDX-License-Identifier: AGPL-3.0-only

use media::mert;
use uuid::Uuid;

use super::*;

async fn seed(db: &PgPool) -> sqlx::Result<[Uuid; 2]> {
    let artist = Uuid::now_v7();
    let ids = [Uuid::now_v7(), Uuid::now_v7()];
    sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
        .bind(artist)
        .execute(db)
        .await?;
    for id in ids {
        sqlx::query(
            "INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,
                                original_file_name,mime_type,file_size,content_hash,created_at)
             VALUES ($1,'Song','song',$2,180,$3,$3,'audio/mpeg',1,$3,now())",
        )
        .bind(id)
        .bind(artist)
        .bind(id.to_string())
        .execute(db)
        .await?;
    }
    sqlx::query(
        "INSERT INTO track_embeddings(track_id,vector,dimension,model_id,strategy,source_hash,succeeded,analyzed_at)
         SELECT id,array_fill(1::real,ARRAY[$1::int]),$1,$2,$3,content_hash,true,now() FROM tracks",
    )
    .bind(mert::DIMENSION as i32)
    .bind(mert::MODEL_ID)
    .bind(mert::windows::STRATEGY)
    .execute(db)
    .await?;
    Ok(ids)
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn edit_committed_after_snapshot_updates_metadata_and_duplicates(db: PgPool) -> anyhow::Result<()> {
    let [id, _] = seed(&db).await?;
    let index = EmbeddingIndex::default();
    let mut last = None;
    let (matches, _) = index.sound.refresh(&db).await?;
    assert_eq!(matches.len(), 1);
    let initial = signature(&db).await?;

    // Keep the writer open until another connection has published the old rows.
    let mut writer = db.begin().await?;
    sqlx::query("UPDATE tracks SET title='Other' WHERE id=$1").bind(id).execute(&mut *writer).await?;
    refresh(&db, &index, &mut last, true).await?;
    assert_eq!(last.as_ref(), Some(&initial));
    let before = index.library();
    let row = before.snapshot.row_of(id).unwrap();
    assert_eq!(before.snapshot.meta(row).song_key, "artist|song");
    assert_eq!(before.snapshot.clones(row).len(), 2);
    assert!(Arc::ptr_eq(&matches, &index.sound.refresh(&db).await?.0));
    writer.commit().await?;

    // No forced reload or new listening activity. The regular check must suffice.
    refresh(&db, &index, &mut last, false).await?;
    let after = index.library();
    assert!(after.generation > before.generation);
    assert_eq!(after.snapshot.meta(row).song_key, "artist|other");
    assert_eq!(after.snapshot.clones(row).len(), 1);
    assert!(index.sound.cached().is_empty());

    let mut writer = db.begin().await?;
    sqlx::query("UPDATE tracks SET title='Song' WHERE id=$1").bind(id).execute(&mut *writer).await?;
    writer.rollback().await?;
    refresh(&db, &index, &mut last, false).await?;
    assert_eq!(index.library().generation, after.generation);

    // Direct duplicate requests also check the revision without an index worker.
    sqlx::query("UPDATE tracks SET title='Song' WHERE id=$1").bind(id).execute(&db).await?;
    assert_eq!(index.sound.refresh(&db).await?.0.len(), 1);
    sqlx::query("UPDATE artists SET name='Renamed'").execute(&db).await?;
    refresh(&db, &index, &mut last, false).await?;
    assert_eq!(index.library().snapshot.meta(row).song_key, "renamed|song");
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn independent_writers_publish_in_commit_order(db: PgPool) -> anyhow::Result<()> {
    let [a, b] = seed(&db).await?;
    let before = signature(&db).await?;
    let mut first = db.begin().await?;
    sqlx::query("UPDATE tracks SET title='First' WHERE id=$1").bind(a).execute(&mut *first).await?;

    let mut second = db.begin().await?;
    sqlx::query("SET LOCAL lock_timeout='2s'").execute(&mut *second).await?;
    sqlx::query("UPDATE tracks SET title='Second' WHERE id=$1").bind(b).execute(&mut *second).await?;
    second.commit().await?;
    let middle = signature(&db).await?;
    first.commit().await?;
    let after = signature(&db).await?;
    assert!(before.revision < middle.revision && middle.revision < after.revision);
    assert!(
        before.recording_revision < middle.recording_revision && middle.recording_revision < after.recording_revision
    );

    sqlx::query("INSERT INTO track_lyrics(track_id,plain,synced,source,updated_at) VALUES ($1,'Text','[]',1,now())")
        .bind(a)
        .execute(&db)
        .await?;
    let lyrics = signature(&db).await?;
    assert!(lyrics.revision > after.revision);
    assert_eq!(lyrics.recording_revision, after.recording_revision);
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn reload_wakes_the_worker_and_restart_needs_no_signal(db: PgPool) -> anyhow::Result<()> {
    let [id, _] = seed(&db).await?;
    for restarting in [false, true] {
        let index = EmbeddingIndex::default();
        let cancel = CancellationToken::new();
        let worker = spawn(db.clone(), index.clone(), cancel.clone());
        let result = tokio::time::timeout(Duration::from_secs(5), async {
            while index.library().generation == 0 {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
            if !restarting {
                sqlx::query("UPDATE tracks SET title='Other' WHERE id=$1").bind(id).execute(&db).await?;
                index.request_reload();
                while index.library().generation == 1 {
                    tokio::time::sleep(Duration::from_millis(10)).await;
                }
                sqlx::query("UPDATE track_embeddings SET vector[1]=0 WHERE track_id=$1").bind(id).execute(&db).await?;
                index.analysis_finished();
                while index.library().generation == 2 {
                    tokio::time::sleep(Duration::from_millis(10)).await;
                }
            }
            Ok::<_, sqlx::Error>(())
        })
        .await;
        cancel.cancel();
        worker.await?;
        result??;
        let library = index.library();
        let row = library.snapshot.row_of(id).unwrap();
        assert_eq!(library.snapshot.meta(row).song_key, "artist|other");
        assert_eq!(library.snapshot.vector(row)[0], 0.0);
    }
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn backfill_completion_only_publishes_changes_to_indexed_tracks(db: PgPool) -> anyhow::Result<()> {
    let [id, other] = seed(&db).await?;
    let index = EmbeddingIndex::default();
    let mut last = None;
    sqlx::query("UPDATE track_embeddings SET succeeded=false WHERE track_id=$1").bind(other).execute(&db).await?;
    refresh(&db, &index, &mut last, false).await?;
    let initial = index.library();
    assert_eq!(initial.snapshot.len(), 1);
    // A failed retry and a CPU pass on a track without a vector have no effect.
    sqlx::query("UPDATE track_embeddings SET analyzed_at=now() WHERE track_id=$1").bind(other).execute(&db).await?;
    sqlx::query(
        "INSERT INTO track_cues(track_id,source_hash,version,succeeded,tempo_bpm,analyzed_at)
                 SELECT id,content_hash,$2,true,120,now() FROM tracks WHERE id=$1",
    )
    .bind(other)
    .bind(media::cues::VERSION)
    .execute(&db)
    .await?;
    refresh(&db, &index, &mut last, false).await?;
    assert!(Arc::ptr_eq(&initial, &index.library()));

    // Updating in place need not advance the largest timestamp.
    sqlx::query("UPDATE track_embeddings SET vector[1]=0 WHERE track_id=$1").bind(id).execute(&db).await?;
    refresh(&db, &index, &mut last, false).await?;
    assert_eq!(index.library().snapshot.vector(0)[0], 0.0);
    assert!(initial.snapshot.vector(0)[0] > 0.0);

    sqlx::query("UPDATE track_embeddings SET succeeded=true WHERE track_id=$1").bind(other).execute(&db).await?;
    refresh(&db, &index, &mut last, false).await?;
    let ready = index.library();
    assert_eq!(ready.snapshot.len(), 2);
    let row = ready.snapshot.row_of(other).unwrap();
    assert_eq!(ready.snapshot.meta(row).tempo_bpm, Some(120.0));
    sqlx::query("UPDATE track_cues SET tempo_bpm=130").execute(&db).await?;
    refresh(&db, &index, &mut last, false).await?;
    let updated = index.library();
    assert_eq!(updated.snapshot.meta(row).tempo_bpm, Some(130.0));
    refresh(&db, &index, &mut last, false).await?;
    assert!(Arc::ptr_eq(&updated, &index.library()));

    sqlx::query("DROP TABLE duplicate_dismissals").execute(&db).await?;
    assert!(refresh(&db, &index, &mut last, true).await.is_err());
    assert!(Arc::ptr_eq(&updated, &index.library()));
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn radio_sections_match_requested_tracks_and_the_held_generation(db: PgPool) -> anyhow::Result<()> {
    let [id, other] = seed(&db).await?;
    sqlx::query("UPDATE track_embeddings SET radio_sections=array_fill(1::real, ARRAY[$1::int])")
        .bind(4 * mert::DIMENSION as i32)
        .execute(&db)
        .await?;
    let snapshot = load(&db).await?;
    let sections = radio_sections(&db, &snapshot, &[id]).await?;
    assert_eq!(sections.len(), 1);
    assert_eq!(sections[&id].len(), 4 * mert::DIMENSION);
    sqlx::query("UPDATE tracks SET content_hash='replacement' WHERE id=$1").bind(id).execute(&db).await?;
    assert!(radio_sections(&db, &snapshot, &[id]).await?.is_empty());
    sqlx::query("UPDATE track_embeddings SET source_hash='replacement' WHERE track_id=$1")
        .bind(id)
        .execute(&db)
        .await?;
    let sections = radio_sections(&db, &snapshot, &[id, other]).await?;
    assert_eq!(sections.len(), 1);
    assert!(sections.contains_key(&other));
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn daily_mix_falls_back_to_catalog_when_no_embeddings_are_available(db: PgPool) -> anyhow::Result<()> {
    use crate::recommendations::{Recommendations, home::MixKind};
    let user = Uuid::now_v7();
    sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES ($1,'listener','unused',now())")
        .bind(user)
        .execute(&db)
        .await?;
    sqlx::raw_sql(
        "INSERT INTO artists(id,name,normalized_name,created_at) VALUES (md5('artist')::uuid,'Artist','artist',now());
         INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,
                            original_file_name,mime_type,file_size,content_hash,created_at)
         SELECT md5(i::text)::uuid,'Song','song',md5('artist')::uuid,180,i||'.mp3',i||'.mp3','audio/mpeg',1,md5(i::text),now()
         FROM generate_series(1,8) i;"
    ).execute(&db).await?;
    let mut recommendations = Recommendations::new(db.clone());
    recommendations.enabled = false;
    assert!(load(&db).await?.is_empty());
    assert_eq!(recommendations.mix(user, MixKind::Daily).await?.tracks.len(), 8);
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn radio_uses_sections_in_the_compute_pool_and_tolerates_missing_data(db: PgPool) -> anyhow::Result<()> {
    use crate::recommendations::{Recommendations, radio::RadioRequestDto};

    let [anchor, other] = seed(&db).await?;
    let user = Uuid::now_v7();
    sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES ($1,'listener','unused',now())")
        .bind(user)
        .execute(&db)
        .await?;
    sqlx::query("UPDATE tracks SET title='Other' WHERE id=$1").bind(other).execute(&db).await?;
    sqlx::query("UPDATE track_embeddings SET radio_sections=array_fill(1::real, ARRAY[$1::int])")
        .bind(2 * mert::DIMENSION as i32)
        .execute(&db)
        .await?;
    let recommendations = Recommendations::new(db.clone());
    recommendations.index.publish(load(&db).await?);
    for expected in [Some(0.5), None] {
        let request = RadioRequestDto { seed_track_id: Some(anchor), limit: Some(1), ..Default::default() };
        let batch = recommendations.radio(user, request).await?;
        assert_eq!(batch.tracks[0].track.id, other);
        let rank: Option<f64> = sqlx::query_scalar(
            "SELECT (features->'values'->>'section_rank')::float8
             FROM recommendation_impressions WHERE user_id=$1 ORDER BY created_at DESC LIMIT 1",
        )
        .bind(user)
        .fetch_one(&db)
        .await?;
        assert_eq!(rank, expected);
        sqlx::query("UPDATE track_embeddings SET radio_sections=NULL").execute(&db).await?;
    }
    Ok(())
}
