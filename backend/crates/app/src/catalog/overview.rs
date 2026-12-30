// SPDX-License-Identifier: AGPL-3.0-only

use std::sync::Arc;
use std::time::Duration;

use serde::Serialize;
use sqlx::PgPool;
use tokio::sync::Mutex;
use tokio::time::Instant;
use uuid::Uuid;

use super::dto::{AlbumDto, ArtistDto, GenreDto, TrackDto};
use super::{albums, artists, genres, tracks};
use crate::AppResult;
use crate::storage::Storage;

const TOP_GENRE_COUNT: i64 = 8;
const STATS_TTL: Duration = Duration::from_secs(60);
const MAX_SECTION_SIZE: i64 = 50;

#[derive(Debug, Clone, Copy, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LibraryStats {
    pub track_count: i32,
    pub album_count: i32,
    pub total_duration_seconds: i64,
    pub total_bytes: i64,
    pub free_bytes: i64,
    pub favorite_count: i32,
}

#[derive(Clone, Copy)]
struct CatalogTotals {
    measured_at: Instant,
    tracks: i32,
    albums: i32,
    duration_seconds: i64,
    total_bytes: i64,
    free_bytes: i64,
}

#[derive(Clone, Default)]
pub struct StatsCache(Arc<Mutex<Option<CatalogTotals>>>);

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LibraryOverviewDto {
    pub stats: LibraryStats,
    pub recent_tracks: Vec<TrackDto>,
    pub recent_albums: Vec<AlbumDto>,
    pub recent_artists: Vec<ArtistDto>,
    pub top_genres: Vec<GenreDto>,
}

pub async fn overview(
    db: &PgPool,
    storage: &Storage,
    cache: &StatsCache,
    user: Uuid,
    section_size: i64,
) -> AppResult<LibraryOverviewDto> {
    let size = section_size.clamp(1, MAX_SECTION_SIZE);

    let mut track_query = tracks::select(user);
    track_query.push(" ORDER BY t.created_at DESC LIMIT ").push_bind(size);
    let mut album_query = albums::select();
    album_query.push(" ORDER BY a.created_at DESC LIMIT ").push_bind(size);

    let (stats, recent_tracks, recent_albums, recent_artists, top_genres) = tokio::try_join!(
        stats(db, storage, cache, user),
        tracks::fetch(db, track_query),
        albums::fetch(db, album_query),
        artists::fetch_where(db, |_| {}, "a.created_at DESC", size),
        genres::top(db, TOP_GENRE_COUNT),
    )?;

    Ok(LibraryOverviewDto { stats, recent_tracks, recent_albums, recent_artists, top_genres })
}

pub async fn stats(db: &PgPool, storage: &Storage, cache: &StatsCache, user: Uuid) -> AppResult<LibraryStats> {
    let totals = catalog_totals(db, storage, cache).await?;
    let favorite_count =
        sqlx::query_scalar!(r#"SELECT count(*)::int AS "count!" FROM favorites WHERE user_id = $1"#, user)
            .fetch_one(db)
            .await?;
    Ok(LibraryStats {
        track_count: totals.tracks,
        album_count: totals.albums,
        total_duration_seconds: totals.duration_seconds,
        total_bytes: totals.total_bytes,
        free_bytes: totals.free_bytes,
        favorite_count,
    })
}

async fn catalog_totals(db: &PgPool, storage: &Storage, cache: &StatsCache) -> AppResult<CatalogTotals> {
    // Let concurrent requests share one refresh. Waiters hold no pool connections.
    let mut entry = cache.0.lock().await;
    if let Some(cached) = entry.filter(|totals| totals.measured_at.elapsed() < STATS_TTL) {
        return Ok(cached);
    }

    let row = sqlx::query!(
        r#"SELECT COUNT(*)::int AS "tracks!",
                  (SELECT COUNT(*) FROM albums)::int AS "albums!",
                  COALESCE(SUM(duration_seconds), 0)::bigint AS "duration_seconds!",
                  COALESCE(SUM(file_size), 0)::bigint AS "total_bytes!"
           FROM tracks"#
    )
    .fetch_one(db)
    .await?;

    let stats = CatalogTotals {
        measured_at: Instant::now(),
        tracks: row.tracks,
        albums: row.albums,
        duration_seconds: row.duration_seconds,
        total_bytes: row.total_bytes,
        free_bytes: i64::try_from(storage.available_bytes().await.unwrap_or(0)).unwrap_or(i64::MAX),
    };
    *entry = Some(stats);
    Ok(stats)
}
