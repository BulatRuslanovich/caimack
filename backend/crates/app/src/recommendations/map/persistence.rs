// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::{HashMap, HashSet};
use std::sync::Arc;

use reco::map::{self, MapLayout};
use reco::snapshot::Snapshot;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use sqlx::PgPool;

use super::super::{compute::ComputePool, index::Library};
use super::{Layout, MapProjection};
use crate::{AppResult, text::hex_lower};

// Bump the corresponding version when projection semantics or the saved representation change.
const LAYOUT_VERSION_2D: u32 = 1;
const LAYOUT_VERSION_3D: u32 = 1;

#[derive(Serialize, Deserialize)]
struct SavedMap {
    layout: MapLayout,
    vectors: Vec<String>,
}

impl SavedMap {
    fn valid(&self, projection: MapProjection) -> bool {
        let count = self.layout.len();
        let expected_depths = match projection {
            MapProjection::TwoD => 0,
            MapProjection::ThreeD => count,
        };
        count == self.layout.x.len()
            && count == self.layout.y.len()
            && expected_depths == self.layout.z.len()
            && count == self.vectors.len()
            && self.layout.tracks.iter().collect::<HashSet<_>>().len() == count
            && [&self.layout.x, &self.layout.y, &self.layout.z]
                .into_iter()
                .flatten()
                .all(|v| v.is_finite() && (0.0..=1.0).contains(v))
    }

    fn anchors(&self, snapshot: &Snapshot, vectors: &[String]) -> MapLayout {
        let current: HashMap<_, _> = snapshot.metas().iter().zip(vectors).map(|(m, v)| (m.track_id, v)).collect();
        let mut anchors = MapLayout::default();
        for (row, id) in self.layout.tracks.iter().enumerate() {
            if current.get(id).is_some_and(|&hash| hash == &self.vectors[row]) {
                anchors.tracks.push(*id);
                anchors.x.push(self.layout.x[row]);
                anchors.y.push(self.layout.y[row]);
                if let Some(&z) = self.layout.z.get(row) {
                    anchors.z.push(z);
                }
            }
        }
        anchors
    }
}

fn fingerprints(snapshot: &Snapshot) -> Vec<String> {
    (0..snapshot.len())
        .map(|row| {
            let mut hash = Sha256::new();
            for value in snapshot.vector(row) {
                hash.update(value.to_le_bytes());
            }
            hex_lower(&hash.finalize())
        })
        .collect()
}

// Bound the dominant exact search, not the library size. Even a very
// large saved layout can accept a few new points or serve a cache hit.
const MAX_COMPARISONS: usize = 4096 * 4096;

fn prepare(
    snapshot: &Snapshot,
    projection: MapProjection,
    payload: Option<String>,
) -> AppResult<(Layout, Option<String>)> {
    let saved = payload.and_then(|payload| match serde_json::from_str::<SavedMap>(&payload) {
        Ok(saved) if saved.valid(projection) => Some(saved),
        _ => {
            tracing::warn!("Ignoring invalid persisted music map; rebuilding layout");
            None
        }
    });
    // A cold map with no saved anchors can be deferred before hashing the matrix.
    if saved.is_none() && map::neighbour_comparisons(snapshot.len(), 0) > MAX_COMPARISONS {
        return Ok((Layout { points: Arc::default(), deferred: true }, None));
    }
    let vectors = fingerprints(snapshot);
    let anchors = if let Some(saved) = saved {
        if saved.vectors == vectors
            && saved.layout.tracks.iter().copied().eq(snapshot.metas().iter().map(|m| m.track_id))
        {
            return Ok((Layout { points: Arc::new(saved.layout), deferred: false }, None));
        }
        saved.anchors(snapshot, &vectors)
    } else {
        MapLayout::default()
    };
    let comparisons = map::neighbour_comparisons(snapshot.len(), anchors.len());
    if comparisons > MAX_COMPARISONS {
        tracing::warn!(?projection, tracks = snapshot.len(), comparisons, "Music map build deferred");
        return Ok((Layout { points: Arc::new(anchors), deferred: true }, None));
    }
    let project = match projection {
        MapProjection::TwoD => map::layout,
        MapProjection::ThreeD => map::layout_3d,
    };
    let saved = SavedMap { layout: project(snapshot, Some(&anchors)), vectors };
    let payload = serde_json::to_string(&saved).map_err(crate::AppError::internal)?;
    Ok((Layout { points: Arc::new(saved.layout), deferred: false }, Some(payload)))
}

fn cache_key(projection: MapProjection) -> String {
    let version = match projection {
        MapProjection::TwoD => LAYOUT_VERSION_2D.to_string(),
        MapProjection::ThreeD => format!("3d:{LAYOUT_VERSION_3D}"),
    };
    format!("{version}:{}:{}", media::mert::MODEL_ID, media::mert::windows::STRATEGY)
}

pub(in crate::recommendations) async fn prune(db: &PgPool) -> sqlx::Result<()> {
    sqlx::query("DELETE FROM library_map_cache WHERE cache_key NOT IN ($1, $2)")
        .bind(cache_key(MapProjection::TwoD))
        .bind(cache_key(MapProjection::ThreeD))
        .execute(db)
        .await?;
    Ok(())
}

pub(super) async fn build(
    db: &PgPool,
    pool: &ComputePool,
    library: Arc<Library>,
    projection: MapProjection,
    current: impl Fn() -> bool,
) -> AppResult<Option<Layout>> {
    let started = std::time::Instant::now();
    let key = cache_key(projection);
    // Release the connection before waiting for a worker or decoding JSON.
    let saved: Option<(String, String)> =
        sqlx::query_as("SELECT xmin::text, payload::text FROM library_map_cache WHERE cache_key = $1")
            .bind(&key)
            .fetch_optional(db)
            .await?;
    let (revision, payload) = saved.unzip();
    let (layout, payload) = pool.run(move || prepare(&library.snapshot, projection, payload)).await??;
    if !current() {
        return Ok(None);
    }
    if let Some(payload) = payload {
        // Compare and swap the observed row, including the initially absent case.
        // An older builder must never overwrite a concurrent publication.
        let mut tx = db.begin().await?;
        let written = if let Some(revision) = revision {
            sqlx::query(
                "UPDATE library_map_cache SET payload=$2::jsonb, updated_at=now()
                         WHERE cache_key=$1 AND xmin::text=$3",
            )
            .bind(&key)
            .bind(payload)
            .bind(revision)
            .execute(&mut *tx)
            .await?
        } else {
            sqlx::query(
                "INSERT INTO library_map_cache(cache_key,payload) VALUES ($1,$2::jsonb)
                         ON CONFLICT (cache_key) DO NOTHING",
            )
            .bind(&key)
            .bind(payload)
            .execute(&mut *tx)
            .await?
        };
        if written.rows_affected() == 0 || !current() {
            tx.rollback().await?;
            return Ok(None);
        }
        tx.commit().await?;
        tracing::info!(
            ?projection,
            tracks = layout.points.len(),
            elapsed_ms = started.elapsed().as_millis() as u64,
            "Music map layout built and saved"
        );
    }
    Ok(Some(layout))
}
