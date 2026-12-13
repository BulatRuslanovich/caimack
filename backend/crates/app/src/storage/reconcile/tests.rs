// SPDX-License-Identifier: AGPL-3.0-only

use super::*;
use std::time::SystemTime;

struct Volume(PathBuf);

impl Drop for Volume {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

impl Volume {
    fn new() -> anyhow::Result<Self> {
        let root = std::env::temp_dir().join(format!("caimack-report-{}", Uuid::now_v7()));
        fs::create_dir(&root)?;
        Ok(Self(root))
    }

    fn put(&self, relative: &str, data: &[u8]) -> anyhow::Result<String> {
        let file = self.0.join(relative);
        fs::create_dir_all(file.parent().context("Missing test directory")?)?;
        fs::write(&file, data)?;
        File::options().write(true).open(&file)?.set_modified(SystemTime::now() - MIN_AGE - Duration::from_secs(60))?;
        Ok(hash_file(&file)?.1)
    }
}

async fn insert_track(db: &PgPool, path: &str) -> anyhow::Result<Uuid> {
    let id = Uuid::now_v7();
    sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES($1,'Artist',$2,now())")
        .bind(id)
        .bind(id.to_string())
        .execute(db)
        .await?;
    sqlx::query(
        "INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,
         mime_type,file_size,content_hash,created_at) VALUES($1,'Song','song',$1,10,$2,'test.mp3','audio/mpeg',5,$3,now())",
    ).bind(id).bind(path).bind(id.to_string()).execute(db).await?;
    Ok(id)
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn report_is_read_only_and_protects_artwork_journals_and_external_files(db: PgPool) -> anyhow::Result<()> {
    let volume = Volume::new()?;
    let root = &volume.0;
    let id = insert_track(&db, "music/a.mp3").await?;
    insert_track(&db, "music/missing.flac").await?;
    insert_track(&db, "music/short.mp3").await?;
    insert_track(&db, "library/external.flac").await?;
    sqlx::query("UPDATE artists SET image_path='artists/photo.webp' WHERE id=$1").bind(id).execute(&db).await?;
    for path in [
        "music/a.mp3",
        "artists/photo.webp",
        "artists/photo.thumb.webp",
        "artists/photo.large.webp",
        "library/extra.mp3",
        "audiobooks/My book/chapter.mp3",
        ".track-backups/a.mp3",
        ".metadata-backups/a.mp3",
        "music/a.lrc",
        "hls/.partial/a.mp3",
        "music/renamed.mp3",
        "music/.caimack-export-stage.mp3",
    ] {
        volume.put(path, b"audio")?;
    }
    volume.put("music/short.mp3", b"xx")?;
    let upload = format!("audiobooks/.upload-{}", Uuid::new_v4());
    let deleted = format!("audiobooks/.delete-{}", Uuid::new_v4());
    volume.put(&format!("{upload}/chapter.mp3"), b"audio")?;
    volume.put(&deleted, b"audio")?;
    fs::write(root.join("music/recent.flac"), b"partial")?;
    sqlx::query(
        "INSERT INTO file_renames(id,track_id,source_path,target_path,moves)
                 VALUES($1,$2,'music/a.mp3','music/renamed.mp3','[]')",
    )
    .bind(Uuid::now_v7())
    .bind(id)
    .execute(&db)
    .await?;
    sqlx::query(
        "INSERT INTO file_metadata_exports(id,track_id,source_path,old_hash,new_hash,files)
                 VALUES($1,$2,'music/a.mp3','old','new',$3)",
    )
    .bind(Uuid::now_v7())
    .bind(id)
    .bind(serde_json::json!([{"target":"music/a.mp3","staged":"music/.caimack-export-stage.mp3"}]))
    .execute(&db)
    .await?;
    let first = report(&db, root.clone()).await?;
    assert_eq!(first.missing, ["music/missing.flac"]);
    assert_eq!(first.size_mismatches.len(), 1);
    assert_eq!(first.size_mismatches[0].path, "music/short.mp3");
    assert_eq!(first.recent, ["music/recent.flac"]);
    assert!(first.unreferenced.is_empty());
    assert_eq!(first.audiobook_remnants, [deleted, upload]);
    assert!(first.pending.contains("music/renamed.mp3"));
    assert!(first.pending.contains("music/.caimack-export-stage.mp3"));
    assert_eq!(serde_json::to_value(first)?, serde_json::to_value(report(&db, root.clone()).await?)?);
    assert!(!root.join("covers").exists());
    assert!(!root.join(".storage.lock").exists());
    assert!(root.join("hls/.partial/a.mp3").exists());
    for path in ["artists/photo.thumb.webp", "music/.caimack-export-stage.mp3", "music//a.mp3"] {
        let hash = hash_file(&root.join(path))?.1;
        assert!(quarantine(&db, root.clone(), path.into(), hash).await.is_err());
        assert!(root.join(path).exists());
    }
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn quarantine_rechecks_content_age_references_and_active_writers(db: PgPool) -> anyhow::Result<()> {
    let volume = Volume::new()?;
    let root = &volume.0;
    let path = "music/aa/bb/interrupted.mp3";
    let hash = volume.put(path, b"unfinished")?;
    let first = report(&db, root.clone()).await?;
    assert_eq!(first.unreferenced.len(), 1);
    assert_eq!(first.unreferenced[0].path, path);
    assert_eq!(first.unreferenced[0].sha256, hash);
    let attempt = || quarantine(&db, root.clone(), path.into(), hash.clone());
    let server = server_lock(root)?;
    assert!(attempt().await.is_err());
    drop(server);
    let id = insert_track(&db, path).await?;
    assert!(attempt().await.is_err());
    sqlx::query("UPDATE tracks SET file_path='music/other.mp3' WHERE id=$1").bind(id).execute(&db).await?;
    sqlx::query(
        "INSERT INTO file_renames(id,track_id,source_path,target_path,moves)
                 VALUES($1,$2,'music/other.mp3',$3,'[]')",
    )
    .bind(Uuid::now_v7())
    .bind(id)
    .bind(path)
    .execute(&db)
    .await?;
    assert!(attempt().await.is_err());
    sqlx::query("UPDATE file_renames SET completed_at=now()").execute(&db).await?;
    let mut writer = db.begin().await?;
    sqlx::query("UPDATE tracks SET file_path=$1 WHERE id=$2").bind(path).bind(id).execute(&mut *writer).await?;
    assert!(attempt().await.is_err());
    writer.rollback().await?;
    volume.put(path, b"different")?;
    assert!(attempt().await.is_err());
    fs::write(root.join(path), b"unfinished")?;
    assert!(attempt().await.is_err());
    volume.put(path, b"unfinished")?;
    let saved = attempt().await?;
    assert!(saved.starts_with(".quarantine"));
    assert!(saved.ends_with(path));
    assert_eq!(fs::read(root.join(saved))?, b"unfinished");
    assert!(report(&db, root.clone()).await?.unreferenced.is_empty());
    assert!(attempt().await.is_err());
    Ok(())
}

#[cfg(unix)]
#[sqlx::test(migrations = "../../../db/migrations")]
async fn external_paths_and_symbolic_links_are_never_quarantined(db: PgPool) -> anyhow::Result<()> {
    let volume = Volume::new()?;
    let root = &volume.0;
    let hash = volume.put("library/a.mp3", b"audio")?;
    volume.put("audiobooks/book/a.mp3", b"audio")?;
    fs::create_dir(root.join("music"))?;
    std::os::unix::fs::symlink(root.join("library"), root.join("music/linked"))?;
    std::os::unix::fs::symlink(root.join("library/a.mp3"), root.join("music/file.mp3"))?;
    let result = report(&db, root.clone()).await?;
    assert!(result.unreferenced.is_empty());
    assert_eq!(result.skipped, ["music/file.mp3", "music/linked"]);
    for path in
        ["music/linked/a.mp3", "music/file.mp3", "library/a.mp3", "music/../library/a.mp3", "audiobooks/book/a.mp3"]
    {
        assert!(quarantine(&db, root.clone(), path.into(), hash.clone()).await.is_err());
    }
    assert_eq!(fs::read(root.join("library/a.mp3"))?, b"audio");
    Ok(())
}
