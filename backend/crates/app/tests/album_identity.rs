// SPDX-License-Identifier: AGPL-3.0-only

#![cfg(feature = "integration-tests")]

use app::AppResult;
use app::catalog::tags::{self, TagResolver};
use app::integrations::enrichment::EnrichmentQueue;
use app::storage::Storage;
use app::transcode::TranscodeQueue;
use app::upload::{MAX_AUDIO_BYTES, Uploads};
use sqlx::PgPool;
use uuid::Uuid;

#[sqlx::test(migrations = "../../../db/migrations")]
async fn featured_credit_keeps_the_same_album_even_when_the_combined_name_exists(db: PgPool) -> AppResult<()> {
    let mut conn = db.acquire().await?;
    let mut resolver = TagResolver::default();
    let primary = resolver.resolve_album_artist(&mut conn, "Primary Artist").await?;
    let first = tags::album(&mut conn, "Example Release", primary, Some(2024)).await?;
    resolver.resolve_album_artist(&mut conn, "Primary Artist feat. Guest Artist").await?;
    let performers = vec!["Primary Artist feat. Guest Artist".to_owned()];
    let name =
        tags::album_artist_name(&[], &performers, false).ok_or_else(|| app::AppError::not_found("album artist"))?;
    let credit = resolver.resolve_album_artist(&mut conn, name).await?;
    let second = tags::album(&mut conn, "Example Release", credit, Some(2024)).await?;
    assert_eq!(first, second);
    assert_eq!(performers, ["Primary Artist feat. Guest Artist"]);
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn shared_album_artist_groups_performers_but_keeps_distinct_releases(db: PgPool) -> AppResult<()> {
    let mut conn = db.acquire().await?;
    let mut resolver = TagResolver::default();
    let shared = vec!["Various Artists".to_owned()];
    let mut albums = Vec::new();
    for performer in ["Performer A", "Performer B"] {
        let performers = vec![performer.to_owned()];
        let name = tags::album_artist_name(&shared, &performers, false)
            .ok_or_else(|| app::AppError::not_found("album artist"))?;
        let credit = resolver.resolve_album_artist(&mut conn, name).await?;
        albums.push(tags::album(&mut conn, "Example Compilation", credit, Some(2024)).await?);
    }
    assert_eq!(albums[0], albums[1]);
    let other = resolver.resolve_album_artist(&mut conn, "Different Ensemble").await?;
    assert_ne!(albums[0], tags::album(&mut conn, "Example Compilation", other, Some(2024)).await?);
    let band = resolver.resolve_album_artist(&mut conn, "Example/Ensemble").await?;
    let name: String =
        sqlx::query_scalar("SELECT name FROM artists WHERE id=$1").bind(band).fetch_one(&mut *conn).await?;
    assert_eq!(name, "Example/Ensemble");
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn featured_track_attaches_embedded_cover_to_its_album(db: PgPool) -> anyhow::Result<()> {
    let mut conn = db.acquire().await?;
    let mut resolver = TagResolver::default();
    let combined = resolver.resolve_album_artist(&mut conn, "Artist feat. Guest").await?;
    let legacy = tags::album(&mut conn, "Example Album", combined, None).await?;
    sqlx::query("UPDATE albums SET cover_path = 'covers/legacy.webp' WHERE id = $1").bind(legacy).execute(&db).await?;
    let primary = resolver.resolve_album_artist(&mut conn, "Artist").await?;
    let target = tags::album(&mut conn, "Example Album", primary, None).await?;
    drop(conn);

    let root = std::env::temp_dir().join(format!("caimack-album-import-{}", Uuid::now_v7()));
    let storage = Storage::open(&root)?;
    let audio = root.join("fixture.flac");
    let image = root.join("cover.png");
    let ffmpeg = tokio::process::Command::new(media::ffmpeg::EXECUTABLE)
        .args([
            "-nostdin",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "anullsrc=r=44100:cl=stereo",
            "-f",
            "lavfi",
            "-i",
            "color=c=red:s=32x32",
            "-map",
            "0:a",
            "-t",
            "1",
        ])
        .arg(&audio)
        .args(["-map", "1:v", "-frames:v", "1", "-threads:v", "1"])
        .arg(&image)
        .status()
        .await?;
    anyhow::ensure!(ffmpeg.success(), "could not generate the audio and artwork fixture");
    media::tags::write(
        &audio,
        &media::tags::AudioTags {
            title: "Song".into(),
            artists: vec!["Artist feat. Guest".into()],
            album: Some("Example Album".into()),
            cover: Some(tokio::fs::read(image).await?),
            ..Default::default()
        },
    )?;

    let (transcodes, _transcode_jobs) = TranscodeQueue::new();
    let (enrichment, _enrichment_jobs) = EnrichmentQueue::new();
    let uploads = Uploads { db: db.clone(), storage, transcodes, enrichment, hashes: Default::default() };
    let format = media::formats::FLAC;
    let stored =
        uploads.storage.save_track(tokio::fs::File::open(audio).await?, format.extension, MAX_AUDIO_BYTES).await?;
    let uploaded = uploads.import("fixture.flac", &stored, format, None).await?;
    let attached: (Uuid, String) =
        sqlx::query_as("SELECT a.id, a.cover_path FROM albums a JOIN tracks t ON a.id = t.album_id WHERE t.id = $1")
            .bind(uploaded.id)
            .fetch_one(&db)
            .await?;
    assert_eq!(attached.0, target);
    assert!(uploads.storage.existing(&attached.1).await.is_some());
    let legacy_cover: String =
        sqlx::query_scalar("SELECT cover_path FROM albums WHERE id = $1").bind(legacy).fetch_one(&db).await?;
    assert_eq!(legacy_cover, "covers/legacy.webp");
    tokio::fs::remove_dir_all(root).await?;
    Ok(())
}
