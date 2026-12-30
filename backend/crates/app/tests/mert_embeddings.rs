// SPDX-License-Identifier: AGPL-3.0-only

#![cfg(feature = "integration-tests")]

use app::{recommendations::index, schema};
use media::mert;
use sqlx::{PgPool, migrate::Migrator};
use uuid::Uuid;

#[sqlx::test(migrations = false)]
async fn index_and_offline_export_exclude_previous_models_strategies_dimensions_and_stale_audio(
    db: PgPool,
) -> anyhow::Result<()> {
    Migrator::with_migrations(schema::MIGRATOR.iter().take_while(|m| m.version < 34).cloned().collect())
        .run(&db)
        .await?;
    let artist = Uuid::now_v7();
    sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
        .bind(artist)
        .execute(&db)
        .await?;
    let mut expected = Vec::new();
    let current = mert::windows::STRATEGY;
    let retired = "mert_5240c270_5s_final_mean_v1";
    for (model, strategy, dimension, length, hash, succeeded, eligible) in [
        ("other_model", current, 1024, 1024, "current", true, false),
        (mert::MODEL_ID, "previous_strategy", 1024, 1024, "current", true, false),
        (mert::MODEL_ID, current, 512, 512, "current", true, false),
        (mert::MODEL_ID, current, 1024, 512, "current", true, false),
        (mert::MODEL_ID, current, 1024, 1024, "old_audio", true, false),
        (mert::MODEL_ID, current, 1024, 1024, "current", false, false),
        (mert::MODEL_ID, current, 1024, 1024, "current", true, true),
        (mert::MODEL_ID, retired, 1024, 1024, "current", true, false),
    ] {
        let track = Uuid::now_v7();
        let file = format!("{track}.mp3");
        sqlx::query("INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,mime_type,file_size,content_hash,created_at) VALUES ($1,'Song','song',$2,180,$3,$3,'audio/mpeg',1,$3,now())")
            .bind(track).bind(artist).bind(&file).execute(&db).await?;
        let mut vector = vec![0.0_f32; length];
        vector[0] = 1.0;
        sqlx::query("INSERT INTO track_embeddings(track_id,vector,dimension,model_id,strategy,source_hash,succeeded,analyzed_at) VALUES ($1,$2,$3,$4,$5,$6,$7,now())")
            .bind(track).bind(vector).bind(dimension).bind(model).bind(strategy)
            .bind(if hash == "current" { &file } else { hash }).bind(succeeded)
            .execute(&db).await?;
        if eligible {
            expected.push(track);
        }
    }
    schema::migrate(&db).await?;
    schema::migrate(&db).await?;
    let remaining: i64 = sqlx::query_scalar("SELECT count(*) FROM track_embeddings WHERE strategy = $1")
        .bind(retired)
        .fetch_one(&db)
        .await?;
    assert_eq!(remaining, 0);
    let snapshot = index::load(&db).await?;
    expected.sort_unstable();
    assert_eq!(snapshot.dimension(), mert::DIMENSION);
    let online: Vec<_> = snapshot.metas().iter().map(|meta| meta.track_id).collect();
    assert_eq!(online, expected);

    let export = app::sync::vectors(&db, None).await?.export.unwrap();
    let data: serde_json::Value = serde_json::from_reader(export.file.into_std().await)?;
    let offline: Vec<_> = data["items"].as_array().unwrap().iter().map(|row| row["trackId"].clone()).collect();
    assert_eq!(serde_json::json!(offline), serde_json::json!(online));
    Ok(())
}
