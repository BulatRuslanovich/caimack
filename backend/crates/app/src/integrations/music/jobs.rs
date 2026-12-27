// SPDX-License-Identifier: AGPL-3.0-only

use std::path::Path;
use std::time::Duration;

use futures_util::{FutureExt, StreamExt, stream::FuturesUnordered};
use media::tags::{self, AudioMetadata, AudioTags};
use serde_json::{Value, json};
use sqlx::{PgConnection, types::Json};
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use super::audio::Audio;
use super::model::{query, rank, same_recording};
use super::{Candidate, ImportItem, ImportRequest, ImportSummary, Music, PlaylistSnapshot, Recording};
use crate::upload::{UploadMode, Uploads, durations_match};
use crate::{AppError, AppResult};

const ACTIVE_PER_USER: i64 = 20;
const ACTIVE_TOTAL: i64 = 40;
pub(super) const MAX_PLAYLIST_ITEMS: usize = 10_000;
pub(super) const MAX_PLAYLIST_URL_BYTES: usize = 1000;

#[derive(sqlx::FromRow)]
struct Claim {
    id: Uuid,
    user_id: Uuid,
    lease: Uuid,
    request: Json<ImportRequest>,
    title: Option<String>,
}

#[derive(sqlx::FromRow)]
struct Item {
    position: i32,
    recording: Json<Candidate>,
    state: String,
    track_id: Option<Uuid>,
    error: Option<String>,
    attempts: Value,
    upgrade: Option<Json<Candidate>>,
    selection: Option<Json<super::TrackSelection>>,
}

#[derive(sqlx::FromRow)]
struct LocalTrack {
    id: Uuid,
    artist: String,
    duration: i32,
    codec: Option<String>,
    file_path: String,
    content_hash: String,
}

impl LocalTrack {
    async fn same_audio(&self, uploads: &Uploads, candidate: &Path) -> AppResult<bool> {
        // Analysis writes cues and the fingerprint atomically. The cues carry
        // their shared source version. Recheck the local selection after staging.
        let cached = sqlx::query_scalar::<_, Option<Vec<i32>>>(
            "SELECT f.fingerprint FROM readable_tracks t
             LEFT JOIN track_cues c ON c.track_id=t.id AND c.source_hash=t.content_hash AND c.version=$4 AND c.succeeded
             LEFT JOIN track_fingerprints f ON f.track_id=c.track_id
             WHERE t.id=$1 AND t.content_hash=$2 AND t.file_path=$3",
        )
        .bind(self.id)
        .bind(&self.content_hash)
        .bind(&self.file_path)
        .bind(media::cues::VERSION)
        .fetch_optional(&uploads.db)
        .await?;
        let Some(cached) = cached else { return Ok(false) };
        let Some(path) = uploads.storage.existing(&self.file_path).await else { return Ok(false) };
        let candidate = candidate.to_owned();
        let hash = self.content_hash.clone();
        let error = tokio::task::spawn_blocking(move || {
            let reference = match cached {
                Some(items) => {
                    // A file can be edited in place before the next library scan.
                    if crate::storage::hash_file(&path).ok()?.1 != hash {
                        return None;
                    }
                    items.into_iter().map(|item| u32::from_ne_bytes(item.to_ne_bytes())).collect()
                }
                None => media::analysis::fingerprint_only(&path).ok()??,
            };
            let incoming = media::analysis::fingerprint_only(&candidate).ok()??;
            reco::duplicates::bit_error(&reference, &incoming)
        })
        .await
        .map_err(AppError::internal)?;
        Ok(error.is_some_and(|error| error <= reco::duplicates::MAX_BIT_ERROR))
    }
}

// The reservation is visible to this transaction only. Serialize admission
// across starts, retries and manual selections before committing any of them.
async fn check_admission(db: &mut PgConnection, user: Uuid, job: Uuid) -> AppResult<()> {
    sqlx::query("SELECT pg_advisory_xact_lock(613983, 18)").execute(&mut *db).await?;
    let (total, owned, duplicate): (i64, i64, bool) = sqlx::query_as(
        "SELECT count(*), count(*) FILTER (WHERE other.user_id=$1),
                count(*) FILTER (WHERE other.user_id=$1 AND
                    (other.request->>'url'=new.request->>'url' OR
                     (other.request#>>'{candidate,source}'=new.request#>>'{candidate,source}'
                      AND other.request#>>'{candidate,id}'=new.request#>>'{candidate,id}'))) > 0
         FROM music_imports other JOIN music_imports new ON new.id=$2
         WHERE other.id<>$2 AND other.state IN ('queued','running','waiting')",
    )
    .bind(user)
    .bind(job)
    .fetch_one(db)
    .await?;
    if duplicate {
        return Err(AppError::conflict("This import is already running."));
    }
    if total >= ACTIVE_TOTAL || owned >= ACTIVE_PER_USER {
        return Err(AppError::too_many_requests(
            "The import queue is full. Try again in {0} s.",
            Duration::from_secs(5),
        )
        .arg(5));
    }
    Ok(())
}

impl Music {
    pub async fn enqueue(&self, user: Uuid, request: ImportRequest) -> AppResult<Uuid> {
        match &request {
            ImportRequest::Track { candidate, sources, search_query, .. } => {
                let available = self.sources();
                if !available.contains(&candidate.source.as_str())
                    || candidate.restricted
                    || candidate.id.is_empty()
                    || candidate.id.len() > 500
                    || candidate.track.artist.len() > 2000
                    || candidate.track.title.len() > 2000
                    || sources.len() > available.len()
                    || search_query.as_ref().is_some_and(|query| query.chars().count() > 200)
                {
                    return Err(AppError::validation("Invalid music track selection."));
                }
            }
            ImportRequest::Playlist { url, sources, .. } => {
                if url.len() > MAX_PLAYLIST_URL_BYTES || sources.len() > self.sources().len() || sources.is_empty() {
                    return Err(AppError::validation("Select music sources for this import."));
                }
                self.playlist_link(url)?;
            }
        }
        let preview = match &request {
            ImportRequest::Playlist { url, preview_id: Some(id), allow_partial, .. } => {
                let snapshot = self.read_preview(user, *id, url)?;
                if snapshot.partial && !allow_partial {
                    return Err(AppError::validation("Only part of the playlist could be read."));
                }
                Some(snapshot)
            }
            _ => None,
        };
        let id = Uuid::now_v7();
        let mut tx = self.uploads.db.begin().await?;
        sqlx::query("INSERT INTO music_imports (id,user_id,request) VALUES ($1,$2,$3)")
            .bind(id)
            .bind(user)
            .bind(Json(request))
            .execute(&mut *tx)
            .await?;
        check_admission(&mut tx, user, id).await?;
        if let Some(preview) = preview {
            record_snapshot(&mut tx, id, None, preview).await?;
        }
        tx.commit().await?;
        self.wake.notify_one();
        Ok(id)
    }

    pub async fn imports(&self, user: Uuid) -> AppResult<Vec<ImportSummary>> {
        let browsers: Vec<_> = self.providers.iter().filter(|p| p.uses_browser()).map(|p| p.id()).collect();
        Ok(sqlx::query_as(
            "SELECT j.id,j.title,j.state,j.error,j.playlist_id,j.partial,j.omitted,
                count(i.position) AS total, count(i.position) FILTER (WHERE i.state<>'queued') AS done,
                count(i.position) FILTER (WHERE i.state IN ('failed','review')) AS failed,
                j.browser_source OR coalesce(bool_or(i.state='queued'
                    AND i.selection#>>'{candidate,source}'=ANY($2)),false) AS uses_browser
             FROM (SELECT *, CASE WHEN request->>'kind'='track' AND request->>'automatic'='false'
                        THEN request#>>'{candidate,source}'=ANY($2)
                        ELSE coalesce(request->'sources' ?| $2::text[],false)
                    END AS browser_source
                   FROM music_imports WHERE user_id=$1
                   ORDER BY state IN ('queued','running','waiting') DESC, created_at DESC LIMIT 40) j
             LEFT JOIN music_import_items i ON i.job_id=j.id
             GROUP BY j.id,j.title,j.state,j.error,j.playlist_id,j.partial,j.omitted,j.created_at,j.browser_source
             ORDER BY j.state IN ('queued','running','waiting') DESC, j.created_at DESC",
        )
        .bind(user)
        .bind(browsers)
        .fetch_all(&self.uploads.db)
        .await?)
    }

    pub async fn items(&self, user: Uuid, job: Uuid, offset: i64) -> AppResult<Vec<ImportItem>> {
        let rows: Vec<Item> = sqlx::query_as(
            "SELECT i.position,i.recording,i.state,i.track_id,i.error,i.attempts,i.upgrade,i.selection FROM music_import_items i
             JOIN music_imports j ON j.id=i.job_id WHERE j.id=$1 AND j.user_id=$2 ORDER BY i.position LIMIT 100 OFFSET $3",
        ).bind(job).bind(user).bind(offset.max(0)).fetch_all(&self.uploads.db).await?;
        Ok(rows
            .into_iter()
            .map(|row| ImportItem {
                position: row.position,
                track: row.recording.0,
                state: row.state,
                track_id: row.track_id,
                error: row.error,
                attempts: row.attempts,
                upgrade: row.upgrade.map(|candidate| candidate.0),
            })
            .collect())
    }

    pub async fn cancel(&self, user: Uuid, job: Uuid) -> AppResult<()> {
        sqlx::query("UPDATE music_imports SET state='cancelled',runnable_at=now(),lease=NULL,locked_until=NULL WHERE id=$1 AND user_id=$2 AND state IN ('queued','waiting','running')")
            .bind(job).bind(user).execute(&self.uploads.db).await?;
        Ok(())
    }

    pub async fn retry(&self, user: Uuid, job: Uuid) -> AppResult<()> {
        let mut tx = self.uploads.db.begin().await?;
        // A waiting import already occupies a slot. Wake it without replaying
        // earlier positions that the user may want to review after completion.
        let resumed = sqlx::query(
            "UPDATE music_imports SET state='queued',error=NULL,runnable_at=now()
             WHERE id=$1 AND user_id=$2 AND state='waiting'",
        )
        .bind(job)
        .bind(user)
        .execute(&mut *tx)
        .await?;
        if resumed.rows_affected() == 1 {
            tx.commit().await?;
            self.wake.notify_one();
            return Ok(());
        }
        let changed = sqlx::query(
            "UPDATE music_imports SET state='queued',error=NULL,runnable_at=now()
             WHERE id=$1 AND user_id=$2 AND state IN ('finished','cancelled')",
        )
        .bind(job)
        .bind(user)
        .execute(&mut *tx)
        .await?;
        if changed.rows_affected() == 0 {
            return Err(AppError::conflict("This import cannot be retried right now."));
        }
        check_admission(&mut tx, user, job).await?;
        sqlx::query(
            "UPDATE music_import_items SET state='queued',error=NULL,attempts='[]'
             WHERE job_id=$1 AND (state IN ('failed','review') OR track_id IS NULL)",
        )
        .bind(job)
        .execute(&mut *tx)
        .await?;
        tx.commit().await?;
        self.wake.notify_one();
        Ok(())
    }

    pub async fn choose(&self, user: Uuid, job: Uuid, position: i32, selected: super::TrackSelection) -> AppResult<()> {
        if !self.sources().contains(&selected.candidate.source.as_str())
            || selected.candidate.restricted
            || selected.candidate.id.is_empty()
            || selected.candidate.id.len() > 500
            || !(2..=200).contains(&selected.query.chars().count())
        {
            return Err(AppError::validation("Invalid music track selection."));
        }
        let mut tx = self.uploads.db.begin().await?;
        let updated = sqlx::query(
            "UPDATE music_imports SET state='queued',error=NULL,runnable_at=now()
              WHERE id=$1 AND user_id=$2 AND state='finished'
                AND EXISTS (SELECT 1 FROM music_import_items WHERE job_id=$1 AND position=$3 AND state IN ('failed','review'))",
        ).bind(job).bind(user).bind(position).execute(&mut *tx).await?;
        if updated.rows_affected() == 0 {
            return Err(AppError::conflict("This playlist position cannot be changed right now."));
        }
        check_admission(&mut tx, user, job).await?;
        sqlx::query(
            "UPDATE music_import_items SET state='queued',error=NULL,attempts='[]',selection=$3 WHERE job_id=$1 AND position=$2",
        )
        .bind(job)
        .bind(position)
        .bind(Json(selected))
        .execute(&mut *tx)
        .await?;
        tx.commit().await?;
        self.wake.notify_one();
        Ok(())
    }

    pub async fn upgrade(&self, user: Uuid, job: Uuid, position: i32) -> AppResult<()> {
        type Offer = (Json<Candidate>, Json<Candidate>, String, Uuid, Json<ImportRequest>);
        let (target, candidate, hash, track_id, request): Offer = sqlx::query_as(
            "SELECT i.recording,i.upgrade,i.upgrade_hash,i.track_id,j.request FROM music_import_items i
             JOIN music_imports j ON j.id=i.job_id WHERE j.id=$1 AND j.user_id=$2 AND i.position=$3
                AND j.state='finished' AND i.upgrade IS NOT NULL AND i.track_id IS NOT NULL",
        )
        .bind(job)
        .bind(user)
        .bind(position)
        .fetch_optional(&self.uploads.db)
        .await?
        .ok_or_else(|| AppError::not_found("This upgrade is unavailable."))?;
        let local = self
            .local(&target.track)
            .await?
            .filter(|track| track.id == track_id && track.content_hash == hash)
            .ok_or_else(|| AppError::conflict("The library copy changed. Look for an upgrade again."))?;
        let generated = query(&target.track);
        let (search_query, native_playlist) = match &request.0 {
            ImportRequest::Track { search_query, .. } => {
                let original = (candidate.source == target.source && candidate.id == target.id)
                    .then_some(search_query.as_deref())
                    .flatten();
                (original.unwrap_or(&generated), None)
            }
            ImportRequest::Playlist { url, .. } => {
                let native = (candidate.source == target.source && candidate.id == target.id).then_some(url.as_str());
                (generated.as_str(), native)
            }
        };
        let audio = self.stage(user, &candidate, search_query, native_playlist).await?;
        let mut metadata = audio.metadata().await?;
        validate_duration(&target.track, &candidate.track, &metadata)?;
        if metadata.codec != Some("flac") || !local.same_audio(&self.uploads, &audio.path).await? {
            return Err(AppError::conflict("The source no longer has the verified FLAC copy."));
        }
        if let Some(path) = self.uploads.storage.existing(&local.file_path).await
            && let Some(current) =
                tokio::task::spawn_blocking(move || tags::read(&path)).await.map_err(AppError::internal)?
        {
            metadata.album_artists = current.album_artists;
            metadata.album = current.album;
            metadata.genre = current.genre;
            metadata.year = current.year;
            metadata.track_number = current.track_number;
            metadata.disc_number = current.disc_number;
            metadata.cover = current.cover;
            metadata.lyrics = current.lyrics;
        }
        self.publish(user, &target, &candidate, &audio, metadata, UploadMode::Replace { id: track_id, hash }).await?;
        sqlx::query("UPDATE music_import_items SET upgrade=NULL,upgrade_hash=NULL WHERE job_id=$1 AND position=$2")
            .bind(job)
            .bind(position)
            .execute(&self.uploads.db)
            .await?;
        Ok(())
    }

    async fn prune_history(&self) -> sqlx::Result<u64> {
        // Terminal rows use runnable_at as the time they left the queue. Keep work
        // requiring a retry, manual match or upgrade, even outside the last 40 jobs.
        let result = sqlx::query(
            "DELETE FROM music_imports WHERE id IN (
                SELECT j.id FROM music_imports j
                WHERE j.runnable_at < now() - interval '30 days'
                  AND (j.state = 'cancelled' OR (
                    j.state = 'finished' AND j.error IS NULL AND NOT j.partial AND j.omitted=0
                    AND NOT EXISTS (
                        SELECT 1 FROM music_import_items i WHERE i.job_id=j.id
                        AND (i.state NOT IN ('added','reused') OR i.track_id IS NULL OR i.upgrade IS NOT NULL)
                    )
                  ))
                ORDER BY j.runnable_at LIMIT 40 FOR UPDATE SKIP LOCKED
            )",
        )
        .execute(&self.uploads.db)
        .await?;
        Ok(result.rows_affected())
    }

    pub fn spawn(self, shutdown: CancellationToken) -> tokio::task::JoinHandle<()> {
        tokio::spawn(async move {
            let mut cleanup_at = tokio::time::Instant::now();
            while !shutdown.is_cancelled() {
                if tokio::time::Instant::now() >= cleanup_at {
                    self.previews
                        .lock()
                        .unwrap_or_else(std::sync::PoisonError::into_inner)
                        .retain(|_, preview| preview.read_at.elapsed() < super::providers::PREVIEW_TTL);
                    if let Err(error) = self.prune_history().await {
                        tracing::warn!(%error, "Could not prune music import history");
                    }
                    cleanup_at = tokio::time::Instant::now() + Duration::from_secs(3600);
                }
                let claim = self.claim().await;
                let delay = match claim {
                    Ok(Some(claim)) => {
                        self.run_claim(&claim, &shutdown).await;
                        continue;
                    }
                    Ok(None) => self.next_claim_delay().await.unwrap_or_else(|error| {
                        tracing::warn!(%error, "Could not read the next music import deadline");
                        5
                    }),
                    Err(error) => {
                        tracing::warn!(%error, "Could not claim a music import");
                        5
                    }
                };
                tokio::select! {
                    () = shutdown.cancelled() => break,
                    () = self.wake.notified() => (),
                    () = tokio::time::sleep(Duration::from_secs(delay)) => (),
                    () = tokio::time::sleep_until(cleanup_at) => (),
                }
            }
        })
    }

    // Enqueue and retry notify this worker after commit. Only delayed imports
    // and expired leases need a timer. Keep a fallback for missed notifications.
    async fn next_claim_delay(&self) -> sqlx::Result<u64> {
        let seconds: Option<i64> = sqlx::query_scalar(
            "SELECT ceil(extract(epoch FROM min(greatest(runnable_at, locked_until)) - now()))::bigint
             FROM music_imports WHERE state IN ('queued','running','waiting')",
        )
        .fetch_one(&self.uploads.db)
        .await?;
        Ok(seconds.unwrap_or(300).clamp(1, 300) as u64)
    }

    async fn claim(&self) -> AppResult<Option<Claim>> {
        Ok(sqlx::query_as(
            "WITH next AS (
                SELECT id FROM music_imports
                WHERE state IN ('queued','running','waiting') AND runnable_at<=now()
                  AND (locked_until IS NULL OR locked_until<now())
                ORDER BY runnable_at,created_at FOR UPDATE SKIP LOCKED LIMIT 1
             )
             UPDATE music_imports j SET state='running',lease=$1,locked_until=now()+interval '45 seconds'
             FROM next WHERE j.id=next.id RETURNING j.id,j.user_id,j.lease,j.request,j.title",
        )
        .bind(Uuid::now_v7())
        .fetch_optional(&self.uploads.db)
        .await?)
    }

    async fn run_claim(&self, job: &Claim, shutdown: &CancellationToken) {
        let mut heartbeat = tokio::time::interval(Duration::from_secs(10));
        heartbeat.tick().await;
        let work = self.step(job).boxed();
        tokio::pin!(work);
        loop {
            tokio::select! {
                () = shutdown.cancelled() => {
                    let _ = self.release(job, "queued", None).await;
                    return;
                }
                result = &mut work => {
                    if let Err(error) = result {
                        tracing::warn!(import_id = %job.id, %error, "Music import step failed");
                        let _ = self.release(job, "finished", Some(&reason(&error))).await;
                    }
                    return;
                }
                _ = heartbeat.tick() => match sqlx::query(
                    "UPDATE music_imports SET locked_until=now()+interval '45 seconds' WHERE id=$1 AND lease=$2 AND state='running'",
                ).bind(job.id).bind(job.lease).execute(&self.uploads.db).await {
                    Ok(result) if result.rows_affected() == 1 => (),
                    _ => return,
                }
            }
        }
    }

    async fn release(&self, job: &Claim, state: &str, error: Option<&str>) -> AppResult<()> {
        sqlx::query(
            "UPDATE music_imports SET state=$3,error=$4,runnable_at=now()+
                CASE WHEN $3='waiting' THEN interval '12 seconds' ELSE interval '0 seconds' END,
                lease=NULL,locked_until=NULL WHERE id=$1 AND lease=$2",
        )
        .bind(job.id)
        .bind(job.lease)
        .bind(state)
        .bind(error)
        .execute(&self.uploads.db)
        .await?;
        Ok(())
    }

    fn needs_connection(&self, job: &Claim, item: &Item) -> bool {
        let sources = match (&item.selection, &job.request.0) {
            (Some(selection), _) => std::slice::from_ref(&selection.candidate.source),
            (_, ImportRequest::Track { candidate, automatic: false, .. }) => std::slice::from_ref(&candidate.source),
            (_, ImportRequest::Track { sources, .. } | ImportRequest::Playlist { sources, .. }) => sources.as_slice(),
        };
        // One usable alternative is enough. Never turn a disconnected set of
        // providers into a permanent "no match" for every remaining track.
        let mut disconnected = false;
        for provider in sources.iter().filter_map(|id| self.provider(id)).filter(|p| p.capabilities().audio) {
            match provider.audio_status(job.user_id) {
                super::providers::SourceStatus::Ready => return false,
                status => disconnected |= status.needs_connection(),
            }
        }
        disconnected
    }

    async fn step(&self, job: &Claim) -> AppResult<()> {
        if job.title.is_none() {
            return self.read_request(job).await;
        }
        let item: Option<Item> = sqlx::query_as(
            "SELECT position,recording,state,track_id,error,attempts,upgrade,selection FROM music_import_items
             WHERE job_id=$1 AND state='queued' ORDER BY position LIMIT 1",
        )
        .bind(job.id)
        .fetch_optional(&self.uploads.db)
        .await?;
        if let Some(item) = item {
            let target = item.selection.as_ref().map_or(&item.recording.0, |selection| &selection.candidate);
            let local = self.local(&target.track).await?;
            if local.is_none() && self.needs_connection(job, &item) {
                return self.release(job, "waiting", Some("Connect the music source to continue.")).await;
            }
            self.acquire(job, &item, target, local).await?;
            return self.release(job, "queued", None).await;
        }
        self.finish(job).await
    }

    async fn read_request(&self, job: &Claim) -> AppResult<()> {
        let snapshot = match &job.request.0 {
            ImportRequest::Track { candidate, .. } => PlaylistSnapshot {
                name: format!("{} — {}", candidate.track.artist, candidate.track.title),
                tracks: vec![candidate.clone()],
                omitted: 0,
                partial: false,
            },
            ImportRequest::Playlist { url, allow_partial, .. } => {
                let link = self.playlist_link(url)?;
                if link.provider.status(job.user_id).needs_connection() {
                    return self.release(job, "waiting", Some("Connect the playlist source to continue.")).await;
                }
                let snapshot = match link.provider.playlist(job.user_id, &link.id).await {
                    Ok(snapshot) => snapshot,
                    Err(_) if link.provider.status(job.user_id).needs_connection() => {
                        return self.release(job, "waiting", Some("Connect the playlist source to continue.")).await;
                    }
                    Err(error) => return Err(error),
                };
                if snapshot.partial && !allow_partial {
                    return self.release(job, "finished", Some("Only part of the playlist could be read.")).await;
                }
                snapshot
            }
        };
        let mut tx = self.uploads.db.begin().await?;
        record_snapshot(&mut tx, job.id, Some(job.lease), snapshot).await?;
        tx.commit().await?;
        Ok(())
    }

    async fn candidates(
        &self,
        job: &Claim,
        position: i32,
        target: &Candidate,
        search_query: &str,
        sources: &[String],
        playlist: bool,
    ) -> AppResult<Vec<Candidate>> {
        let configured: Vec<_> = self
            .providers
            .iter()
            .filter(|provider| {
                provider.capabilities().audio
                    && sources.iter().any(|source| source == provider.id())
                    && provider.audio_status(job.user_id) == super::providers::SourceStatus::Ready
            })
            .map(|provider| provider.id())
            .collect();
        let mut candidates = Vec::new();
        if configured.contains(&target.source.as_str()) && !target.restricted {
            candidates.push(target.clone());
        }
        let mut searches = self.search(job.user_id, configured, search_query.to_owned(), false);
        while let Some((source, result)) = searches.next().await {
            match result {
                Ok(found) => {
                    let mut matches: Vec<_> = found
                        .tracks
                        .into_iter()
                        .filter(|candidate| !candidate.restricted && same_recording(&target.track, &candidate.track))
                        .collect();
                    matches.sort_by_key(|candidate| {
                        std::cmp::Reverse(rank(candidate.format.as_deref(), candidate.bitrate))
                    });
                    candidates.extend(matches.into_iter().take(2));
                }
                Err(error) => self.note(job, position, source, "search-failed", Some(reason(&error))).await?,
            }
        }

        let corroborated: Vec<_> = candidates
            .iter()
            .filter(|candidate| candidate.track.duration > 0)
            .map(|candidate| (candidate.source.clone(), candidate.track.duration))
            .collect();
        let mut seen = std::collections::HashSet::new();
        candidates.retain(|candidate| {
            let exact = candidate.source == target.source && candidate.id == target.id
                || target.track.isrc.is_some() && target.track.isrc == candidate.track.isrc;
            let known_length = (target.track.duration > 0 && candidate.track.duration > 0)
                || (candidate.track.duration > 0
                    && corroborated.iter().any(|(source, duration)| {
                        source != &candidate.source && durations_match(*duration, candidate.track.duration)
                    }));
            (!playlist || exact || known_length) && seen.insert((candidate.source.clone(), candidate.id.clone()))
        });
        Ok(candidates)
    }

    async fn acquire(&self, job: &Claim, item: &Item, target: &Candidate, local: Option<LocalTrack>) -> AppResult<()> {
        let (sources, automatic, custom_query, playlist) = match &job.request.0 {
            ImportRequest::Track { sources, automatic, search_query, .. } => {
                (sources, *automatic, search_query.as_deref(), None)
            }
            ImportRequest::Playlist { sources, url, .. } => (sources, true, None, Some(url.as_str())),
        };
        let (automatic, custom_query, playlist) = item
            .selection
            .as_ref()
            .map_or((automatic, custom_query, playlist), |selection| (false, Some(selection.query.as_str()), None));
        let generated = query(&target.track);
        let search_query = custom_query.filter(|value| value.chars().count() >= 2).unwrap_or(&generated);
        if local.as_ref().is_some_and(|track| track.codec.as_deref() == Some("flac")) {
            return self
                .save_item(job, item.position, "reused", local.as_ref().map(|track| track.id), None, None)
                .await;
        }

        let candidates = if automatic {
            self.candidates(job, item.position, target, &generated, sources, playlist.is_some()).await?
        } else {
            vec![target.clone()]
        };
        let empty = candidates.is_empty();
        let mut remaining = candidates.into_iter().map(|candidate| {
            let download_query =
                if candidate.source == target.source && candidate.id == target.id { search_query } else { &generated };
            (candidate, download_query)
        });
        let mut downloads = FuturesUnordered::new();
        for (candidate, download_query) in remaining.by_ref().take(4) {
            downloads.push(self.inspect_candidate(job.user_id, candidate, target, download_query, playlist).boxed());
        }

        let mut best: Option<(Candidate, Audio, AudioMetadata, (bool, i32))> = None;
        while let Some((candidate, result)) = downloads.next().await {
            if let Some((next, download_query)) = remaining.next() {
                downloads.push(self.inspect_candidate(job.user_id, next, target, download_query, playlist).boxed());
            }
            match result {
                Ok((audio, metadata)) => {
                    let quality = rank(metadata.codec, audio.original_bitrate.or(metadata.bitrate_kbps));
                    self.note(job, item.position, &candidate.source, "checked", None).await?;
                    if best.as_ref().is_none_or(|(current, _, _, score)| {
                        (quality, candidate.source == target.source, &candidate.source, &candidate.id)
                            > (*score, current.source == target.source, &current.source, &current.id)
                    }) {
                        best = Some((candidate, audio, metadata, quality));
                    }
                }
                Err(error) => {
                    self.note(job, item.position, &candidate.source, "download-failed", Some(reason(&error))).await?
                }
            }
        }

        if let Some(local) = local {
            let upgrade = if let Some((candidate, audio, _, (true, _))) = &best {
                local.same_audio(&self.uploads, &audio.path).await?.then_some(candidate)
            } else {
                None
            };
            return self
                .save_item(
                    job,
                    item.position,
                    "reused",
                    Some(local.id),
                    None,
                    upgrade.map(|candidate| (candidate, local.content_hash.as_str())),
                )
                .await;
        }

        let Some((candidate, audio, metadata, _)) = best else {
            // The provider may have rejected the token during search or download.
            // Keep this position queued so the next step waits for reconnection.
            if self.needs_connection(job, item) {
                return Ok(());
            }
            let (state, error) = if empty {
                ("review", "No confident match was found.")
            } else {
                ("failed", "No source supplied a complete file.")
            };
            return self.save_item(job, item.position, state, None, Some(error), None).await;
        };

        let active =
            sqlx::query_scalar::<_, bool>("SELECT EXISTS(SELECT 1 FROM music_imports WHERE id=$1 AND lease=$2)")
                .bind(job.id)
                .bind(job.lease)
                .fetch_one(&self.uploads.db)
                .await?;
        if !active {
            return Ok(());
        }
        let outcome = self.publish(job.user_id, target, &candidate, &audio, metadata, UploadMode::KeepExisting).await;
        match outcome {
            Ok(track_id) => {
                self.note(job, item.position, &candidate.source, "selected", None).await?;
                self.save_item(job, item.position, "added", Some(track_id), None, None).await
            }
            Err(error) => {
                if let Some(local) = self.local(&target.track).await? {
                    self.save_item(job, item.position, "reused", Some(local.id), None, None).await
                } else {
                    self.save_item(job, item.position, "failed", None, Some(&reason(&error)), None).await
                }
            }
        }
    }

    async fn inspect_candidate(
        &self,
        user: Uuid,
        candidate: Candidate,
        target: &Candidate,
        query: &str,
        playlist: Option<&str>,
    ) -> (Candidate, AppResult<(Audio, AudioMetadata)>) {
        let native_playlist = playlist.filter(|_| candidate.source == target.source && candidate.id == target.id);
        let result = tokio::time::timeout(Duration::from_secs(145), async {
            let audio = self.stage(user, &candidate, query, native_playlist).await?;
            let metadata = audio.metadata().await?;
            validate_duration(&target.track, &candidate.track, &metadata)?;
            Ok((audio, metadata))
        })
        .await
        .unwrap_or_else(|_| Err(AppError::validation("Download timed out.")));
        (candidate, result)
    }

    async fn local(&self, expected: &Recording) -> AppResult<Option<LocalTrack>> {
        let rows: Vec<LocalTrack> = sqlx::query_as(
            "SELECT t.id,t.duration_seconds AS duration,t.codec,t.file_path,t.content_hash,
                COALESCE((SELECT string_agg(a.name, ', ' ORDER BY a.name) FROM track_artists ta
                    JOIN artists a ON a.id=ta.artist_id WHERE ta.track_id=t.id), main.name) AS artist
             FROM tracks t JOIN artists main ON main.id=t.artist_id WHERE t.normalized_title=$1
             ORDER BY (t.codec='flac') DESC NULLS LAST,t.bitrate_kbps DESC NULLS LAST,t.id LIMIT 100",
        )
        .bind(crate::text::normalize_key(&expected.title))
        .fetch_all(&self.uploads.db)
        .await?;
        Ok(rows.into_iter().find(|row| {
            same_recording(
                expected,
                &Recording {
                    title: expected.title.clone(),
                    artist: row.artist.clone(),
                    duration: row.duration,
                    isrc: None,
                },
            )
        }))
    }

    async fn publish(
        &self,
        user: Uuid,
        target: &Candidate,
        candidate: &Candidate,
        audio: &Audio,
        metadata: AudioMetadata,
        mode: UploadMode,
    ) -> AppResult<Uuid> {
        let path = audio.path.clone();
        let tags = AudioTags {
            title: target.track.title.clone(),
            artists: vec![target.track.artist.clone()],
            album_artists: metadata.album_artists,
            album: target.album.clone().or(metadata.album).or_else(|| candidate.album.clone()),
            genre: metadata.genre,
            year: metadata.year,
            track_number: metadata.track_number,
            disc_number: metadata.disc_number,
            cover: metadata.cover,
            lyrics: metadata.lyrics,
        };
        tokio::task::spawn_blocking(move || tags::write(&path, &tags)).await.map_err(AppError::internal)??;
        let name: String = format!("{} - {}", target.track.artist, target.track.title)
            .chars()
            .map(|ch| if ch.is_control() || r#"/\:*?"<>|"#.contains(ch) { '_' } else { ch })
            .take(220)
            .collect();
        let file = tokio::fs::File::open(&audio.path).await.map_err(AppError::internal)?;
        Ok(self.uploads.upload_single(user, &format!("{name}{}", audio.format.extension), None, file, mode).await?.id)
    }

    async fn note(
        &self,
        job: &Claim,
        position: i32,
        source: &str,
        state: &str,
        error: Option<String>,
    ) -> AppResult<()> {
        sqlx::query(
            "UPDATE music_import_items SET attempts=attempts || $4::jsonb
             WHERE job_id=$1 AND position=$3 AND state='queued'
               AND EXISTS (SELECT 1 FROM music_imports WHERE id=$1 AND lease=$2)",
        )
        .bind(job.id)
        .bind(job.lease)
        .bind(position)
        .bind(json!([{ "source": source, "state": state, "error": error }]))
        .execute(&self.uploads.db)
        .await?;
        Ok(())
    }

    async fn save_item(
        &self,
        job: &Claim,
        position: i32,
        state: &str,
        track: Option<Uuid>,
        error: Option<&str>,
        upgrade: Option<(&Candidate, &str)>,
    ) -> AppResult<()> {
        sqlx::query(
            "UPDATE music_import_items SET state=$4,track_id=$5,error=$6,upgrade=$7,upgrade_hash=$8
             WHERE job_id=$1 AND position=$3 AND EXISTS (SELECT 1 FROM music_imports WHERE id=$1 AND lease=$2)",
        )
        .bind(job.id)
        .bind(job.lease)
        .bind(position)
        .bind(state)
        .bind(track)
        .bind(error)
        .bind(upgrade.map(|(candidate, _)| Json(candidate)))
        .bind(upgrade.map(|(_, hash)| hash))
        .execute(&self.uploads.db)
        .await?;
        Ok(())
    }

    async fn finish(&self, job: &Claim) -> AppResult<()> {
        let mut tx = self.uploads.db.begin().await?;
        let owned: bool = sqlx::query_scalar("SELECT true FROM music_imports WHERE id=$1 AND lease=$2 FOR UPDATE")
            .bind(job.id)
            .bind(job.lease)
            .fetch_optional(&mut *tx)
            .await?
            .unwrap_or(false);
        if !owned {
            return Ok(());
        }
        let publish = match &job.request.0 {
            ImportRequest::Playlist { url, .. } => {
                let link = self.playlist_link(url)?;
                link.provider.creates_playlist(&link.id)
            }
            ImportRequest::Track { .. } => false,
        };
        let playlist_id = if publish { publish_playlist(&mut tx, job).await? } else { None };
        sqlx::query(
            "UPDATE music_imports SET state='finished',runnable_at=now(),lease=NULL,locked_until=NULL,playlist_id=$2 WHERE id=$1",
        )
        .bind(job.id)
        .bind(playlist_id)
        .execute(&mut *tx)
        .await?;
        tx.commit().await?;
        Ok(())
    }
}

fn reason(error: &AppError) -> String {
    error.message().map_or_else(|| "The music import could not be completed.".to_owned(), ToString::to_string)
}

fn validate_duration(expected: &Recording, candidate: &Recording, metadata: &AudioMetadata) -> AppResult<()> {
    if [expected.duration, candidate.duration]
        .into_iter()
        .any(|duration| duration > 0 && !durations_match(duration, metadata.duration_seconds))
    {
        return Err(AppError::validation("The downloaded audio has the wrong duration."));
    }
    Ok(())
}

async fn publish_playlist(conn: &mut PgConnection, job: &Claim) -> AppResult<Option<Uuid>> {
    let tracks: Vec<Uuid> = sqlx::query_scalar(
        "SELECT track_id FROM music_import_items WHERE job_id=$1 AND track_id IS NOT NULL
         GROUP BY track_id ORDER BY min(position)",
    )
    .bind(job.id)
    .fetch_all(&mut *conn)
    .await?;
    if tracks.is_empty() {
        return Ok(None);
    }
    sqlx::query(
        "INSERT INTO playlists (id,user_id,name,is_public,created_at,updated_at)
         VALUES ($1,$2,$3,false,now(),now()) ON CONFLICT (id) DO NOTHING",
    )
    .bind(job.id)
    .bind(job.user_id)
    .bind(job.title.as_deref().unwrap_or("Imported playlist"))
    .execute(&mut *conn)
    .await?;
    let ids: Vec<_> = tracks.iter().map(|_| Uuid::now_v7()).collect();
    sqlx::query(
        "INSERT INTO playlist_tracks (id,playlist_id,track_id,position)
         SELECT entry.id,$1,entry.track_id,entry.ordinality-1 FROM unnest($2::uuid[],$3::uuid[]) WITH ORDINALITY AS entry(track_id,id,ordinality)
         ON CONFLICT (playlist_id,track_id) DO UPDATE SET position=EXCLUDED.position",
    ).bind(job.id).bind(&tracks).bind(ids).execute(&mut *conn).await?;
    sqlx::query("UPDATE playlists SET updated_at=now() WHERE id=$1 AND user_id=$2")
        .bind(job.id)
        .bind(job.user_id)
        .execute(&mut *conn)
        .await?;
    Ok(Some(job.id))
}

async fn record_snapshot(
    conn: &mut PgConnection,
    id: Uuid,
    lease: Option<Uuid>,
    snapshot: PlaylistSnapshot,
) -> AppResult<()> {
    if snapshot.tracks.len() > MAX_PLAYLIST_ITEMS {
        return Err(AppError::validation("The playlist exceeds the import size limit."));
    }
    let recordings: Vec<_> =
        snapshot.tracks.iter().map(serde_json::to_value).collect::<Result<_, _>>().map_err(AppError::internal)?;
    let title = snapshot.name.trim().chars().take(200).collect::<String>();
    let title = if title.is_empty() { "Imported playlist" } else { &title };
    let changed = sqlx::query(
        "UPDATE music_imports SET title=$3,partial=$4,omitted=$5,state='queued',error=NULL,lease=NULL,locked_until=NULL
         WHERE id=$1 AND lease IS NOT DISTINCT FROM $2",
    )
    .bind(id)
    .bind(lease)
    .bind(title)
    .bind(snapshot.partial)
    .bind(i32::try_from(snapshot.omitted).unwrap_or(i32::MAX))
    .execute(&mut *conn)
    .await?;
    if changed.rows_affected() == 1 {
        sqlx::query(
            "INSERT INTO music_import_items (job_id,position,recording)
             SELECT $1,ordinality-1,recording FROM jsonb_array_elements($2) WITH ORDINALITY AS entries(recording,ordinality)
             ON CONFLICT DO NOTHING",
        ).bind(id).bind(json!(recordings)).execute(&mut *conn).await?;
    }
    Ok(())
}

#[cfg(all(test, feature = "integration-tests"))]
mod tests;
