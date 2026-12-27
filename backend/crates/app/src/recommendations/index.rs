// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, RwLock};
use std::time::{Duration, Instant};

use futures_util::TryStreamExt;
use media::mert;
use reco::snapshot::{self, Snapshot, TrackMeta};
use sqlx::{PgConnection, PgPool};
use tokio::sync::Notify;
use tokio_util::sync::CancellationToken;
use uuid::Uuid;

use super::sound::{self, SoundAlikes};

const CHECK_EVERY: Duration = Duration::from_secs(60);

#[derive(Debug, Default)]
pub struct Library {
    pub generation: u64,
    pub snapshot: Snapshot,
}

#[derive(Default)]
struct Published {
    library: Arc<Library>,
    revision: String,
}

#[derive(Clone)]
pub struct EmbeddingIndex {
    current: Arc<RwLock<Published>>,
    reload: Arc<Notify>,
    analysis_finished: Arc<Notify>,
    generation: Arc<AtomicU64>,
    pub sound: SoundAlikes,
}

impl Default for EmbeddingIndex {
    fn default() -> Self {
        Self {
            current: Arc::default(),
            reload: Arc::new(Notify::new()),
            analysis_finished: Arc::new(Notify::new()),
            generation: Arc::new(AtomicU64::new(0)),
            sound: SoundAlikes::default(),
        }
    }
}

impl EmbeddingIndex {
    pub fn library(&self) -> Arc<Library> {
        Arc::clone(&self.current.read().unwrap_or_else(std::sync::PoisonError::into_inner).library)
    }

    /// The background index can catch up after the database transaction has
    /// already committed. Status must observe that publication without a scan.
    pub fn published_revision(&self) -> String {
        self.current.read().unwrap_or_else(std::sync::PoisonError::into_inner).revision.clone()
    }

    pub fn request_reload(&self) {
        self.reload.notify_one();
    }

    // During a long pass only the periodic check publishes progress. Check
    // once more at completion, even if the last batch was smaller than 16.
    pub(crate) fn analysis_finished(&self) {
        self.analysis_finished.notify_one();
    }

    #[cfg(all(test, feature = "integration-tests"))]
    pub(super) fn publish(&self, snapshot: Snapshot) {
        self.publish_revision(snapshot, String::new());
    }

    fn publish_revision(&self, snapshot: Snapshot, revision: String) {
        let library = Library { generation: self.generation.fetch_add(1, Ordering::Relaxed) + 1, snapshot };
        let mut current = self.current.write().unwrap_or_else(std::sync::PoisonError::into_inner);
        *current = Published { library: Arc::new(library), revision };
    }
}

#[derive(Debug, PartialEq, Eq, serde::Serialize)]
struct Signature {
    revision: i64,
    recording_revision: i64,
    vectors: i64,
    fingerprint: Option<i64>,
}

// Keep the checked SQL for online and offline reads on the same model,
// strategies and source revision. The caller joins embeddings e to tracks t.
macro_rules! current_embeddings {
    ($select:tt, $suffix:tt $(, $extra:expr)* $(,)?) => {
        sqlx::query!(
            $select + " WHERE e.succeeded AND e.model_id = $1 AND e.strategy IN ($2, $4) AND e.dimension = $3
                          AND e.source_hash = t.content_hash " + $suffix,
            media::mert::MODEL_ID,
            media::mert::windows::STRATEGY,
            media::mert::DIMENSION as i32,
            media::mert::windows::LEGACY_STRATEGY,
            $($extra,)*
        )
    };
}
pub(crate) use current_embeddings;

// Hash row versions without reading the TOASTed vectors. A late commit can
// change an existing embedding without changing count or max(analyzed_at).
async fn signature(db: impl sqlx::PgExecutor<'_>) -> sqlx::Result<Signature> {
    let row = current_embeddings!(
        r#"SELECT last_value AS "revision!", recording_revision AS "recording_revision!",
                  v.vectors AS "vectors!", v.fingerprint
           FROM catalog_revision CROSS JOIN (
               SELECT count(*) AS vectors,
                      bit_xor(hash_record_extended(ROW(e.track_id, e.xmin, c.tempo_bpm, c.musical_key, c.loudness_lufs), 0)) AS fingerprint
               FROM track_embeddings e JOIN tracks t ON t.id = e.track_id
               LEFT JOIN track_cues c ON c.track_id = t.id AND c.source_hash = t.content_hash AND c.version = $5 AND c.succeeded"#,
        ") v",
        media::cues::VERSION
    ).fetch_one(db).await?;
    Ok(Signature {
        revision: row.revision,
        recording_revision: row.recording_revision,
        vectors: row.vectors,
        fingerprint: row.fingerprint,
    })
}

async fn read_snapshot(db: &PgPool, previous: Option<&Signature>) -> crate::AppResult<Option<(Signature, Snapshot)>> {
    // The reservation and the stream must see the same rows during backfill.
    let mut tx = db.begin().await?;
    sqlx::query("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY").execute(&mut *tx).await?;
    let current = signature(&mut *tx).await?;
    if previous == Some(&current) {
        tx.commit().await?;
        return Ok(None);
    }
    let count = usize::try_from(current.vectors).map_err(crate::AppError::internal)?;
    let snapshot = if count == 0 { Snapshot::default() } else { load_rows(&mut tx, count).await? };
    tx.commit().await?;
    Ok(Some((current, snapshot)))
}

pub async fn load(db: &PgPool) -> crate::AppResult<Snapshot> {
    Ok(read_snapshot(db, None).await?.map(|(_, snapshot)| snapshot).unwrap_or_default())
}

async fn load_rows(db: &mut PgConnection, count: usize) -> crate::AppResult<Snapshot> {
    let matrix_bytes = count
        .checked_mul(mert::DIMENSION * size_of::<f32>())
        .ok_or_else(|| anyhow::anyhow!("Recommendation matrix size overflow"))?;
    tracing::info!(count, matrix_bytes, "Allocating recommendation matrix");
    let mut snapshot = Snapshot::try_with_capacity(mert::DIMENSION, count).map_err(crate::AppError::internal)?;
    let mut rows = current_embeddings!(
        r#"SELECT e.track_id, e.vector, t.artist_id, t.album_id, t.genre_id, t.duration_seconds, t.year,
                  t.created_at, t.content_hash, t.title, ar.name AS artist_name,
                  COALESCE(s.popularity_score, 0) AS "popularity!",
                  c.tempo_bpm AS "tempo_bpm?", c.musical_key AS "musical_key?", c.loudness_lufs AS "loudness_lufs?",
                  ARRAY(SELECT ta.artist_id FROM track_artists ta WHERE ta.track_id = t.id ORDER BY ta.position) AS "credits!"
           FROM track_embeddings e
           JOIN tracks t ON t.id = e.track_id
           JOIN artists ar ON ar.id = t.artist_id
           LEFT JOIN track_stats s ON s.track_id = t.id
           LEFT JOIN track_cues c ON c.track_id = t.id AND c.source_hash = t.content_hash AND c.version = $5 AND c.succeeded"#,
        "ORDER BY e.track_id",
        media::cues::VERSION
    )
    .fetch(db);
    while let Some(row) = rows.try_next().await? {
        let mut artists = vec![row.artist_id];
        artists.extend(row.credits.into_iter().filter(|&artist| artist != row.artist_id));
        let meta = TrackMeta {
            track_id: row.track_id,
            artists,
            album_id: row.album_id,
            genre_id: row.genre_id,
            duration_seconds: row.duration_seconds,
            year: row.year,
            added_at: row.created_at.timestamp(),
            #[expect(clippy::cast_possible_truncation, reason = "a share in [0, 1]")]
            popularity: row.popularity as f32,
            content_hash: row.content_hash,
            song_key: snapshot::song_key(&row.artist_name, &row.title),
            #[expect(clippy::cast_possible_truncation, reason = "a tempo in BPM")]
            tempo_bpm: row.tempo_bpm.map(|bpm| bpm as f32),
            musical_key: row.musical_key.and_then(|key| u8::try_from(key).ok()),
            #[expect(clippy::cast_possible_truncation, reason = "a loudness in LUFS")]
            loudness_lufs: row.loudness_lufs.map(|lufs| lufs as f32),
        };
        snapshot.push(meta, row.vector);
    }
    Ok(snapshot)
}

// Only the radio anchor and its short list need section vectors. Match
// both the live file and the generation held by this request.
pub(crate) async fn radio_sections(
    db: &PgPool,
    snapshot: &Snapshot,
    ids: &[Uuid],
) -> sqlx::Result<HashMap<Uuid, Vec<f32>>> {
    let mut rows = sqlx::query!(
        r#"SELECT e.track_id, e.source_hash, e.radio_sections AS "sections!"
           FROM track_embeddings e JOIN tracks t ON t.id = e.track_id
           WHERE e.track_id = ANY($1) AND e.succeeded AND e.model_id = $2 AND e.strategy = $3
             AND e.dimension = $4 AND e.source_hash = t.content_hash AND e.radio_sections IS NOT NULL
             AND cardinality(e.radio_sections) BETWEEN $4 * 2 AND $4 * 4"#,
        ids,
        mert::MODEL_ID,
        mert::windows::STRATEGY,
        mert::DIMENSION as i32
    )
    .fetch(db);
    let mut sections = HashMap::new();
    while let Some(row) = rows.try_next().await? {
        if let Some(i) = snapshot.row_of(row.track_id)
            && snapshot.meta(i).content_hash == row.source_hash
        {
            sections.insert(row.track_id, row.sections);
        }
    }
    Ok(sections)
}

async fn refresh(
    db: &PgPool,
    index: &EmbeddingIndex,
    last: &mut Option<Signature>,
    forced: bool,
) -> crate::AppResult<()> {
    let started = Instant::now();
    let previous = if forced { None } else { last.as_ref() };
    let Some((current, mut snapshot)) = read_snapshot(db, previous).await? else { return Ok(()) };
    let matches = index.sound.for_snapshot(db, current.recording_revision).await?;
    let dismissed = sound::dismissed(db).await?;
    // The local generation counter restarts with the process. Use the actual
    // inputs instead, including forced reloads after duplicate dismissals.
    let mut pairs: Vec<_> = dismissed.iter().copied().collect();
    pairs.sort_unstable();
    let revision = crate::sync::hash(&serde_json::to_vec(&(&current, pairs)).map_err(crate::AppError::internal)?);
    let (count, dimension) = (snapshot.len(), snapshot.dimension());
    let index = index.clone();
    tokio::task::spawn_blocking(move || {
        snapshot.set_sound_alikes(&sound::groups(&matches, &dismissed));
        index.publish_revision(snapshot, revision);
    })
    .await
    .map_err(crate::AppError::internal)?;
    *last = Some(current);
    tracing::info!(
        tracks = count,
        dimension,
        elapsed_ms = started.elapsed().as_millis() as u64,
        "Recommendation index rebuilt"
    );
    Ok(())
}

pub fn spawn(db: PgPool, index: EmbeddingIndex, cancel: CancellationToken) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        let mut last = None;
        let mut forced = true;
        loop {
            if let Err(error) = refresh(&db, &index, &mut last, forced).await {
                // A failed forced reload can have the same signature as the
                // last publication (for example after dismissing duplicates).
                last = None;
                tracing::error!(error = %format!("{error:#}"), retry_after_secs = CHECK_EVERY.as_secs(), "Cannot rebuild recommendation index; keeping the previous index");
            }
            tokio::select! {
                () = cancel.cancelled() => return,
                () = index.reload.notified() => forced = true,
                () = index.analysis_finished.notified() => forced = false,
                () = tokio::time::sleep(CHECK_EVERY) => forced = false,
            }
        }
    })
}

#[cfg(all(test, feature = "integration-tests"))]
mod tests;
