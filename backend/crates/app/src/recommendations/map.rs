// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::HashMap;
use std::sync::Arc;

mod persistence;
pub(super) use persistence::prune;
#[cfg(all(test, feature = "integration-tests"))]
mod tests;

use reco::map::MapLayout;
use serde::{Deserialize, Serialize};
use serde_with::skip_serializing_none;
use sqlx::PgPool;
use tokio::sync::{Mutex, Notify};
use uuid::Uuid;

use super::index::EmbeddingIndex;
use super::{Recommendations, compute::ComputePool};
use crate::{AppResult, json};

#[derive(Clone, Default)]
struct Layout {
    points: Arc<MapLayout>,
    deferred: bool,
}

#[derive(Default)]
struct MapState {
    generation: u64,
    layout: Layout,
    building: bool,
}

#[derive(Clone, Default)]
pub struct MapCache(Arc<Mutex<MapState>>, MapProjection, Arc<Notify>);

#[derive(Clone, Copy, Debug, Default, Deserialize)]
pub enum MapProjection {
    #[default]
    #[serde(rename = "2d")]
    TwoD,
    #[serde(rename = "3d")]
    ThreeD,
}

#[skip_serializing_none]
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MapPointDto {
    pub id: Uuid,
    #[serde(serialize_with = "json::number")]
    pub x: f64,
    #[serde(serialize_with = "json::number")]
    pub y: f64,
    #[serde(serialize_with = "json::optional_number")]
    pub z: Option<f64>,
    pub title: String,
    pub artist: String,
    pub album_id: Option<Uuid>,
    pub has_cover: bool,
    pub genre: Option<String>,
    pub plays: i64,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LibraryMapDto {
    pub points: Vec<MapPointDto>,
    pub total_tracks: i64,
    pub updating: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub deferred_reason: Option<&'static str>,
}

struct PointTrack {
    id: Uuid,
    title: String,
    artist: String,
    album_id: Option<Uuid>,
    has_cover: bool,
    genre: Option<String>,
}

fn rounded(value: f32) -> f64 {
    (f64::from(value) * 10_000.0).round() / 10_000.0
}

impl MapCache {
    pub(super) fn new(projection: MapProjection) -> Self {
        Self(Arc::default(), projection, Arc::default())
    }

    async fn layout(&self, db: &PgPool, pool: &ComputePool, index: &EmbeddingIndex) -> (Layout, bool) {
        let mut state = self.0.lock().await;
        let library = index.library();
        let generation = library.generation;
        // Never replace a saved map with the startup placeholder.
        if generation == 0 || state.building {
            return (state.layout.clone(), true);
        }
        if state.generation >= generation {
            return (state.layout.clone(), false);
        }

        // Cold requests also return immediately. Only the background task
        // waits for a compute slot, and no cache guard spans that wait.
        state.building = true;
        let (cache, db, pool, index) = (self.clone(), db.clone(), pool.clone(), index.clone());
        tokio::spawn(async move {
            let current = || index.library().generation == generation;
            let built = persistence::build(&db, &pool, library, cache.1, current).await;
            let mut state = cache.0.lock().await;
            state.building = false;
            match built {
                Ok(Some(layout)) if current() => {
                    state.generation = generation;
                    state.layout = layout;
                }
                Ok(_) => {} // A newer index or another builder won the race.
                Err(error) => {
                    tracing::error!(?error, "Cannot rebuild music map; keeping the previous layout");
                }
            }
            cache.2.notify_waiters();
        });
        (state.layout.clone(), true)
    }
}

impl Recommendations {
    /// The recap needs geometry only, without loading every title and cover in the catalog.
    pub(crate) async fn recap_layout(&self) -> Arc<MapLayout> {
        if !self.enabled {
            return Arc::default();
        }
        // The story is fetched once. Give the background loader a short chance to
        // read persisted coordinates on cold start, without waiting for a full rebuild.
        let ready = self.map_3d.2.notified();
        let (layout, updating) = self.map_3d.layout(&self.db, &self.map_compute, &self.index).await;
        if updating
            && layout.points.is_empty()
            && self.index.library().generation != 0
            && tokio::time::timeout(std::time::Duration::from_millis(450), ready).await.is_ok()
        {
            return self.map_3d.0.lock().await.layout.points.clone();
        }
        layout.points
    }

    pub async fn map(&self, user: Uuid, projection: MapProjection) -> AppResult<LibraryMapDto> {
        let cache = match projection {
            MapProjection::TwoD => &self.map,
            MapProjection::ThreeD => &self.map_3d,
        };
        let (result, updating) = cache.layout(&self.db, &self.map_compute, &self.index).await;
        let deferred_reason = (result.deferred && !updating).then_some("tooLarge");
        let layout = result.points;
        if layout.is_empty() {
            let total_tracks = sqlx::query_scalar("SELECT count(*) FROM tracks").fetch_one(&self.db).await?;
            return Ok(LibraryMapDto { points: Vec::new(), total_tracks, updating, deferred_reason });
        }

        let tracks: HashMap<Uuid, PointTrack> = sqlx::query_as!(
            PointTrack,
            r#"SELECT t.id, t.title, ar.name AS artist, t.album_id, al.cover_path IS NOT NULL AS "has_cover!", g.name AS "genre?"
               FROM tracks t JOIN artists ar ON ar.id = t.artist_id
               LEFT JOIN albums al ON al.id = t.album_id LEFT JOIN genres g ON g.id = t.genre_id"#
        )
        .fetch_all(&self.db)
        .await?
        .into_iter()
        .map(|row| (row.id, row))
        .collect();
        let plays: HashMap<Uuid, i64> = sqlx::query!(
            r#"SELECT track_id, count(*) AS "count!" FROM listening_history WHERE user_id = $1 GROUP BY track_id"#,
            user
        )
        .fetch_all(&self.db)
        .await?
        .into_iter()
        .map(|row| (row.track_id, row.count))
        .collect();

        self.compute
            .run(move || {
                let mut points = Vec::with_capacity(layout.len());
                for (index, id) in layout.tracks.iter().enumerate() {
                    let Some(track) = tracks.get(id) else { continue };
                    let (x, y) = (layout.x[index], layout.y[index]);
                    points.push(MapPointDto {
                        id: *id,
                        x: rounded(x),
                        y: rounded(y),
                        z: layout.z.get(index).copied().map(rounded),
                        title: track.title.clone(),
                        artist: track.artist.clone(),
                        album_id: track.album_id,
                        has_cover: track.has_cover,
                        genre: track.genre.clone(),
                        plays: plays.get(id).copied().unwrap_or(0),
                    });
                }

                LibraryMapDto {
                    points,
                    total_tracks: i64::try_from(tracks.len()).unwrap_or(i64::MAX),
                    updating,
                    deferred_reason,
                }
            })
            .await
    }
}
