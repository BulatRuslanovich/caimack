// SPDX-License-Identifier: AGPL-3.0-only

#![cfg(feature = "integration-tests")]

use app::AppResult;
use app::catalog::search;
use app::catalog::tracks::{self, SortDirection, TrackFilter, TrackSort};
use app::paging::PageRequest;
use media::key::MusicalKey;
use sqlx::PgPool;
use uuid::Uuid;

#[sqlx::test(migrations = "../../../db/migrations")]
async fn overview_matches_full_genre_ranking_and_distinct_covers(db: PgPool) -> anyhow::Result<()> {
    use app::catalog::{genres, overview};
    use app::storage::Storage;

    let dir = tempfile::tempdir()?;
    let storage = Storage::open(dir.path())?;
    let user = Uuid::now_v7();
    let empty = overview::overview(&db, &storage, &overview::StatsCache::default(), user, 10).await?;
    assert!(empty.top_genres.is_empty());
    assert_eq!((empty.stats.total_bytes, empty.stats.total_duration_seconds), (0, 0));
    sqlx::raw_sql(
        "INSERT INTO genres(id,name,normalized_name,created_at)
         SELECT md5('g'||i)::uuid, 'Genre '||i, 'genre '||i, now() FROM generate_series(1,12) i;
         INSERT INTO artists(id,name,normalized_name,created_at) VALUES (md5('artist')::uuid,'Artist','artist',now());
         INSERT INTO albums(id,title,normalized_title,artist_id,created_at,cover_path)
         SELECT md5('a'||i)::uuid,'Album '||i,'album '||i,md5('artist')::uuid,now(),
                CASE WHEN i > 1 THEN 'cover'||i END FROM generate_series(1,7) i;
         INSERT INTO tracks(id,title,normalized_title,artist_id,album_id,genre_id,duration_seconds,
                            file_path,original_file_name,mime_type,file_size,content_hash,created_at)
         SELECT md5(i::text)::uuid,'Song','song',md5('artist')::uuid,md5('a'||((i%7)+1))::uuid,
                md5('g12')::uuid,180,i||'.mp3',i||'.mp3','audio/mpeg',100,md5(i::text),now()
         FROM generate_series(1,14) i;",
    )
    .execute(&db)
    .await?;
    let mut all = genres::list(&db).await?;
    all.sort_by(|a, b| b.track_count.cmp(&a.track_count).then_with(|| a.name.cmp(&b.name)));
    let page = overview::overview(&db, &storage, &overview::StatsCache::default(), user, 3).await?;
    assert_eq!((page.stats.track_count, page.stats.album_count), (14, 7));
    assert_eq!((page.stats.total_bytes, page.stats.total_duration_seconds), (1400, 2520));
    assert_eq!(page.top_genres[0].cover_album_ids.len(), 4);
    assert_eq!(serde_json::to_value(page.top_genres)?, serde_json::to_value(&all[..8])?);
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn popular_search_ranks_tracks_and_aggregates_plays_by_album_and_credited_artist(db: PgPool) -> AppResult<()> {
    let listener = Uuid::now_v7();
    sqlx::query(
        "INSERT INTO users(id,username,password_hash,is_admin,created_at) VALUES ($1,'Listener','test',false,now())",
    )
    .bind(listener)
    .execute(&db)
    .await?;
    let mut artists = Vec::new();
    let mut albums = Vec::new();
    let mut tracks = Vec::new();
    for group in 0..14 {
        let artist = Uuid::now_v7();
        let album = Uuid::now_v7();
        artists.push(artist);
        albums.push(album);
        sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,$2,$2,now())")
            .bind(artist)
            .bind(format!("artist-{group}"))
            .execute(&db)
            .await?;
        sqlx::query("INSERT INTO albums(id,title,normalized_title,artist_id,created_at) VALUES ($1,$2,$2,$3,now())")
            .bind(album)
            .bind(format!("album-{group}"))
            .bind(artist)
            .execute(&db)
            .await?;

        for number in 0..2 {
            let track = Uuid::now_v7();
            tracks.push(track);
            let name = format!("track-{group}-{number}");
            sqlx::query(
                "INSERT INTO tracks(id,title,normalized_title,artist_id,album_id,duration_seconds,file_path,
                 original_file_name,mime_type,file_size,content_hash,created_at)
                 VALUES ($1,$2,$2,$3,$4,180,$2,$2,'audio/mpeg',1,$2,now())",
            )
            .bind(track)
            .bind(name)
            .bind(artist)
            .bind(album)
            .execute(&db)
            .await?;
            let plays = match (group, number) {
                (0, 0) => 8,
                (5, _) => 5,
                _ => 0,
            };
            sqlx::query(
                "INSERT INTO listening_history(id,user_id,track_id,played_at,playback_position)
                 SELECT gen_random_uuid(),$1,$2,now(),30 FROM generate_series(1,$3)",
            )
            .bind(listener)
            .bind(track)
            .bind(plays)
            .execute(&db)
            .await?;
        }
    }

    sqlx::query("INSERT INTO track_artists(track_id,artist_id,position) VALUES ($1,$2,0),($1,$3,1)")
        .bind(tracks[10])
        .bind(artists[5])
        .bind(artists[4])
        .execute(&db)
        .await?;
    let popular = search::popular(&db, Uuid::now_v7()).await?;
    assert_eq!((popular.tracks.len(), popular.albums.len(), popular.artists.len()), (12, 12, 12));
    assert_eq!(
        popular.tracks[..3].iter().map(|track| track.id).collect::<Vec<_>>(),
        [tracks[0], tracks[10], tracks[11]]
    );
    assert_eq!(popular.albums[..2].iter().map(|album| album.id).collect::<Vec<_>>(), [albums[5], albums[0]]);
    assert_eq!(
        popular.artists[..3].iter().map(|artist| artist.id).collect::<Vec<_>>(),
        [artists[5], artists[0], artists[4]]
    );
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn shuffle_applies_the_same_search_tempo_and_key_filters_as_the_track_list(db: PgPool) -> AppResult<()> {
    let user = Uuid::now_v7();
    let artist = Uuid::now_v7();
    sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
        .bind(artist)
        .execute(&db)
        .await?;
    for (index, (title, bpm, key)) in [
        ("slow matching", Some(80.0), Some(0_i16)),
        ("slow too fast", Some(150.0), Some(0)),
        ("slow other key", Some(80.0), Some(1)),
        ("unrelated", Some(80.0), Some(0)),
        ("slow unknown analysis", None, None),
    ]
    .into_iter()
    .enumerate()
    {
        let track = Uuid::now_v7();
        sqlx::query(
            "INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,
            original_file_name,mime_type,file_size,content_hash,created_at)
            VALUES ($1,$2,$2,$3,180,$4,$4,'audio/mpeg',1,$4,now())",
        )
        .bind(track)
        .bind(title)
        .bind(artist)
        .bind(format!("track-{index}.mp3"))
        .execute(&db)
        .await?;
        sqlx::query(
            "INSERT INTO track_cues(track_id,source_hash,version,succeeded,audio_start_seconds,audio_end_seconds,
            outro_start_seconds,tempo_bpm,musical_key,analyzed_at)
            SELECT id,content_hash,$4,true,0,180,175,$2,$3,now() FROM tracks WHERE id=$1",
        )
        .bind(track)
        .bind(bpm)
        .bind(key)
        .bind(media::cues::VERSION)
        .execute(&db)
        .await?;
    }
    let filter =
        TrackFilter { bpm_min: Some(70.0), bpm_max: Some(90.0), keys: vec![MusicalKey { index: 0, confidence: 1.0 }] };
    let listed = tracks::list(&db, user, PageRequest::default(), TrackSort::Title, None, Some("slow"), &filter).await?;
    let shuffled = tracks::shuffle(&db, user, None, Some("slow"), &filter).await?;
    assert_eq!(listed.total, 1);
    assert_eq!(
        shuffled.iter().map(|t| t.id).collect::<Vec<_>>(),
        listed.items.iter().map(|t| t.id).collect::<Vec<_>>()
    );

    let track = &listed.items[0];
    let hash = track.media_version.as_str();
    let current = media::cues::VERSION;
    for (version, succeeded, source) in [(current - 1, true, hash), (current, false, hash), (current, true, "old")] {
        sqlx::query("UPDATE track_cues SET version=$2, succeeded=$3, source_hash=$4 WHERE track_id=$1")
            .bind(track.id)
            .bind(version)
            .bind(succeeded)
            .bind(source)
            .execute(&db)
            .await?;
        let dto = tracks::get(&db, user, track.id).await?;
        assert!(dto.cues.is_none() && dto.key.is_none());
        let listed =
            tracks::list(&db, user, PageRequest::default(), TrackSort::Title, None, Some("slow"), &filter).await?;
        assert_eq!(listed.total, 0);
        assert!(listed.items.is_empty());
        assert!(tracks::shuffle(&db, user, None, Some("slow"), &filter).await?.is_empty());
    }
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn track_order_applies_before_pagination_and_keeps_missing_values_last(db: PgPool) -> AppResult<()> {
    let user = Uuid::now_v7();
    let artist = Uuid::now_v7();
    sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
        .bind(artist)
        .execute(&db)
        .await?;
    for (title, duration, year) in [("Alpha", 300, Some(2020)), ("Beta", 60, None), ("Gamma", 120, Some(2022))] {
        sqlx::query(
            "INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,year,file_path,
             original_file_name,mime_type,file_size,content_hash,created_at)
             VALUES ($1,$2,lower($2),$3,$4,$5,$2,$2,'audio/mpeg',1,$2,now())",
        )
        .bind(Uuid::now_v7())
        .bind(title)
        .bind(artist)
        .bind(duration)
        .bind(year)
        .execute(&db)
        .await?;
    }
    for (sort, direction, expected) in [
        (TrackSort::Duration, SortDirection::Asc, ["Beta", "Gamma", "Alpha"]),
        (TrackSort::Duration, SortDirection::Desc, ["Alpha", "Gamma", "Beta"]),
        (TrackSort::Year, SortDirection::Asc, ["Alpha", "Gamma", "Beta"]),
        (TrackSort::Year, SortDirection::Desc, ["Gamma", "Alpha", "Beta"]),
    ] {
        for (index, title) in (1..).zip(expected) {
            let result = tracks::list(
                &db,
                user,
                PageRequest::new(Some(index), Some(1)),
                sort,
                Some(direction),
                None,
                &TrackFilter::default(),
            )
            .await?;
            assert_eq!(result.total, 3);
            assert_eq!(result.items.iter().map(|track| track.title.as_str()).collect::<Vec<_>>(), [title]);
        }
    }
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn search_preview_matches_category_pages_with_tied_titles(db: PgPool) -> AppResult<()> {
    let user = Uuid::now_v7();
    let artist = Uuid::now_v7();
    let album = Uuid::now_v7();
    let genre = Uuid::now_v7();
    sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
        .bind(artist)
        .execute(&db)
        .await?;
    sqlx::query("INSERT INTO albums(id,title,normalized_title,artist_id,created_at) VALUES ($1,'Artist Album','artist album',$2,now())")
        .bind(album).bind(artist).execute(&db).await?;
    sqlx::query(
        "INSERT INTO genres(id,name,normalized_name,created_at) VALUES ($1,'Artist Genre','artist genre',now())",
    )
    .bind(genre)
    .execute(&db)
    .await?;
    let ids = [Uuid::from_u128(2), Uuid::from_u128(1)];
    for id in ids {
        sqlx::query(
            "INSERT INTO tracks(id,title,normalized_title,artist_id,album_id,genre_id,duration_seconds,file_path,
            original_file_name,mime_type,file_size,content_hash,created_at)
            VALUES ($1,'Artist Song','artist song',$2,$3,$4,180,$5,$5,'audio/mpeg',1,$5,now())",
        )
        .bind(id)
        .bind(artist)
        .bind(album)
        .bind(genre)
        .bind(id.to_string())
        .execute(&db)
        .await?;
    }
    let term = Some("artist");
    let preview = search::search(&db, user, term, 1).await?;
    assert_eq!(preview.top.unwrap().kind, search::SearchResultKind::Artist);
    assert_eq!(preview.artists[0].id, artist);
    assert_eq!(preview.albums[0].id, album);
    assert_eq!(preview.genres[0].id, genre);
    assert_eq!(preview.tracks.iter().map(|t| t.id).collect::<Vec<_>>(), [ids[1]]);
    let second = search::search_tracks(&db, user, term, PageRequest::new(Some(2), Some(1))).await?;
    assert_eq!((second.total, second.items[0].id), (2, ids[0]));
    let lookup = tracks::lookup(&db, user, &[ids[0], ids[0], Uuid::nil(), ids[1]]).await?;
    assert_eq!(lookup.iter().map(|t| t.id).collect::<Vec<_>>(), ids);
    Ok(())
}
