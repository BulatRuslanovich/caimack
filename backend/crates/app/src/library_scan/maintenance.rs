// SPDX-License-Identifier: AGPL-3.0-only

use super::{LibraryScanner, MAX_PROBLEMS, message};
use crate::{file_names, metadata_export, storage::Storage};
use chrono::{DateTime, Utc};
use sqlx::{PgPool, QueryBuilder};
use std::collections::HashSet;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

const BATCH_SIZE: i64 = 256;
const RENAME_FAILED: &str = "The file could not be renamed. Check folder write permissions and the server log.";
const EXPORT_FAILED: &str = "Artwork and lyrics could not be exported. Check write permissions and the server log.";

#[derive(Debug, Clone, Copy)]
pub(crate) enum Scope {
    Full,
    Changes,
}

#[derive(Default)]
pub(crate) struct Summary {
    names_checked: u64,
    exports_checked: u64,
    pub renamed: u64,
    pub exported: u64,
    failed: u64,
    pub problems: Vec<(String, &'static str)>,
}

impl Summary {
    fn record(&mut self, problems: Vec<(Uuid, String)>, reason: &'static str, failed: &mut HashSet<Uuid>) {
        self.failed += problems.len() as u64;
        for (id, path) in problems {
            failed.insert(id);
            if self.problems.len() < MAX_PROBLEMS {
                self.problems.push((path, reason));
            }
        }
    }
}

impl LibraryScanner {
    pub(super) async fn maintain(&self, cancel: &CancellationToken, scope: Scope) {
        match run(&self.db, &self.storage, cancel, scope, self.rename_files, self.export_metadata).await {
            Ok(report) => {
                if report.names_checked + report.exports_checked + report.renamed + report.exported + report.failed > 0
                {
                    tracing::info!(
                        ?scope,
                        names_checked = report.names_checked,
                        renamed = report.renamed,
                        exports_checked = report.exports_checked,
                        exported = report.exported,
                        failed = report.failed,
                        "Music file maintenance finished"
                    );
                }
                self.update(|p| {
                    p.status.renamed += report.renamed;
                    p.status.exported += report.exported;
                    p.status.failed += report.failed;
                });
                for (path, reason) in report.problems {
                    self.problem(path, message(reason));
                }
            }
            Err(error) => {
                tracing::error!(error = %format!("{error:#}"), "Music file maintenance failed");
                self.failed("", message("Music file maintenance failed. Check the server log."));
            }
        }
    }
}

#[derive(sqlx::FromRow)]
struct Item {
    id: Uuid,
    created_at: Option<DateTime<Utc>>,
    revision: Option<Uuid>,
}

async fn page(db: &PgPool, scope: Scope, after: Option<&Item>) -> sqlx::Result<Vec<Item>> {
    let mut query = match scope {
        Scope::Full => {
            // Keep the original creation order for filename collisions.
            let mut query = QueryBuilder::new(
                "SELECT t.id,t.created_at,q.revision FROM tracks t LEFT JOIN file_maintenance q ON q.track_id=t.id",
            );
            if let Some(last) = after {
                query
                    .push(" WHERE (t.created_at,t.id) > (")
                    .push_bind(last.created_at)
                    .push(",")
                    .push_bind(last.id)
                    .push(")");
            }
            query.push(" ORDER BY t.created_at,t.id");
            query
        }
        Scope::Changes => {
            let mut query = QueryBuilder::new(
                "SELECT track_id AS id,NULL::timestamptz AS created_at,revision FROM file_maintenance",
            );
            if let Some(last) = after {
                query.push(" WHERE track_id > ").push_bind(last.id);
            }
            query.push(" ORDER BY track_id");
            query
        }
    };
    query.push(" LIMIT ").push_bind(BATCH_SIZE);
    query.build_query_as().fetch_all(db).await
}

async fn acknowledge(db: &PgPool, items: &[Item], failed: &HashSet<Uuid>) -> sqlx::Result<()> {
    // A scheduled check can find a failed write even without a catalog edit.
    // Retry it on the next tick without replacing a newer queued revision.
    if !failed.is_empty() {
        let retry: Vec<_> = failed.iter().copied().collect();
        sqlx::query(
            "INSERT INTO file_maintenance(track_id)
                     SELECT id FROM tracks WHERE id=ANY($1) ORDER BY id ON CONFLICT DO NOTHING",
        )
        .bind(retry)
        .execute(db)
        .await?;
    }
    let (ids, revisions): (Vec<_>, Vec<_>) = items
        .iter()
        .filter(|item| !failed.contains(&item.id))
        .filter_map(|item| Some((item.id, item.revision?)))
        .unzip();
    if !ids.is_empty() {
        sqlx::query(
            "DELETE FROM file_maintenance q USING unnest($1::uuid[], $2::uuid[]) done(id, revision)
                     WHERE q.track_id=done.id AND q.revision=done.revision",
        )
        .bind(ids)
        .bind(revisions)
        .execute(db)
        .await?;
    }
    Ok(())
}

pub(crate) async fn run(
    db: &PgPool,
    storage: &Storage,
    cancel: &CancellationToken,
    scope: Scope,
    rename: bool,
    export: bool,
) -> anyhow::Result<Summary> {
    let mut summary = Summary::default();
    let Some(_lock) = file_names::lock(storage).await? else { return Ok(summary) };
    let mut failed = HashSet::new();
    let recovered = metadata_export::recover(db, storage).await?;
    summary.exported += recovered.exported;
    summary.record(recovered.problems, EXPORT_FAILED, &mut failed);
    if !failed.is_empty() {
        return Ok(summary);
    }
    let recovered = file_names::recover(db, storage).await?;
    summary.renamed += recovered.renamed;
    summary.record(recovered.problems, RENAME_FAILED, &mut failed);
    if !failed.is_empty() {
        return Ok(summary);
    }

    let mut after = None;
    while !cancel.is_cancelled() {
        let mut items = page(db, scope, after.as_ref()).await?;
        if items.is_empty() {
            break;
        }
        let mut ids: Vec<_> = items.iter().map(|item| item.id).collect();
        failed.clear();
        if rename {
            let report = file_names::process(db, storage, cancel, &ids).await?;
            summary.names_checked += report.checked;
            summary.renamed += report.renamed;
            summary.record(report.problems, RENAME_FAILED, &mut failed);
        }
        // Never export against a path whose rename may be half-installed.
        if export && !cancel.is_cancelled() {
            ids.retain(|id| !failed.contains(id));
            let report = metadata_export::process(db, storage, cancel, &ids).await?;
            summary.exports_checked += report.checked;
            summary.exported += report.exported;
            summary.record(report.problems, EXPORT_FAILED, &mut failed);
        }
        if cancel.is_cancelled() {
            break;
        }
        acknowledge(db, &items, &failed).await?;
        if items.len() < BATCH_SIZE as usize {
            break;
        }
        after = items.pop();
    }
    Ok(summary)
}

#[cfg(all(test, feature = "integration-tests"))]
mod tests {
    use super::*;
    use crate::storage;

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn only_new_revisions_are_processed_between_scans(db: PgPool) -> anyhow::Result<()> {
        let root = tempfile::tempdir()?;
        let storage = Storage::open(root.path())?;
        let artist = Uuid::now_v7();
        let album = Uuid::now_v7();
        sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
            .bind(artist)
            .execute(&db)
            .await?;
        sqlx::query(
            "INSERT INTO albums(id,title,normalized_title,artist_id,created_at) VALUES ($1,'Album','album',$2,now())",
        )
        .bind(album)
        .bind(artist)
        .execute(&db)
        .await?;
        // Cross a page boundary with identical timestamps.
        sqlx::query(
            "INSERT INTO tracks(id,title,normalized_title,artist_id,album_id,duration_seconds,file_path,
                     original_file_name,mime_type,file_size,content_hash,created_at,file_name_verified)
                     SELECT md5(n::text)::uuid,'Track '||n,'song',$1,$2,12,'music/'||n||'.mp3',n||'.mp3',
                            'audio/mpeg',12,md5(n::text),now(),false FROM generate_series(1,$3) n",
        )
        .bind(artist)
        .bind(album)
        .bind(BATCH_SIZE as i32 + 1)
        .execute(&db)
        .await?;
        let cancel = CancellationToken::new();
        let check = |scope| run(&db, &storage, &cancel, scope, true, false);
        let count = BATCH_SIZE as u64 + 1;
        assert_eq!(check(Scope::Full).await?.names_checked, count);
        assert_eq!(check(Scope::Changes).await?.names_checked, 0);
        sqlx::query("UPDATE artists SET name='New' WHERE id=$1").bind(artist).execute(&db).await?;
        assert_eq!(check(Scope::Changes).await?.names_checked, count);
        sqlx::query("UPDATE albums SET cover_path='covers/changed.webp' WHERE id=$1").bind(album).execute(&db).await?;
        assert_eq!(check(Scope::Changes).await?.names_checked, count);

        let id: Uuid = sqlx::query_scalar("UPDATE tracks SET title='First' WHERE file_path='music/1.mp3' RETURNING id")
            .fetch_one(&db)
            .await?;
        let page = page(&db, Scope::Changes, None).await?;
        assert_eq!(page.len(), 1);
        sqlx::query("UPDATE tracks SET title='Second' WHERE id=$1").bind(id).execute(&db).await?;
        acknowledge(&db, &page, &HashSet::new()).await?;
        assert_eq!(check(Scope::Changes).await?.names_checked, 1);
        assert_eq!(check(Scope::Changes).await?.names_checked, 0);
        Ok(())
    }

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn pending_lyrics_retry_and_external_edits_wait_for_full_scan(db: PgPool) -> anyhow::Result<()> {
        let root = tempfile::tempdir()?;
        let storage = Storage::open(root.path())?;
        let audio = storage.resolve("music/song.mp3")?;
        let text = audio.with_extension("txt");
        let cancel = CancellationToken::new();
        let check = |scope| run(&db, &storage, &cancel, scope, false, true);
        std::fs::write(&audio, b"audio")?;
        let (size, hash) = storage::hash_file(&audio)?;
        let artist = Uuid::now_v7();
        let id = Uuid::now_v7();
        sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
            .bind(artist)
            .execute(&db)
            .await?;
        sqlx::query(
            "INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,
                     mime_type,file_size,content_hash,created_at) VALUES ($1,'Song','song',$2,12,'music/song.mp3',
                     'song.mp3','audio/mpeg',$3,$4,now())",
        )
        .bind(id)
        .bind(artist)
        .bind(size)
        .bind(hash)
        .execute(&db)
        .await?;
        assert_eq!(check(Scope::Changes).await?.exports_checked, 1);
        sqlx::query(
            "INSERT INTO track_lyrics(track_id,plain,synced,source,updated_at) VALUES($1,'First','[]',1,now())",
        )
        .bind(id)
        .execute(&db)
        .await?;
        std::fs::remove_file(&audio)?;
        assert_eq!(check(Scope::Changes).await?.failed, 1);
        std::fs::write(&audio, b"audio")?;
        assert_eq!(check(Scope::Changes).await?.exported, 1);
        assert_eq!(std::fs::read_to_string(&text)?, "First\r\n");
        sqlx::query("UPDATE track_lyrics SET plain='Second' WHERE track_id=$1").bind(id).execute(&db).await?;
        assert_eq!(check(Scope::Changes).await?.exported, 1);
        std::fs::write(&text, "external")?;
        assert_eq!(check(Scope::Changes).await?.exports_checked, 0);
        assert_eq!(std::fs::read_to_string(&text)?, "external");
        std::fs::remove_file(&audio)?;
        assert_eq!(check(Scope::Full).await?.failed, 1);
        std::fs::write(&audio, b"audio")?;
        assert_eq!(check(Scope::Changes).await?.exported, 1);
        assert_eq!(std::fs::read_to_string(&text)?, "Second\r\n");
        sqlx::query("DELETE FROM track_lyrics WHERE track_id=$1").bind(id).execute(&db).await?;
        assert_eq!(check(Scope::Changes).await?.exported, 1);
        assert!(!text.exists());
        Ok(())
    }
}
