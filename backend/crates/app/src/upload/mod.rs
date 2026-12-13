// SPDX-License-Identifier: AGPL-3.0-only

mod assemble;
pub(crate) mod cover;
mod decision;
mod probe;

use media::formats::{self, AudioFormat};
use serde::Serialize;
use sqlx::PgPool;
use tokio::io::AsyncRead;
use uuid::Uuid;

use crate::catalog::dto::TrackDto;
use crate::catalog::tracks;
use crate::i18n::Lang;
use crate::integrations::enrichment::{EnrichmentQueue, EnrichmentRequest};
use crate::library_scan;
use crate::storage::{PartialUpload, Storage, StoredFile};
use crate::streaming::HashCache;
use crate::transcode::{self, TranscodeQueue};
use crate::{AppError, AppResult};

use self::assemble::{Saved, assemble};
use self::cover::PreparedCover;
pub use self::decision::ImportDecision;
pub(crate) use self::decision::{UploadMode, durations_match};

pub use self::probe::{ProbeBasis, ProbeFile, ProbeMatch, ProbeResult, probe};

pub const MAX_AUDIO_BYTES: i64 = 200 * 1024 * 1024;

#[derive(Debug, thiserror::Error)]
#[error("The upload transaction did not confirm its outcome")]
struct UnconfirmedCommit(#[source] sqlx::Error);

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum UploadFailureCode {
    InvalidFile,
    Conflict,
    TooLarge,
    Internal,
    OutcomeUnknown,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct UploadFailure {
    pub code: UploadFailureCode,
    pub file_name: String,
    pub reason: String,
}

#[derive(Debug, Clone, Copy)]
pub struct Imported {
    pub id: Uuid,
    pub codec: &'static str,
}

#[derive(Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct UploadResult {
    pub uploaded: Vec<TrackDto>,
    pub failed: Vec<UploadFailure>,
    /// Confirmed writes whose catalog details could not be fetched.
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub accepted_track_ids: Vec<Uuid>,
}

impl UploadResult {
    fn rejected(user: Uuid, file_name: &str, error: AppError, lang: Lang) -> Self {
        let code = match &error {
            AppError::Validation(_) => UploadFailureCode::InvalidFile,
            AppError::PayloadTooLarge(_) => UploadFailureCode::TooLarge,
            AppError::Conflict(_) => UploadFailureCode::Conflict,
            AppError::Internal(cause) if cause.is::<UnconfirmedCommit>() => UploadFailureCode::OutcomeUnknown,
            _ => UploadFailureCode::Internal,
        };
        let reason = match error.message() {
            Some(message) => {
                tracing::info!(file = file_name, user_id = %user, %error, "Audio upload rejected");
                message.localized(lang)
            }
            None => {
                tracing::error!(file = file_name, user_id = %user, error = ?error, "Audio upload failed");
                let message = if code == UploadFailureCode::OutcomeUnknown {
                    "The server could not confirm whether the file was saved."
                } else {
                    "The file could not be processed."
                };
                crate::i18n::localize(message, &[], lang)
            }
        };
        Self { failed: vec![UploadFailure { file_name: file_name.into(), reason, code }], ..Self::default() }
    }
}

#[derive(Clone)]
pub struct Uploads {
    pub db: PgPool,
    pub storage: Storage,
    pub transcodes: TranscodeQueue,
    pub hashes: HashCache,
    pub enrichment: EnrichmentQueue,
}

impl Uploads {
    pub async fn upload(
        &self,
        user: Uuid,
        file_name: &str,
        content_length: Option<i64>,
        body: impl AsyncRead + Unpin,
        lang: Lang,
    ) -> UploadResult {
        let saved = match self.upload_single(user, file_name, content_length, body, UploadMode::Default).await {
            Ok(saved) => saved,
            Err(error) => return UploadResult::rejected(user, file_name, error, lang),
        };
        // COMMIT has succeeded. A failed catalog read must never trigger another upload.
        match tracks::get(&self.db, user, saved.id).await {
            Ok(track) => UploadResult { uploaded: vec![track], ..UploadResult::default() },
            Err(error) => {
                tracing::error!(track_id = %saved.id, user_id = %user, error = ?error, "Could not read the committed upload");
                UploadResult { accepted_track_ids: vec![saved.id], ..UploadResult::default() }
            }
        }
    }

    pub(crate) async fn upload_single(
        &self,
        user: Uuid,
        file_name: &str,
        content_length: Option<i64>,
        body: impl AsyncRead + Unpin,
        mode: UploadMode,
    ) -> AppResult<Imported> {
        let started = std::time::Instant::now();
        let format = formats::for_file_name(file_name)
            .ok_or_else(|| AppError::validation("Only {0} files are supported.").arg(formats::ACCEPTED))?;
        if content_length.is_some_and(|length| length > MAX_AUDIO_BYTES) {
            return Err(AppError::payload_too_large("The file exceeds the {0} MB upload limit.")
                .arg(MAX_AUDIO_BYTES / (1024 * 1024)));
        }

        let stored = self.storage.save_track(body, format.extension, MAX_AUDIO_BYTES).await?;
        let cleanup = PartialUpload::new(self.storage.resolve(&stored.relative_path)?);
        let saved = self.check_and_save(file_name, &stored, format, None, mode, Some(cleanup)).await?;
        let saved = self.finish_import(&stored, saved).await;
        tracing::info!(
            file = file_name, track_id = %saved.id, user_id = %user, codec = saved.codec,
            size_bytes = stored.size_bytes, elapsed_ms = started.elapsed().as_millis() as u64,
            "Audio upload completed"
        );
        Ok(saved)
    }

    pub async fn import(
        &self,
        file_name: &str,
        stored: &StoredFile,
        format: AudioFormat,
        cover: Option<Vec<u8>>,
    ) -> AppResult<Imported> {
        let saved = self.check_and_save(file_name, stored, format, cover, UploadMode::Default, None).await?;
        Ok(self.finish_import(stored, saved).await)
    }

    async fn finish_import(&self, stored: &StoredFile, saved: Saved) -> Imported {
        if let Some((old_path, old_hash)) = &saved.replaced {
            self.hashes.forget(saved.id);
            self.storage.delete_transcodes(old_hash).await;
            if Storage::is_library(old_path) {
                if let Err(error) = library_scan::release(&self.db, old_path).await {
                    tracing::error!("Could not release {old_path} after a lossless replacement: {error}");
                }
            } else if let Err(error) = self.storage.archive_replaced_track(saved.id, old_path).await {
                tracing::error!(track_id = %saved.id, %old_path, %error, "Could not archive replaced audio, leaving it in place");
            }
        }
        if self.storage.hls.config.warmup {
            for request in transcode::warmup_for(saved.id, &stored.content_hash, Some(saved.codec), saved.bitrate_kbps)
            {
                self.transcodes.try_enqueue_warmup(request);
            }
        }
        self.enrichment.try_enqueue(EnrichmentRequest { track: Some(saved.id), artists: saved.new_artists });
        Imported { id: saved.id, codec: saved.codec }
    }

    async fn check_and_save(
        &self,
        file_name: &str,
        stored: &StoredFile,
        format: AudioFormat,
        cover: Option<Vec<u8>>,
        mode: UploadMode,
        cleanup: Option<PartialUpload>,
    ) -> AppResult<Saved> {
        if stored.size_bytes == 0 {
            return Err(AppError::validation("The file is empty."));
        }
        let path = self
            .storage
            .existing(&stored.relative_path)
            .await
            .ok_or_else(|| AppError::internal(anyhow::anyhow!("The uploaded file could not be read back.")))?;

        let mut metadata =
            tokio::task::spawn_blocking(move || read_metadata(&path, format)).await.map_err(AppError::internal)??;
        let artwork = cover.or(metadata.cover.take());
        let mut tx = self.db.begin().await?;
        let saved = assemble(&mut tx, file_name, stored, metadata, format, mode).await?;
        let cover = if let Some(album_id) = saved.album_without_cover
            && let Some(cover) = PreparedCover::prepare(&self.storage, artwork).await?
        {
            // The album upsert holds the row lock until the track and cover commit together.
            sqlx::query!("UPDATE albums SET cover_path = $2 WHERE id = $1", album_id, cover.path())
                .execute(&mut *tx)
                .await?;
            Some(cover)
        } else {
            None
        };
        // A lost COMMIT acknowledgement can still mean the track was published.
        // Leave its files available once the transaction can become visible.
        if let Some(mut upload) = cleanup {
            upload.persist();
        }
        if let Some(mut cover) = cover {
            cover.persist();
        }
        tx.commit().await.map_err(|error| AppError::internal(UnconfirmedCommit(error)))?;
        Ok(saved)
    }
}

pub(crate) fn read_metadata(path: &std::path::Path, format: AudioFormat) -> AppResult<media::tags::AudioMetadata> {
    if formats::sniff_container(path).is_some_and(|actual| actual != format.extension) {
        return Err(AppError::validation("The file is not a {0} file despite its name.").arg(format.label()));
    }
    let metadata = media::tags::read(path)
        .ok_or_else(|| AppError::validation("The file is not a readable {0} file.").arg(format.label()))?;
    if metadata.duration_seconds <= 0 {
        return Err(AppError::validation("The file contains no audio stream."));
    }
    Ok(metadata)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_lost_commit_acknowledgement_has_an_uncertain_outcome() {
        let error = AppError::internal(UnconfirmedCommit(sqlx::Error::PoolClosed));
        let result = UploadResult::rejected(Uuid::nil(), "song.mp3", error, Lang::En);
        assert_eq!(result.failed[0].code, UploadFailureCode::OutcomeUnknown);
        assert!(result.uploaded.is_empty() && result.accepted_track_ids.is_empty());
    }
}
