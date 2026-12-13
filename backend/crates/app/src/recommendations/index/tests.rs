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
    }
    Ok(())
}
