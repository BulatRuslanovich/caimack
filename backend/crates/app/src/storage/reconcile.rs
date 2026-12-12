// SPDX-License-Identifier: AGPL-3.0-only

//! Offline storage diagnostics. Never call Storage::open from the report path:
//! it creates directories and cleans up interrupted HLS renditions.

use std::collections::{BTreeMap, BTreeSet};
use std::fs::{self, File};
use std::path::{Component, Path, PathBuf};
use std::time::Duration;

use anyhow::{Context, ensure};
use futures_util::TryStreamExt;
use serde::Serialize;
use sqlx::PgPool;
use uuid::Uuid;
use walkdir::WalkDir;

use super::{
    ARTIST_IMAGE_DIRECTORY, AUDIOBOOKS_DIRECTORY, COVER_DIRECTORY, CoverSize, MUSIC_DIRECTORY,
    PLAYLIST_COVER_DIRECTORY, Storage, hash_file,
};

const DIRECTORIES: [&str; 4] = [MUSIC_DIRECTORY, COVER_DIRECTORY, ARTIST_IMAGE_DIRECTORY, PLAYLIST_COVER_DIRECTORY];
const MIN_AGE: Duration = Duration::from_secs(24 * 60 * 60);

#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Report {
    checked: u64,
    missing: Vec<String>,
    size_mismatches: Vec<SizeMismatch>,
    unreferenced: Vec<Candidate>,
    recent: Vec<String>,
    pending: BTreeSet<String>,
    audiobook_remnants: Vec<String>,
    skipped: Vec<String>,
}

#[derive(Serialize)]
struct SizeMismatch {
    path: String,
    expected: i64,
    actual: u64,
}

#[derive(Serialize)]
struct Candidate {
    path: String,
    bytes: u64,
    sha256: String,
}

enum Reference {
    Track(i64),
    Image,
    OptionalVariant,
}

#[derive(Default)]
struct Catalog {
    paths: BTreeMap<String, Reference>,
    pending: BTreeSet<String>,
}

impl Catalog {
    async fn load<'a>(db: impl sqlx::PgExecutor<'a>, filter: Option<Vec<String>>) -> anyhow::Result<Self> {
        // One statement gives the catalog and both journals the same MVCC snapshot.
        let mut rows = sqlx::query_as::<_, (String, Option<i64>, bool)>(
            r#"WITH pending(path) AS (
                   SELECT unnest(ARRAY[source_path,target_path]) FROM file_renames WHERE completed_at IS NULL
                   UNION ALL
                   SELECT unnest(ARRAY[m->>'from',m->>'to'])
                   FROM file_renames, jsonb_array_elements(moves) m WHERE completed_at IS NULL
                   UNION ALL
                   SELECT source_path FROM file_metadata_exports WHERE completed_at IS NULL
                   UNION ALL
                   SELECT unnest(ARRAY[f->>'target',f->>'staged',f->>'backup'])
                   FROM file_metadata_exports, jsonb_array_elements(files) f WHERE completed_at IS NULL
               ), managed(path, bytes, pending) AS (
                   SELECT file_path,file_size,false FROM tracks WHERE file_path LIKE 'music/%'
                   UNION ALL SELECT cover_path,NULL,false FROM albums WHERE cover_path IS NOT NULL
                   UNION ALL SELECT image_path,NULL,false FROM artists WHERE image_path IS NOT NULL
                   UNION ALL SELECT cover_path,NULL,false FROM playlists WHERE cover_path IS NOT NULL
                   UNION ALL SELECT path,NULL,true FROM pending WHERE path LIKE 'music/%'
               )
               SELECT path,bytes,pending FROM managed WHERE $1::text[] IS NULL OR path=ANY($1)"#,
        )
        .bind(filter)
        .fetch(db);
        let mut catalog = Self::default();
        while let Some((path, size, pending)) = rows.try_next().await? {
            if pending {
                catalog.pending.insert(path);
            } else if let Some(size) = size {
                catalog.paths.insert(path, Reference::Track(size));
            } else if DIRECTORIES.iter().any(|dir| Path::new(&path).starts_with(dir)) {
                for variant in [CoverSize::Thumb, CoverSize::Large] {
                    catalog.paths.entry(Storage::cover_variant(&path, variant)).or_insert(Reference::OptionalVariant);
                }
                catalog.paths.insert(path, Reference::Image);
            }
        }
        Ok(catalog)
    }
}

fn managed(relative: &str) -> bool {
    let path = Path::new(relative);
    if relative.contains(['\\', ':'])
        || relative.split('/').any(|name| matches!(name, "" | "." | ".."))
        || !path.components().all(|part| matches!(part, Component::Normal(_)))
    {
        return false;
    }
    if path.starts_with(MUSIC_DIRECTORY) {
        return media::formats::for_file_name(relative).is_some()
            || path.file_name().is_some_and(|name| name.as_encoded_bytes().starts_with(b".caimack-export-"));
    }
    [COVER_DIRECTORY, ARTIST_IMAGE_DIRECTORY, PLAYLIST_COVER_DIRECTORY].iter().any(|dir| path.starts_with(dir))
        && path.extension().is_some_and(|ext| ext.eq_ignore_ascii_case("webp"))
}

fn old_enough(metadata: &fs::Metadata) -> anyhow::Result<bool> {
    Ok(metadata.modified()?.elapsed().is_ok_and(|age| age >= MIN_AGE))
}

pub async fn report(db: &PgPool, root: PathBuf) -> anyhow::Result<Report> {
    let catalog = Catalog::load(db, None).await?;
    tokio::task::spawn_blocking(move || inspect(&root, catalog)).await?
}

fn inspect(root: &Path, mut catalog: Catalog) -> anyhow::Result<Report> {
    ensure!(root.is_dir(), "Storage root is missing or inaccessible");
    let mut report = Report { pending: catalog.pending, ..Report::default() };
    for directory in DIRECTORIES.into_iter().chain([AUDIOBOOKS_DIRECTORY]) {
        let start = root.join(directory);
        if matches!(fs::symlink_metadata(&start), Err(e) if e.kind() == std::io::ErrorKind::NotFound) {
            continue;
        }
        let books = directory == AUDIOBOOKS_DIRECTORY;
        let mut walk = WalkDir::new(start).follow_root_links(false).sort_by_file_name();
        if books {
            walk = walk.max_depth(1);
        }
        for entry in walk {
            let entry = entry?;
            if books && entry.depth() == 1 {
                let Some(name) = entry.file_name().to_str() else { continue };
                let Some(suffix) = name.strip_prefix(".upload-").or_else(|| name.strip_prefix(".delete-")) else {
                    continue;
                };
                if !Uuid::try_parse(suffix).is_ok_and(|id| id.to_string() == suffix && id.get_version_num() == 4) {
                    continue;
                }
            }
            let relative = entry.path().strip_prefix(root)?.to_str().context("Non-UTF-8 storage path")?;
            let path = relative.replace(std::path::MAIN_SEPARATOR, "/");
            if entry.file_type().is_symlink() {
                report.skipped.push(path);
                continue;
            }
            if books {
                if entry.depth() == 1 {
                    report.audiobook_remnants.push(path);
                }
                continue;
            }
            if !entry.file_type().is_file() || report.pending.contains(&path) {
                continue;
            }
            let reference = catalog.paths.remove(&path);
            if reference.is_none() && !managed(&path) {
                continue;
            }
            report.checked += 1;
            let meta = entry.metadata()?;
            match reference {
                Some(Reference::Track(expected)) if u64::try_from(expected) != Ok(meta.len()) => {
                    report.size_mismatches.push(SizeMismatch { path, expected, actual: meta.len() });
                }
                Some(_) => {}
                None if !old_enough(&meta)? => report.recent.push(path),
                None => {
                    let (_, sha256) = hash_file(entry.path())?;
                    report.unreferenced.push(Candidate { path, bytes: meta.len(), sha256 });
                }
            }
        }
    }
    for (path, reference) in catalog.paths {
        if !matches!(reference, Reference::OptionalVariant)
            && !report.pending.contains(&path)
            && !report.skipped.iter().any(|skipped| Path::new(&path).starts_with(skipped))
        {
            report.missing.push(path);
        }
    }
    Ok(report)
}

fn lock_file(root: &Path) -> anyhow::Result<File> {
    Ok(File::options().create(true).truncate(false).read(true).write(true).open(root.join(".storage.lock"))?)
}

/// Held for the entire serving lifetime, including uploads before their first database write.
pub fn server_lock(root: &Path) -> anyhow::Result<File> {
    let file = lock_file(root)?;
    file.try_lock_shared().context("Storage maintenance is in progress")?;
    Ok(file)
}

pub async fn quarantine(db: &PgPool, root: PathBuf, path: String, sha256: String) -> anyhow::Result<PathBuf> {
    ensure!(managed(&path), "Only managed music and artwork can be quarantined");
    let lock = lock_file(&root)?;
    lock.try_lock().context("Stop all backend instances before quarantining files")?;
    let relative = path.clone();
    let (root, modified) = tokio::task::spawn_blocking(move || {
        let root = root.canonicalize()?;
        let source = root.join(relative);
        ensure!(source.canonicalize()? == source, "Refusing a symbolic link");
        let meta = fs::symlink_metadata(&source)?;
        ensure!(meta.is_file() && old_enough(&meta)?, "Expected a regular file at least 24 hours old");
        ensure!(hash_file(&source)?.1 == sha256, "File changed since the report");
        anyhow::Ok((root, meta.modified()?))
    })
    .await??;

    // Filter by both the selected path and possible base images of a rendition.
    let mut filter = vec![path.clone()];
    if let Some(base) = path.strip_suffix(".thumb.webp").or_else(|| path.strip_suffix(".large.webp")) {
        filter.extend([base.to_owned(), format!("{base}.webp")]);
    }
    // Refuse to race an uncommitted import or a journal writer, even after a server crash.
    let mut tx = db.begin().await?;
    sqlx::query(
        "LOCK TABLE tracks, albums, artists, playlists, file_renames, file_metadata_exports IN SHARE MODE NOWAIT",
    )
    .execute(&mut *tx)
    .await?;
    let catalog = Catalog::load(&mut *tx, Some(filter)).await?;
    ensure!(!catalog.paths.contains_key(&path) && !catalog.pending.contains(&path), "Path is in use");
    tokio::task::spawn_blocking(move || {
        let _guards = (lock, tx);
        let source = root.join(&path);
        ensure!(
            source.canonicalize()? == source && fs::symlink_metadata(&source)?.modified()? == modified,
            "File changed during verification"
        );

        let quarantine = root.join(".quarantine");
        fs::create_dir_all(&quarantine)?;
        ensure!(quarantine.canonicalize()? == quarantine, "Refusing a symbolic link");
        let operation = quarantine.join(Uuid::now_v7().to_string());
        fs::create_dir(&operation)?;
        let target = operation.join(&path);
        fs::create_dir_all(target.parent().context("Missing quarantine parent")?)?;
        fs::rename(source, &target)?;
        Ok(target.strip_prefix(root)?.to_owned())
    })
    .await?
}

#[cfg(all(test, feature = "integration-tests"))]
mod tests;
