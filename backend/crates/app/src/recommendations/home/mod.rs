// SPDX-License-Identifier: AGPL-3.0-only

mod mix;
mod shelves;

use std::collections::{HashMap, HashSet};

use serde::Serialize;
use serde_with::skip_serializing_none;
use uuid::Uuid;

use self::shelves::Hydrated;
use super::{ReasonDto, Recommendations};
use crate::AppResult;
use crate::catalog::dto::{AlbumDto, ArtistDto, TrackDto};
use crate::catalog::overview::{self, LibraryStats, StatsCache};
use crate::catalog::{albums, tracks};
use crate::library::history;
use crate::library::playlists::{self, PlaylistDto};
use crate::paging::PageRequest;
use crate::storage::Storage;

pub use self::mix::{HomeMixDto, MixKind};

const MINIMUM_BLOCK: usize = 4;
const MINIMUM_HERO: usize = 5;
const HERO_TRACKS: usize = 20;
const MOSAIC: i64 = 4;
const QUICK_PLACES: usize = 5;
const QUICK_PLAYLISTS: usize = 2;
const SHELF_PRIORITY: [&str; 3] = ["forYou", "becauseYouListened", "discover"];

#[derive(Debug, Clone, Copy, Serialize)]
pub enum Layout {
    Shelf,
    Hero,
    Tile,
    QuickTiles,
    Grid,
    Circles,
}

#[derive(Debug, Clone, Copy, Serialize)]
pub enum Zone {
    Lead,
    Quick,
    Browse,
}

#[skip_serializing_none]
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HomeBlockDto {
    pub key: String,
    pub base_key: String,
    pub layout: Layout,
    pub zone: Zone,
    pub reason: Option<ReasonDto>,
    pub tracks: Option<Vec<TrackDto>>,
    pub albums: Option<Vec<AlbumDto>>,
    pub artists: Option<Vec<ArtistDto>>,
    pub playlists: Option<Vec<PlaylistDto>>,
    pub total_count: Option<i64>,
}

impl HomeBlockDto {
    fn new(key: &str, layout: Layout, zone: Zone) -> Self {
        Self {
            key: key.to_owned(),
            base_key: key.to_owned(),
            layout,
            zone,
            reason: None,
            tracks: None,
            albums: None,
            artists: None,
            playlists: None,
            total_count: None,
        }
    }

    fn tracks(key: &str, layout: Layout, tracks: Vec<TrackDto>) -> Option<Self> {
        (tracks.len() >= MINIMUM_BLOCK).then(|| Self { tracks: Some(tracks), ..Self::new(key, layout, Zone::Browse) })
    }
}

#[derive(Debug, Serialize)]
pub struct HomeFeedDto {
    pub blocks: Vec<HomeBlockDto>,
    pub stats: LibraryStats,
}

impl Recommendations {
    pub async fn feed(
        &self,
        storage: &Storage,
        stats: &StatsCache,
        user: Uuid,
        section_size: i64,
    ) -> AppResult<HomeFeedDto> {
        let size = section_size.clamp(1, 50);

        let (stats, recently_added, recently_played, favorites, new_albums, own_playlists) = tokio::try_join!(
            overview::stats(&self.db, storage, stats, user),
            self.recently_added(user, size),
            self.recently_played(user, size),
            self.favorites(user, size.min(MOSAIC)),
            self.new_albums(size),
            self.own_playlists(user, size),
        )?;
        if recently_added.is_empty() {
            return Ok(HomeFeedDto { blocks: vec![], stats });
        }

        let quick_places = quick_places(&recently_played);
        let quick_album_ids: Vec<Uuid> = quick_places.iter().filter_map(|track| track.album_id).collect();
        let personalized = async {
            if !self.enabled {
                return Ok((vec![], vec![]));
            }
            let listener = self.listeners.get(&self.db, user).await?;
            let shelf_size = usize::try_from(size).unwrap_or(reco::shelves::SHELF_SIZE).min(reco::shelves::SHELF_SIZE);
            tokio::try_join!(self.personal_shelves(user, &listener, shelf_size), self.daily_mix_for(user, &listener))
        };
        let ((personal, mix), mut quick_albums) = tokio::try_join!(personalized, self.albums_by_ids(&quick_album_ids))?;

        let (artist_shelf, track_shelves) = arrange(personal);
        let mut track_shelves = track_shelves.into_iter();
        let quick_playlists: Vec<PlaylistDto> = own_playlists.iter().take(QUICK_PLAYLISTS).cloned().collect();

        let blocks: Vec<Option<HomeBlockDto>> = vec![
            (mix.len() >= MINIMUM_HERO).then(|| HomeBlockDto {
                total_count: Some(i64::try_from(mix.len()).unwrap_or(i64::MAX)),
                tracks: Some(mix.iter().take(HERO_TRACKS).cloned().collect()),
                ..HomeBlockDto::new("dailyMix", Layout::Hero, Zone::Lead)
            }),
            (stats.favorite_count > 0).then(|| HomeBlockDto {
                total_count: Some(i64::from(stats.favorite_count)),
                tracks: Some(favorites),
                ..HomeBlockDto::new("favorites", Layout::Tile, Zone::Quick)
            }),
            (!quick_places.is_empty() || !quick_playlists.is_empty()).then(|| HomeBlockDto {
                tracks: Some(
                    quick_places.iter().filter(|track| track.album_id.is_none()).map(|&track| track.clone()).collect(),
                ),
                albums: Some(quick_album_ids.iter().filter_map(|id| quick_albums.remove(id)).collect()),
                playlists: Some(quick_playlists),
                ..HomeBlockDto::new("quickTiles", Layout::QuickTiles, Zone::Quick)
            }),
            (new_albums.len() >= MINIMUM_BLOCK).then(|| HomeBlockDto {
                albums: Some(new_albums),
                ..HomeBlockDto::new("newAlbums", Layout::Shelf, Zone::Browse)
            }),
            artist_shelf.map(Hydrated::block),
            HomeBlockDto::tracks("newArrivals", Layout::Grid, recently_added),
            track_shelves.next().map(Hydrated::block),
            (!own_playlists.is_empty()).then(|| HomeBlockDto {
                playlists: Some(own_playlists),
                ..HomeBlockDto::new("yourPlaylists", Layout::Shelf, Zone::Browse)
            }),
            track_shelves.next().map(Hydrated::block),
            track_shelves.next().map(Hydrated::block),
        ];
        Ok(HomeFeedDto { blocks: blocks.into_iter().flatten().collect(), stats })
    }

    async fn recently_added(&self, user: Uuid, size: i64) -> AppResult<Vec<TrackDto>> {
        let mut query = tracks::select(user);
        query.push(" ORDER BY t.created_at DESC LIMIT ").push_bind(size);
        tracks::fetch(&self.db, query).await
    }

    async fn recently_played(&self, user: Uuid, size: i64) -> AppResult<Vec<TrackDto>> {
        let page = PageRequest::new(Some(1), Some(i32::try_from(size).unwrap_or(50)));
        history::recent_items(&self.db, user, page).await
    }

    async fn favorites(&self, user: Uuid, size: i64) -> AppResult<Vec<TrackDto>> {
        let mut query = tracks::select(user);
        query
            .push(" JOIN favorites fav ON fav.track_id = t.id AND fav.user_id = ")
            .push_bind(user)
            .push(" ORDER BY fav.created_at DESC LIMIT ")
            .push_bind(size);
        tracks::fetch(&self.db, query).await
    }

    async fn new_albums(&self, size: i64) -> AppResult<Vec<AlbumDto>> {
        let mut query = albums::select();
        query.push(" ORDER BY a.created_at DESC LIMIT ").push_bind(size);
        albums::fetch(&self.db, query).await
    }

    async fn albums_by_ids(&self, ids: &[Uuid]) -> AppResult<HashMap<Uuid, AlbumDto>> {
        if ids.is_empty() {
            return Ok(HashMap::new());
        }
        let mut query = albums::select();
        query.push(" WHERE a.id = ANY(").push_bind(ids.to_vec()).push(")");
        Ok(albums::fetch(&self.db, query).await?.into_iter().map(|album| (album.id, album)).collect())
    }

    async fn own_playlists(&self, user: Uuid, size: i64) -> AppResult<Vec<PlaylistDto>> {
        let mut query = playlists::select();
        query.push(" WHERE p.user_id = ").push_bind(user).push(" ORDER BY p.updated_at DESC LIMIT ").push_bind(size);
        playlists::fetch(&self.db, query).await
    }
}

fn quick_places(recently_played: &[TrackDto]) -> Vec<&TrackDto> {
    let mut seen = HashSet::new();
    recently_played.iter().filter(|track| seen.insert(track.album_id.unwrap_or(track.id))).take(QUICK_PLACES).collect()
}

fn arrange(personal: Vec<Hydrated>) -> (Option<Hydrated>, Vec<Hydrated>) {
    let mut artist_shelf = None;
    let mut track_shelves = Vec::new();
    for shelf in personal.into_iter().filter(|shelf| shelf.count() >= MINIMUM_BLOCK) {
        if shelf.shelf.base_key() == "artistsForYou" {
            artist_shelf.get_or_insert(shelf);
        } else {
            track_shelves.push(shelf);
        }
    }
    track_shelves.sort_by_key(|shelf| SHELF_PRIORITY.iter().position(|key| *key == shelf.shelf.base_key()));
    (artist_shelf, track_shelves)
}

#[cfg(all(test, feature = "integration-tests"))]
#[sqlx::test(migrations = "../../../db/migrations")]
async fn feed_without_personal_shelves_skips_the_listener(db: sqlx::PgPool) -> anyhow::Result<()> {
    let user = Uuid::now_v7();
    sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES ($1,'listener','unused',now())")
        .bind(user)
        .execute(&db)
        .await?;
    let directory = tempfile::tempdir()?;
    let storage = Storage::open(directory.path())?;
    let mut recommendations = Recommendations::new(db.clone());
    // Make any listener load fail, even if it would otherwise return an empty profile.
    sqlx::query("ALTER TABLE taste_rules RENAME TO unavailable_rules").execute(&db).await?;
    let empty = recommendations.feed(&storage, &StatsCache::default(), user, 20).await?;
    assert!(empty.blocks.is_empty());

    sqlx::raw_sql(
        "INSERT INTO artists(id,name,normalized_name,created_at) VALUES (md5('artist')::uuid,'Artist','artist',now());
         INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,
                            original_file_name,mime_type,file_size,content_hash,created_at)
         SELECT md5(i::text)::uuid,'Song','song',md5('artist')::uuid,180,i||'.mp3',i||'.mp3','audio/mpeg',1,md5(i::text),now()
         FROM generate_series(1,8) i;"
    ).execute(&db).await?;
    recommendations.enabled = false;
    let cache = StatsCache::default();
    let feed = recommendations.feed(&storage, &cache, user, 20).await?;
    assert_eq!(feed.blocks.iter().map(|block| block.key.as_str()).collect::<Vec<_>>(), ["newArrivals"]);
    assert_eq!(feed.stats.track_count, 8);
    sqlx::query("INSERT INTO favorites(user_id,track_id,created_at) SELECT $1,id,now() FROM tracks")
        .bind(user)
        .execute(&db)
        .await?;
    let feed = recommendations.feed(&storage, &cache, user, 20).await?;
    let favorites = feed.blocks.iter().find(|block| block.key == "favorites").expect("favorites tile");
    assert_eq!(feed.stats.favorite_count, 8);
    assert_eq!(favorites.total_count, Some(8));
    assert_eq!(favorites.tracks.as_ref().map(Vec::len), Some(4));
    let other = overview::stats(&db, &storage, &cache, Uuid::now_v7()).await?;
    assert_eq!(other.favorite_count, 0);
    assert_eq!(other.track_count, 8);
    Ok(())
}
