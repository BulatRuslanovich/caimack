// SPDX-License-Identifier: AGPL-3.0-only

use serde::Serialize;
use serde_with::skip_serializing_none;
use sqlx::{PgPool, Postgres, QueryBuilder};
use uuid::Uuid;

use super::dto::{AlbumDto, ArtistDto, GenreDto, TrackDto};
use super::{albums, artists, genres, tracks};
use crate::AppResult;
use crate::library::playlists::{self, PlaylistDto};
use crate::paging::{PageRequest, Paged};
use crate::text::normalize_key;

const MINIMUM_SEARCH_LENGTH: usize = 2;
const MAX_LIMIT: i64 = 50;
const POPULAR_LIMIT: i64 = 12;

#[derive(Debug, Clone)]
pub struct SearchTerm {
    pub value: String,
    pub pattern: String,
    key: String,
}

impl SearchTerm {
    pub fn for_filter(query: Option<&str>) -> Option<Self> {
        let value = normalize_key(query.unwrap_or_default());
        if value.is_empty() {
            return None;
        }
        let key = search_key(&value);
        Some(Self { pattern: pattern(&key), key, value })
    }

    pub fn for_search(query: Option<&str>) -> Option<Self> {
        Self::for_filter(query).filter(|term| term.value.chars().count() >= MINIMUM_SEARCH_LENGTH)
    }
}

fn pattern(value: &str) -> String {
    let escaped = value.replace('\\', "\\\\").replace('%', "\\%").replace('_', "\\_");
    format!("%{escaped}%")
}

// Keep in sync with catalog_search_key. Only search folds punctuation,
// never change the identity keys used by imports or duplicate detection.
fn search_key(value: &str) -> String {
    let folded = value.replace('ё', "е");
    let parts: Vec<_> = folded
        .split(|c: char| c.is_whitespace() || ".,():;–—‐‑−[]{}-".contains(c))
        .filter(|s| !s.is_empty())
        .map(|s| if matches!(s, "ft" | "featuring") { "feat" } else { s })
        .collect();
    if parts.is_empty() { value.to_owned() } else { parts.join(" ") }
}

fn push_like(query: &mut QueryBuilder<Postgres>, column: &str, term: &SearchTerm) {
    query.push(column).push(" LIKE ").push_bind(term.pattern.clone()).push(" ESCAPE '\\'");
}

pub fn push_album_match(query: &mut QueryBuilder<Postgres>, term: &SearchTerm) {
    query.push("(");
    catalog_match(query, "catalog_search_key(a.normalized_title)", term);
    query.push(" OR ");
    catalog_match(query, "catalog_search_key(ar.normalized_name)", term);
    query.push(")");
}

pub fn push_artist_match(query: &mut QueryBuilder<Postgres>, term: &SearchTerm) {
    catalog_match(query, "catalog_search_key(a.normalized_name)", term);
}

fn catalog_match(query: &mut QueryBuilder<Postgres>, key: &str, term: &SearchTerm) {
    query.push("(");
    push_like(query, key, term);
    let len = term.key.chars().count();
    if (5..=32).contains(&len) && term.key.chars().all(char::is_alphanumeric) {
        // A single edit leaves either end intact. Leave a gap for swaps in
        // the middle and use anchored LIKE so the trigram indexes can help.
        let n = (len - 1) / 2;
        let prefix: String = term.key.chars().take(n).collect();
        let suffix: String = term.key.chars().skip(len - n).collect();
        query
            .push(" OR ((")
            .push(key)
            .push(" LIKE ")
            .push_bind(format!("{prefix}%"))
            .push(" OR ")
            .push(key)
            .push(" LIKE ")
            .push_bind(format!("%{suffix}"))
            .push(") AND catalog_near_match(")
            .push(key)
            .push(", ")
            .push_bind(term.key.clone())
            .push("))");
    }
    query.push(")");
}

pub fn push_track_match(query: &mut QueryBuilder<Postgres>, term: &SearchTerm) {
    // Collect indexed IDs first. The semi-join returns a track just once,
    // even when its title, primary artist and a guest all match.
    query.push("t.id IN (WITH credits AS MATERIALIZED (SELECT id FROM artists WHERE ");
    catalog_match(query, "catalog_search_key(normalized_name)", term);
    query.push(") SELECT id FROM tracks WHERE ");
    catalog_match(query, "search_title", term);
    query.push(
        " UNION ALL SELECT t1.id FROM credits JOIN tracks t1 ON t1.artist_id = credits.id
        UNION ALL SELECT ta.track_id FROM credits JOIN track_artists ta ON ta.artist_id = credits.id
        UNION ALL SELECT t2.id FROM albums a2 JOIN tracks t2 ON t2.album_id = a2.id WHERE ",
    );
    catalog_match(query, "catalog_search_key(a2.normalized_title)", term);
    query.push(" UNION ALL SELECT t3.id FROM genres g3 JOIN tracks t3 ON t3.genre_id = g3.id WHERE ");
    catalog_match(query, "catalog_search_key(g3.normalized_name)", term);
    query.push(")");
}

fn rank(column: &str, term: &SearchTerm, query: &mut QueryBuilder<Postgres>) {
    query.push("CASE WHEN ").push(column).push(" = ").push_bind(term.value.clone()).push(" THEN -1 ELSE search_rank(");
    query.push("catalog_search_key(").push(column).push(")");
    query.push(", ").push_bind(term.key.clone()).push(") END");
}

#[derive(Debug, Clone, Copy, Serialize, PartialEq, Eq)]
pub enum SearchResultKind {
    Artist,
    Album,
    Track,
    Genre,
}

#[skip_serializing_none]
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchTopResult {
    pub kind: SearchResultKind,
    pub artist: Option<ArtistDto>,
    pub album: Option<AlbumDto>,
    pub track: Option<TrackDto>,
    pub genre: Option<GenreDto>,
}

#[skip_serializing_none]
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchResult {
    pub artists: Vec<ArtistDto>,
    pub albums: Vec<AlbumDto>,
    pub tracks: Vec<TrackDto>,
    pub genres: Vec<GenreDto>,
    pub playlists: Vec<PlaylistDto>,
    pub top: Option<SearchTopResult>,
}

#[derive(Debug, Serialize)]
pub struct PopularSearch {
    pub tracks: Vec<TrackDto>,
    pub albums: Vec<AlbumDto>,
    pub artists: Vec<ArtistDto>,
}

pub async fn popular(db: &PgPool, user: Uuid) -> AppResult<PopularSearch> {
    // History is written for qualifying listens, including those synced from offline devices.
    let (track_ids, album_ids, artist_ids) = sqlx::query_as::<_, (Vec<Uuid>, Vec<Uuid>, Vec<Uuid>)>(
        "WITH track_plays AS (SELECT track_id, count(*) AS plays FROM listening_history GROUP BY track_id),
              album_plays AS (
                  SELECT t.album_id, sum(p.plays) AS plays FROM track_plays p JOIN tracks t ON t.id = p.track_id
                  WHERE t.album_id IS NOT NULL GROUP BY t.album_id
              ), artist_plays AS (
                  SELECT COALESCE(ta.artist_id, t.artist_id) AS artist_id, sum(p.plays) AS plays
                  FROM track_plays p JOIN tracks t ON t.id = p.track_id
                  LEFT JOIN track_artists ta ON ta.track_id = t.id GROUP BY COALESCE(ta.artist_id, t.artist_id)
              )
         SELECT ARRAY(SELECT t.id FROM tracks t LEFT JOIN track_plays p ON p.track_id = t.id
                      ORDER BY p.plays DESC NULLS LAST, t.title, t.id LIMIT $1),
                ARRAY(SELECT a.id FROM albums a LEFT JOIN album_plays p ON p.album_id = a.id
                      ORDER BY p.plays DESC NULLS LAST, a.title, a.id LIMIT $1),
                ARRAY(SELECT a.id FROM artists a LEFT JOIN artist_plays p ON p.artist_id = a.id
                      ORDER BY p.plays DESC NULLS LAST, a.name, a.id LIMIT $1)",
    )
    .bind(POPULAR_LIMIT)
    .fetch_one(db)
    .await?;

    let mut album_query = albums::select();
    album_query.push(" JOIN unnest(").push_bind(album_ids).push(
        "::uuid[]) WITH ORDINALITY AS ranked(id, position)
        ON a.id = ranked.id ORDER BY ranked.position",
    );
    let (tracks, albums, artists) = tokio::try_join!(
        tracks::lookup(db, user, &track_ids),
        albums::fetch(db, album_query),
        artists::fetch_where(
            db,
            |query| {
                query.push(" JOIN unnest(").push_bind(&artist_ids).push(
                    "::uuid[]) WITH ORDINALITY AS ranked(id, position)
                    ON a.id = ranked.id",
                );
            },
            "ranked.position",
            POPULAR_LIMIT,
        ),
    )?;
    Ok(PopularSearch { tracks, albums, artists })
}

pub async fn search(db: &PgPool, user: Uuid, query: Option<&str>, limit: i64) -> AppResult<SearchResult> {
    let Some(term) = SearchTerm::for_search(query) else {
        return Ok(SearchResult {
            artists: vec![],
            albums: vec![],
            tracks: vec![],
            genres: vec![],
            playlists: vec![],
            top: None,
        });
    };
    let limit = limit.clamp(1, MAX_LIMIT);
    let query = |kind: SearchResultKind, mut query: QueryBuilder<Postgres>| {
        kind.filter(&mut query, &term);
        query.push(" ORDER BY ");
        kind.order(&mut query, &term);
        query.push(" LIMIT ").push_bind(limit);
        query
    };
    use SearchResultKind::*;
    let artists: Vec<ArtistDto> =
        query(Artist, QueryBuilder::new(artists::ARTIST_SELECT)).build_query_as().fetch_all(db).await?;
    let albums = albums::fetch(db, query(Album, albums::select())).await?;
    // Broad matches can include every song. Rank IDs before hydrating the
    // selected tracks, their credits, cues, lyrics and per-user favourites.
    let mut track_query = tracks::select(user);
    track_query.push(" JOIN unnest(ARRAY(SELECT t.id FROM tracks t LEFT JOIN track_stats s ON s.track_id = t.id");
    let mut track_query = query(Track, track_query);
    track_query.push(")) WITH ORDINALITY AS hits(id, pos) ON t.id = hits.id ORDER BY hits.pos");
    let tracks = tracks::fetch(db, track_query).await?;
    let genres: Vec<GenreDto> =
        query(Genre, QueryBuilder::new(genres::GENRE_SELECT)).build_query_as().fetch_all(db).await?;

    let mut query = playlists::select();
    query.push(" WHERE (p.is_public OR p.user_id = ").push_bind(user).push(") AND ");
    catalog_match(&mut query, "catalog_search_key(lower(p.name))", &term);
    query.push(" ORDER BY ");
    rank("lower(p.name)", &term, &mut query);
    query.push(", lower(p.name), p.id LIMIT ").push_bind(limit);
    let playlists = playlists::fetch(db, query).await?;

    let leaders = [
        (SearchResultKind::Artist, artists.first().map(|a| a.name.as_str())),
        (SearchResultKind::Album, albums.first().map(|a| a.title.as_str())),
        (SearchResultKind::Track, tracks.first().map(|t| t.title.as_str())),
        (SearchResultKind::Genre, genres.first().map(|g| g.name.as_str())),
    ];
    let top_kind = leaders
        .iter()
        .filter_map(|(kind, name)| {
            name.map(|name| {
                let value = normalize_key(name);
                (*kind, (evaluate_rank(&search_key(&value), &term.key), value != term.value))
            })
        })
        .min_by_key(|(_, rank)| *rank)
        .map(|(kind, _)| kind);

    let top = top_kind.map(|kind| SearchTopResult {
        kind,
        artist: (kind == SearchResultKind::Artist).then(|| artists[0].clone()),
        album: (kind == SearchResultKind::Album).then(|| albums[0].clone()),
        track: (kind == SearchResultKind::Track).then(|| tracks[0].clone()),
        genre: (kind == SearchResultKind::Genre).then(|| genres[0].clone()),
    });

    Ok(SearchResult { artists, albums, tracks, genres, playlists, top })
}

fn evaluate_rank(value: &str, term: &str) -> u8 {
    if value.is_empty() || term.is_empty() {
        4
    } else if value == term {
        0
    } else if value.starts_with(term) {
        1
    } else if format!(" {value}").contains(&format!(" {term}")) {
        2
    } else if value.contains(term) {
        3
    } else {
        4
    }
}

pub async fn search_tracks(
    db: &PgPool,
    user: Uuid,
    query: Option<&str>,
    page: PageRequest,
) -> AppResult<Paged<TrackDto>> {
    match SearchTerm::for_search(query) {
        Some(term) => {
            tracks::page(
                db,
                user,
                |q| SearchResultKind::Track.filter(q, &term),
                |q| SearchResultKind::Track.order(q, &term),
                page,
            )
            .await
        }
        None => Ok(Paged::empty(page)),
    }
}

pub async fn search_albums(db: &PgPool, query: Option<&str>, page: PageRequest) -> AppResult<Paged<AlbumDto>> {
    match SearchTerm::for_search(query) {
        Some(term) => {
            albums::page(
                db,
                |q| SearchResultKind::Album.filter(q, &term),
                |q| SearchResultKind::Album.order(q, &term),
                page,
            )
            .await
        }
        None => Ok(Paged::empty(page)),
    }
}

pub async fn search_artists(db: &PgPool, query: Option<&str>, page: PageRequest) -> AppResult<Paged<ArtistDto>> {
    match SearchTerm::for_search(query) {
        Some(term) => {
            artists::page(
                db,
                |q| SearchResultKind::Artist.filter(q, &term),
                |q| SearchResultKind::Artist.order(q, &term),
                page,
            )
            .await
        }
        None => Ok(Paged::empty(page)),
    }
}

pub async fn search_genres(db: &PgPool, query: Option<&str>, page: PageRequest) -> AppResult<Paged<GenreDto>> {
    match SearchTerm::for_search(query) {
        Some(term) => {
            genres::page(
                db,
                |q| SearchResultKind::Genre.filter(q, &term),
                |q| SearchResultKind::Genre.order(q, &term),
                page,
            )
            .await
        }
        None => Ok(Paged::empty(page)),
    }
}

impl SearchResultKind {
    fn filter(self, query: &mut QueryBuilder<Postgres>, term: &SearchTerm) {
        query.push(" WHERE ");
        match self {
            Self::Artist => push_artist_match(query, term),
            Self::Album => push_album_match(query, term),
            Self::Track => push_track_match(query, term),
            Self::Genre => catalog_match(query, "catalog_search_key(g.normalized_name)", term),
        }
    }

    fn order(self, query: &mut QueryBuilder<Postgres>, term: &SearchTerm) {
        let (column, tie_breaker) = match self {
            Self::Artist => (
                "a.normalized_name",
                ", (SELECT COALESCE(SUM(st.play_count), 0) FROM track_artists rta
                LEFT JOIN track_stats st ON st.track_id = rta.track_id WHERE rta.artist_id = a.id) DESC, a.name, a.id",
            ),
            Self::Album => (
                "a.normalized_title",
                ", (SELECT COALESCE(SUM(st.play_count), 0) FROM tracks rt
                LEFT JOIN track_stats st ON st.track_id = rt.id WHERE rt.album_id = a.id) DESC, a.title, a.id",
            ),
            Self::Genre => {
                ("g.normalized_name", ", (SELECT count(*) FROM tracks gt WHERE gt.genre_id = g.id) DESC, g.name, g.id")
            }
            Self::Track => {
                query
                    .push("catalog_title_rank(t.normalized_title, t.search_title, ")
                    .push_bind(term.value.clone())
                    .push(", ")
                    .push_bind(term.key.clone())
                    .push(")");
                query.push(", ").push(tracks::POPULARITY).push(" DESC, t.title, t.id");
                return;
            }
        };
        rank(column, term, query);
        query.push(tie_breaker);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn like_wildcards_in_the_query_are_escaped() {
        let term = SearchTerm::for_filter(Some(" 100%_A\\B ")).unwrap();
        assert_eq!(term.pattern, "%100\\%\\_a\\\\b%");
    }

    #[test]
    fn search_requires_two_characters_after_normalization() {
        assert!(SearchTerm::for_search(Some(" я ")).is_none());
        assert!(SearchTerm::for_search(Some("🎵")).is_none());
        assert_eq!(SearchTerm::for_search(Some(" No ")).unwrap().value, "no");
        assert_eq!(SearchTerm::for_search(Some("Ёж")).unwrap().value, "ёж");
    }

    #[test]
    fn rank_prefers_exact_then_prefix_then_word() {
        let ranks = ["aurora", "aurora lane", "the aurora", "laurora", "zzz"].map(|v| evaluate_rank(v, "aurora"));
        assert_eq!(ranks, [0, 1, 2, 3, 4]);
    }
}
