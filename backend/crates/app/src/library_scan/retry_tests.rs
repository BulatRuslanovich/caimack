// SPDX-License-Identifier: AGPL-3.0-only

use std::fs;

use super::tests::{folder, tone, uploads};
use super::*;
use crate::catalog::tracks;
use crate::library::settings::AudioQuality;
use crate::streaming;

fn setup(db: &PgPool) -> anyhow::Result<(LibraryScanner, PathBuf, PathBuf)> {
    let root = folder();
    let storage = Storage::open(&root)?;
    let library = root.join("library");
    fs::create_dir(&library)?;
    let scanner = LibraryScanner::new(db.clone(), storage.clone(), uploads(db, &storage));
    Ok((scanner, root, library))
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn failed_import_retries_without_a_timestamp_change(db: PgPool) -> anyhow::Result<()> {
    let (scanner, root, library) = setup(&db)?;
    let cancel = CancellationToken::new();
    let path = library.join("song.flac");
    let audio = tone(&path, 440, "One")?;
    fs::write(&path, vec![0; audio.len()])?;
    let modified = fs::metadata(&path)?.modified()?;
    scanner.run(&library, &cancel, ScanTrigger::Automatic).await?;
    let (status, retry): (i16, DateTime<Utc>) =
        sqlx::query_as("SELECT status,next_attempt_at FROM library_files").fetch_one(&db).await?;
    assert_eq!(status, Status::Failed as i16);
    assert!(retry > Utc::now());

    fs::write(&path, audio)?;
    fs::File::options().write(true).open(&path)?.set_modified(modified)?;
    scanner.run(&library, &cancel, ScanTrigger::Automatic).await?;
    assert_eq!(sqlx::query_scalar::<_, i64>("SELECT count(*) FROM tracks").fetch_one(&db).await?, 0);
    scanner.run(&library, &cancel, ScanTrigger::Manual).await?;
    let (id, status, cleared): (Uuid, i16, bool) =
        sqlx::query_as("SELECT track_id,status,next_attempt_at IS NULL AND problem IS NULL FROM library_files")
            .fetch_one(&db)
            .await?;
    assert_eq!((status, cleared), (Status::Linked as i16, true));

    // An intentional removal must stay removed even after a manual scan.
    edit::delete_track(&db, &scanner.storage, id).await?;
    scanner.run(&library, &cancel, ScanTrigger::Manual).await?;
    assert_eq!(
        sqlx::query_scalar::<_, i16>("SELECT status FROM library_files").fetch_one(&db).await?,
        Status::Removed as i16
    );
    assert!(path.exists());
    fs::remove_dir_all(root)?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn changed_audio_refreshes_technical_fields_after_retry_and_preserves_edits(db: PgPool) -> anyhow::Result<()> {
    let (scanner, root, library) = setup(&db)?;
    let cancel = CancellationToken::new();
    let path = library.join("song.flac");
    tone(&path, 440, "One")?;
    scanner.run(&library, &cancel, ScanTrigger::Automatic).await?;
    let id: Uuid = sqlx::query_scalar("UPDATE tracks SET title='Edited',media_cache_hash='old' RETURNING id")
        .fetch_one(&db)
        .await?;
    let status = std::process::Command::new("ffmpeg")
        .args([
            "-nostdin",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=880:duration=3:sample_rate=48000",
            "-y",
        ])
        .arg(&path)
        .status()?;
    anyhow::ensure!(status.success());
    let bytes = fs::read(&path)?;
    fs::write(&path, vec![0; bytes.len()])?;
    let modified = fs::metadata(&path)?.modified()?;
    scanner.run(&library, &cancel, ScanTrigger::Automatic).await?;
    assert!(matches!(streaming::open_track(&db, &scanner.storage, id).await, Err(AppError::NotFound(_))));
    fs::write(&path, &bytes)?;
    fs::File::options().write(true).open(&path)?.set_modified(modified)?;
    sqlx::query("UPDATE library_files SET next_attempt_at=now()").execute(&db).await?;
    scanner.run(&library, &cancel, ScanTrigger::Automatic).await?;

    let dto = tracks::get(&db, Uuid::nil(), id).await?;
    let metadata = media::tags::read(&path).unwrap();
    assert_eq!(dto.title, "Edited");
    assert_eq!(dto.duration_seconds, 3);
    assert_eq!(dto.codec, metadata.codec.map(String::from));
    assert_eq!(dto.sample_rate_hz, Some(48000));
    assert_eq!(dto.bitrate_kbps, metadata.bitrate_kbps);
    assert_eq!(dto.bits_per_sample, metadata.bits_per_sample);
    let (hash, size): (String, i64) = sqlx::query_as(
        "SELECT t.content_hash,t.file_size FROM tracks t JOIN library_files f ON t.id=f.track_id
         WHERE t.id=$1 AND f.status=1 AND f.problem IS NULL AND f.next_attempt_at IS NULL
           AND t.content_hash=f.content_hash AND t.file_size=f.size_bytes AND t.media_cache_hash IS NULL",
    )
    .bind(id)
    .fetch_one(&db)
    .await?;
    assert_eq!((size, hash.clone()), storage::hash_file(&path)?);
    let mut stream = streaming::open_track(&db, &scanner.storage, id).await?;
    assert_eq!(stream.etag, format!("\"{hash}\""));
    let mut received = Vec::new();
    tokio::io::AsyncReadExt::read_to_end(&mut stream.source.file, &mut received).await?;
    assert!(received == bytes);
    fs::remove_dir_all(root)?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn conflicting_change_blocks_audio_until_the_original_is_restored(db: PgPool) -> anyhow::Result<()> {
    let (scanner, root, library) = setup(&db)?;
    let cancel = CancellationToken::new();
    let a = library.join("a.flac");
    let original = tone(&a, 440, "One")?;
    let other = tone(&library.join("b.flac"), 880, "Two")?;
    scanner.run(&library, &cancel, ScanTrigger::Automatic).await?;
    let (id, hash): (Uuid, String) =
        sqlx::query_as("SELECT id,content_hash FROM tracks WHERE file_path='library/a.flac'").fetch_one(&db).await?;
    let variant = scanner.storage.hls_variant_dir(&hash, AudioQuality::Low)?;
    fs::create_dir_all(&variant)?;
    fs::write(variant.join(media::ffmpeg::HLS_MEDIA), b"cached")?;
    let asset = || {
        streaming::hls_asset(
            &db,
            &scanner.storage,
            &scanner.uploads.hashes,
            id,
            AudioQuality::Low,
            media::ffmpeg::HLS_MEDIA,
            &hash,
        )
    };
    asset().await?;

    fs::write(&a, other)?;
    for trigger in [ScanTrigger::Automatic, ScanTrigger::Manual] {
        scanner.run(&library, &cancel, trigger).await?;
        let (status, old, recorded): (i16, String, String) = sqlx::query_as(
            "SELECT f.status,t.content_hash,f.content_hash FROM tracks t JOIN library_files f ON f.track_id=t.id WHERE t.id=$1",
        ).bind(id).fetch_one(&db).await?;
        assert_eq!(status, Status::Conflict as i16);
        assert_eq!(old, hash);
        assert_eq!(recorded, hash);
        assert!(matches!(streaming::open_track(&db, &scanner.storage, id).await, Err(AppError::NotFound(_))));
        assert!(matches!(asset().await, Err(AppError::NotFound(_))));
    }
    fs::write(&a, &original)?;
    scanner.run(&library, &cancel, ScanTrigger::Automatic).await?;
    let mut stream = streaming::open_track(&db, &scanner.storage, id).await?;
    assert_eq!(stream.etag, format!("\"{hash}\""));
    let mut received = Vec::new();
    tokio::io::AsyncReadExt::read_to_end(&mut stream.source.file, &mut received).await?;
    assert!(received == original);
    fs::remove_dir_all(root)?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn skipped_copy_is_reconsidered_when_its_duplicate_is_gone(db: PgPool) -> anyhow::Result<()> {
    let (scanner, root, library) = setup(&db)?;
    let cancel = CancellationToken::new();
    let a = library.join("a.flac");
    tone(&a, 440, "One")?;
    fs::copy(&a, library.join("b.flac"))?;
    scanner.run(&library, &cancel, ScanTrigger::Automatic).await?;
    let id: Uuid = sqlx::query_scalar("SELECT id FROM tracks").fetch_one(&db).await?;
    assert_eq!(scanner.status(Lang::En).await.skipped, 1);
    edit::delete_track(&db, &scanner.storage, id).await?;
    scanner.run(&library, &cancel, ScanTrigger::Automatic).await?;
    let path: String = sqlx::query_scalar("SELECT file_path FROM tracks").fetch_one(&db).await?;
    assert_eq!(path, "library/b.flac");
    fs::remove_dir_all(root)?;
    Ok(())
}
