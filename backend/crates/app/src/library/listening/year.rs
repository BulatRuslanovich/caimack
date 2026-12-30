// SPDX-License-Identifier: AGPL-3.0-only

//! Annual stories are a view over the same retained events as weekly listening.
//! Only the playlist survives the event window. It contains no listening statistics.

use std::collections::{BTreeMap, HashMap, HashSet};

use chrono::{Datelike, NaiveDate, Utc};
use serde::Serialize;
use sha2::{Digest, Sha256};
use sqlx::PgPool;
use uuid::Uuid;

use super::{Count, Event, calendar, increments, ranked, retained_events};
use crate::catalog::dto::{AlbumDto, ArtistDto, TrackDto};
use crate::catalog::{albums, artists, tracks};
use crate::i18n::Lang;
use crate::library::playlists;
use crate::recommendations::Recommendations;
use crate::storage::{PLAYLIST_COVER_DIRECTORY, Storage};
use crate::upload::cover::PreparedCover;
use crate::{AppError, AppResult};

const TRACKS: usize = 100;
const TOP: usize = 5;

#[derive(Serialize)]
pub struct YearRecap {
    pub story: Option<Story>,
    pub playlists: Vec<YearPlaylist>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct YearPlaylist {
    pub year: i32,
    pub id: Uuid,
    pub track_count: i32,
    pub has_cover: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Story {
    pub year: i32,
    pub from_date: NaiveDate,
    pub to_date: NaiveDate,
    pub first_track: TrackDto,
    pub first_date: NaiveDate,
    pub listened_seconds: i64,
    pub distinct_tracks: usize,
    pub distinct_artists: usize,
    pub distinct_genres: usize,
    pub top_tracks: Vec<Song>,
    pub top_artists: Vec<Performer>,
    pub top_albums: Vec<Album>,
    pub top_genres: Vec<String>,
    pub decade: Option<i32>,
    pub listening_age: Option<i32>,
    pub day_seconds: Vec<i64>,
    pub busiest_day: NaiveDate,
    pub streak: usize,
    pub discoveries: Vec<Song>,
    pub galaxy: Vec<Star>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Song {
    pub track: TrackDto,
    pub plays: i32,
    pub first_date: NaiveDate,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Performer {
    pub artist: ArtistDto,
    pub listened_seconds: i64,
    pub days: usize,
    pub top_track: TrackDto,
    pub month_seconds: [i64; 12],
}

#[derive(Serialize)]
pub struct Album {
    pub album: AlbumDto,
    pub plays: i32,
    pub track: TrackDto,
}

#[derive(Serialize)]
pub struct Star {
    pub position: [f32; 3],
    pub plays: i32,
    // January is bit zero. This lets both renderers light the same stars each month.
    pub months: u16,
    pub artist: String,
    pub favorite: bool,
}

#[derive(Default)]
struct Activity {
    track: HashMap<Uuid, Count>,
    artist: HashMap<Uuid, Count>,
    album: HashMap<Uuid, Count>,
    monthly: HashMap<Uuid, [i64; 12]>,
    artist_days: HashMap<Uuid, HashSet<NaiveDate>>,
    first: HashMap<Uuid, (chrono::DateTime<Utc>, NaiveDate)>,
    months: HashMap<Uuid, u16>,
    daily: BTreeMap<NaiveDate, i64>,
}

fn credits(track: &TrackDto) -> impl Iterator<Item = Uuid> + '_ {
    track.artists.iter().map(|a| a.id).chain(track.artists.is_empty().then_some(track.artist_id))
}

fn add(counts: &mut HashMap<Uuid, Count>, id: Uuid, delta: Count) {
    let count = counts.entry(id).or_default();
    count.plays += delta.plays;
    count.seconds += delta.seconds;
}

fn activity(events: &[Event], tracks: &HashMap<Uuid, TrackDto>, year: i32) -> Activity {
    let mut result = Activity::default();
    // Iterate before filtering. A checkpoint straddling New Year must not restart the counter.
    for (event, delta) in increments(events) {
        let day = event.local_date;
        if day.year() != year {
            continue;
        }
        let Some(track) = tracks.get(&event.track_id) else { continue };
        *result.daily.entry(day).or_default() += delta.seconds;
        add(&mut result.track, track.id, delta);
        if delta.plays > 0 {
            let at = (event.occurred_at, day);
            let first = result.first.entry(track.id).or_insert(at);
            *first = (*first).min(at);
            *result.months.entry(track.id).or_default() |= 1 << day.month0();
        }
        for id in credits(track) {
            add(&mut result.artist, id, delta);
            result.monthly.entry(id).or_default()[day.month0() as usize] += delta.seconds;
            if delta.plays > 0 {
                result.artist_days.entry(id).or_default().insert(day);
            }
        }
        if let Some(id) = track.album_id {
            add(&mut result.album, id, delta);
        }
    }
    result
}

fn season(day: NaiveDate) -> Option<i32> {
    match day.month() {
        12 => Some(day.year()),
        1 => Some(day.year() - 1),
        _ => None,
    }
}

pub async fn resolve(reco: &Recommendations, storage: &Storage, user: Uuid, lang: Lang) -> AppResult<YearRecap> {
    let (zone, today) = calendar(&reco.db, user).await?;
    let story = if let Some(year) = season(today) {
        let events = retained_events(&reco.db, user, &zone).await?;
        let ids = events.iter().filter(|e| e.local_date.year() == year).map(|e| e.track_id).collect::<HashSet<_>>();
        let tracks = tracks::by_ids(&reco.db, user, &ids.into_iter().collect::<Vec<_>>()).await?;
        let data = activity(&events, &tracks, year);
        let ranking = ranked(&data.track, false);
        if ranking.is_empty() {
            None
        } else {
            let ids: Vec<_> = ranking.iter().take(TRACKS).map(|r| r.0).collect();
            let story = build_story(reco, &data, &tracks, &ranking, year, today).await?;
            ensure_playlist(&reco.db, storage, user, year, &ids, lang).await?;
            Some(story)
        }
    } else {
        None
    };
    Ok(YearRecap { story, playlists: archive(&reco.db, user, today.year()).await? })
}

async fn build_story(
    reco: &Recommendations,
    data: &Activity,
    tracks: &HashMap<Uuid, TrackDto>,
    ranking: &[(Uuid, Count)],
    year: i32,
    today: NaiveDate,
) -> AppResult<Story> {
    let db = &reco.db;
    let (&first_id, &(_, first_date)) = data
        .first
        .iter()
        .min_by_key(|(id, at)| (*at, *id))
        .ok_or_else(|| AppError::not_found("No plays in this period."))?;
    let from_date = data.daily.keys().next().copied().unwrap_or(first_date);
    let to_date = today.min(NaiveDate::from_ymd_opt(year, 12, 31).unwrap_or(today));
    let day_seconds: Vec<_> = from_date
        .iter_days()
        .take_while(|day| *day <= to_date)
        .map(|day| data.daily.get(&day).copied().unwrap_or_default())
        .collect();
    let busiest_day = data.daily.iter().max_by_key(|(_, seconds)| *seconds).map(|(day, _)| *day).unwrap_or(first_date);
    let streak = day_seconds.split(|&s| s == 0).map(<[_]>::len).max().unwrap_or(0);
    let song = |&(id, count): &(Uuid, Count)| Song {
        track: tracks[&id].clone(),
        plays: count.plays,
        first_date: data.first[&id].1,
    };
    let artist_ranking = ranked(&data.artist, true);
    let artist_ids: Vec<_> = artist_ranking.iter().take(TOP).map(|r| r.0).collect();
    let mut people: HashMap<_, _> = artists::fetch_where(
        db,
        |q| {
            q.push(" WHERE a.id = ANY(").push_bind(artist_ids.clone()).push(")");
        },
        "a.id",
        TOP as i64,
    )
    .await?
    .into_iter()
    .map(|artist| (artist.id, artist))
    .collect();
    let top_artists = artist_ranking
        .iter()
        .take(TOP)
        .filter_map(|&(id, count)| {
            let best = ranking.iter().find(|r| credits(&tracks[&r.0]).any(|credit| credit == id))?;
            Some(Performer {
                artist: people.remove(&id)?,
                listened_seconds: count.seconds,
                days: data.artist_days[&id].len(),
                top_track: tracks[&best.0].clone(),
                month_seconds: data.monthly[&id],
            })
        })
        .collect();
    let album_ranking = ranked(&data.album, false);
    let mut query = albums::select();
    query
        .push(" WHERE a.id = ANY(")
        .push_bind(album_ranking.iter().take(TOP).map(|r| r.0).collect::<Vec<_>>())
        .push(")");
    let mut records: HashMap<_, _> = albums::fetch(db, query).await?.into_iter().map(|a| (a.id, a)).collect();
    let top_albums = album_ranking
        .iter()
        .take(TOP)
        .filter_map(|&(id, count)| {
            let best = ranking.iter().find(|r| tracks[&r.0].album_id == Some(id))?;
            Some(Album { album: records.remove(&id)?, plays: count.plays, track: tracks[&best.0].clone() })
        })
        .collect();

    let mut genres = BTreeMap::new();
    let mut decades = BTreeMap::new();
    let mut releases = BTreeMap::new();
    let mut dated = 0;
    for &(id, count) in ranking {
        let track = &tracks[&id];
        if let Some(genre) = track.genre_name.as_ref().filter(|g| !g.trim().is_empty()) {
            *genres.entry(genre.clone()).or_insert(0_i64) += count.seconds;
        }
        if let Some(release) = track.year.filter(|y| (1900..=year).contains(y)) {
            dated += 1;
            *decades.entry(release / 10 * 10).or_insert(0_i64) += count.seconds;
            // Each release contributes to every five-year band containing it.
            for middle in release - 2..=release + 2 {
                *releases.entry(middle).or_insert(0_i64) += count.seconds;
            }
        }
    }
    let mut genres: Vec<_> = genres.into_iter().collect();
    genres.sort_by_key(|(_, seconds)| std::cmp::Reverse(*seconds));
    let dominant = |weights: BTreeMap<i32, i64>| weights.into_iter().max_by_key(|p| p.1).map(|p| p.0);
    let listening_age = dominant(releases).filter(|_| dated >= TOP).map(|mid| year - mid.min(year) + 18);

    let layout = reco.recap_layout().await;
    let rows: HashMap<_, _> = layout.tracks.iter().enumerate().map(|(i, &id)| (id, i)).collect();
    let mut galaxy: Vec<_> = ranking
        .iter()
        .take(512)
        .enumerate()
        .map(|(i, &(id, count))| {
            let position =
                rows.get(&id).map(|&row| [layout.x[row], layout.y[row], layout.z[row]]).unwrap_or_else(|| {
                    // A stable spiral also works without recommendations or during map warm-up.
                    let angle = i as f32 * 2.399963;
                    let radius = 0.46 * ((i + 1) as f32 / ranking.len().min(512) as f32).sqrt();
                    [0.5 + radius * angle.cos(), 0.5 + radius * angle.sin(), 0.5 + 0.18 * (angle * 3.).sin()]
                });
            Star {
                position,
                plays: count.plays,
                months: data.months[&id],
                artist: tracks[&id].artist_name.clone(),
                favorite: tracks[&id].is_favorite,
            }
        })
        .collect();
    if !layout.is_empty() {
        frame_galaxy(&mut galaxy);
    }

    Ok(Story {
        year,
        from_date,
        to_date,
        first_track: tracks[&first_id].clone(),
        first_date,
        listened_seconds: day_seconds.iter().sum(),
        distinct_tracks: ranking.len(),
        distinct_artists: artist_ranking.len(),
        distinct_genres: genres.len(),
        top_tracks: ranking.iter().take(TOP).map(song).collect(),
        top_artists,
        top_albums,
        top_genres: genres.into_iter().take(TOP).map(|p| p.0).collect(),
        decade: dominant(decades),
        listening_age,
        day_seconds,
        busiest_day,
        streak,
        // Older clients read the array length without a fallback.
        discoveries: Vec::new(),
        galaxy,
    })
}

// The library map is normalized for the entire catalog. A personal selection can
// occupy a narrow slice of it. Center that slice and fit it inside a rotating
// sphere, so even outliers stay in view at every angle.
fn frame_galaxy(stars: &mut [Star]) {
    let count = stars.len() as f32;
    if count < 2.0 {
        return;
    }
    for axis in 0..3 {
        let mean = stars.iter().map(|p| p.position[axis]).sum::<f32>() / count;
        let variance = stars.iter().map(|p| (p.position[axis] - mean).powi(2)).sum::<f32>() / count;
        let scale = variance.sqrt().max(0.001);
        for star in &mut *stars {
            star.position[axis] = (star.position[axis] - mean) / scale;
        }
    }
    for star in stars {
        let radius_sq = star.position.iter().map(|v| v * v).sum::<f32>();
        star.position = star.position.map(|v| 0.5 + 0.48 * v / (1.7 + radius_sq).sqrt());
    }
}

// A stable, account-scoped ID makes simultaneous requests from multiple clients idempotent,
// without a separate archive or a change to the playback schema.
fn playlist_id(user: Uuid, year: i32) -> Uuid {
    let digest = Sha256::new()
        .chain_update(b"caimack/year/")
        .chain_update(user.as_bytes())
        .chain_update(year.to_be_bytes())
        .finalize();
    let mut bytes = [0; 16];
    bytes.copy_from_slice(&digest[..16]);
    uuid::Builder::from_custom_bytes(bytes).into_uuid()
}

async fn archive(db: &PgPool, user: Uuid, through: i32) -> AppResult<Vec<YearPlaylist>> {
    let ids: HashMap<_, _> = (1970..=through).map(|year| (playlist_id(user, year), year)).collect();
    let rows: Vec<(Uuid, i32, bool)> = sqlx::query_as(
        "SELECT p.id, (SELECT count(*)::int FROM playlist_tracks WHERE playlist_id=p.id), p.cover_path IS NOT NULL
         FROM playlists p WHERE p.user_id=$1 AND p.id=ANY($2)",
    )
    .bind(user)
    .bind(ids.keys().copied().collect::<Vec<_>>())
    .fetch_all(db)
    .await?;
    let mut result: Vec<_> = rows
        .into_iter()
        .map(|(id, track_count, has_cover)| YearPlaylist { year: ids[&id], id, track_count, has_cover })
        .collect();
    result.sort_by_key(|p| std::cmp::Reverse(p.year));
    Ok(result)
}

async fn ensure_playlist(
    db: &PgPool,
    storage: &Storage,
    user: Uuid,
    year: i32,
    tracks: &[Uuid],
    lang: Lang,
) -> AppResult<()> {
    let id = playlist_id(user, year);
    if sqlx::query_scalar::<_, bool>("SELECT EXISTS(SELECT 1 FROM playlists WHERE id=$1 AND user_id=$2)")
        .bind(id)
        .bind(user)
        .fetch_one(db)
        .await?
    {
        return Ok(());
    }
    let set =
        tokio::task::spawn_blocking(move || media::images::year_cover(year)).await.map_err(AppError::internal)??;
    let mut cover = PreparedCover::save(storage, PLAYLIST_COVER_DIRECTORY, &set).await?;
    let name = match lang {
        Lang::Ru => format!("Мой топ {year}"),
        Lang::En => format!("My Top Songs {year}"),
    };
    let at = Utc::now();
    let mut tx = db.begin().await?;
    let created = sqlx::query(
        "INSERT INTO playlists(id,user_id,name,cover_path,is_public,created_at,updated_at)
         VALUES ($1,$2,$3,$4,false,$5,$5) ON CONFLICT (id) DO NOTHING",
    )
    .bind(id)
    .bind(user)
    .bind(name)
    .bind(cover.path())
    .bind(at)
    .execute(&mut *tx)
    .await?;
    if created.rows_affected() == 0 {
        return Ok(());
    }
    // Normal playlist creation auto-saves via playlist_library. The annual mix is opt-in.
    sqlx::query("DELETE FROM library_items WHERE user_id=$1 AND playlist_id=$2")
        .bind(user)
        .bind(id)
        .execute(&mut *tx)
        .await?;
    playlists::add_tracks_to_row(&mut tx, id, tracks, at, true).await?;
    cover.publish(&mut tx).await?;
    tx.commit().await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn narrow_map_fills_the_frame_even_with_a_flat_axis() {
        let mut stars = [0.49, 0.5, 0.51].map(|y| Star {
            position: [0.3, y, 0.42],
            artist: String::new(),
            months: 1,
            plays: 1,
            favorite: false,
        });
        frame_galaxy(&mut stars);
        assert!(stars[2].position[1] - stars[0].position[1] > 0.6);
        for star in stars {
            assert!(star.position.iter().all(|v| (0.0..=1.0).contains(v)));
            assert!((star.position[2] - 0.5).abs() < 0.001);
        }
    }
    #[test]
    fn year_rollover_and_archive_identity() {
        let day = |s: &str| s.parse().unwrap_or_default();
        assert_eq!(season(day("2026-12-01")), Some(2026));
        assert_eq!(season(day("2027-01-31")), Some(2026));
        assert_eq!(season(day("2027-02-01")), None);
        let user = Uuid::new_v4();
        assert_eq!(playlist_id(user, 2026), playlist_id(user, 2026));
        assert_ne!(playlist_id(user, 2026), playlist_id(user, 2027));
        assert_ne!(playlist_id(user, 2026), playlist_id(Uuid::new_v4(), 2026));
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn private_mix_is_atomic_optional_and_outlives_the_events(db: PgPool) -> anyhow::Result<()> {
        use crate::library::collection;
        let user = Uuid::new_v4();
        let other = Uuid::new_v4();
        for id in [user, other] {
            sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES($1,$2,'test',now())")
                .bind(id)
                .bind(id.to_string())
                .execute(&db)
                .await?;
        }
        let artist = Uuid::new_v4();
        sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES($1,'Artist','artist',now())")
            .bind(artist)
            .execute(&db)
            .await?;
        let ids = [Uuid::new_v4(), Uuid::new_v4()];
        for id in ids {
            sqlx::query(
                "INSERT INTO tracks(id,title,normalized_title,artist_id,year,duration_seconds,file_path,
                    original_file_name,mime_type,file_size,content_hash,created_at)
                VALUES ($1,'Song','song',$2,2014,180,$3,'song.mp3','audio/mpeg',1,$3,now())",
            )
            .bind(id)
            .bind(artist)
            .bind(id.to_string())
            .execute(&db)
            .await?;
        }
        let root = tempfile::tempdir()?;
        let storage = Storage::open(root.path())?;
        let year = 2026;
        let reco = Recommendations::new(db.clone());
        let tracks = tracks::by_ids(&db, user, &ids).await?;
        let day = NaiveDate::from_ymd_opt(year, 12, 1).unwrap_or_default();
        let mut events = Vec::new();
        // Session ordering is different from wall-clock order, and a retransmitted
        // terminal report doesn't get another play.
        for (i, offset, kind, seconds) in [
            (0, 9, 2, 60),
            (0, 9, 3, 60),
            (0, 9, 1, 0),
            (0, 9, 3, 80),
            (1, 0, 2, 30),
            (1, 1, 3, 70),
            (1, 31, 1, 0),
            (1, 31, 3, 120),
        ] {
            let date = day + chrono::Duration::days(offset);
            events.push(Event {
                session_id: ids[i],
                attempt_id: None,
                track_id: ids[i],
                kind,
                occurred_at: date.and_time(chrono::NaiveTime::default()).and_utc(),
                local_date: date,
                listened_seconds: seconds,
                duration_seconds: 180,
            });
        }
        let data = activity(&events, &tracks, year);
        let story =
            build_story(&reco, &data, &tracks, &ranked(&data.track, false), year, day + chrono::Duration::days(32))
                .await?;
        assert_eq!(story.listened_seconds, 210);
        assert_eq!(story.first_track.id, ids[1]);
        assert_eq!(story.top_tracks[0].track.id, ids[0]);
        assert_eq!(story.top_tracks[0].plays, 2);
        assert_eq!(story.top_artists[0].month_seconds[11], 210);
        assert_eq!(story.galaxy[0].months, 1 << 11);
        assert_eq!((story.day_seconds.len(), story.streak), (31, 2));
        assert!(story.discoveries.is_empty());
        let make = || ensure_playlist(&db, &storage, user, year, &ids, Lang::Ru);
        tokio::try_join!(make(), make())?;
        let archive_items = archive(&db, user, year + 2).await?;
        assert_eq!(archive_items.len(), 1);
        let mix = &archive_items[0];
        assert!(mix.has_cover);
        assert_eq!(mix.track_count, 2);
        assert!(archive(&db, other, year).await?.is_empty());
        assert!(playlists::detail(&db, other, mix.id).await.is_err());
        assert!(collection::list(&db, user).await?.is_empty());
        collection::save(&mut *db.acquire().await?, user, collection::Kind::Playlist, mix.id, Utc::now()).await?;
        make().await?;
        assert_eq!(collection::list(&db, user).await?.len(), 1);
        collection::remove(&mut *db.acquire().await?, user, collection::Kind::Playlist, mix.id).await?;
        let playlist = playlists::detail(&db, user, mix.id).await?;
        assert!(!playlist.is_public);
        assert_eq!(playlist.tracks.iter().map(|t| t.id).collect::<Vec<_>>(), ids);
        Ok(())
    }
}
