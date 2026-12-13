// SPDX-License-Identifier: AGPL-3.0-only

use std::time::Duration;

use super::*;
use crate::catalog::{artists, genres};
use crate::library::favorites;

async fn seed(db: &PgPool) -> sqlx::Result<()> {
    sqlx::raw_sql(
        "INSERT INTO users(id, username, password_hash, is_admin, created_at)
         VALUES (md5('user')::uuid, 'Listener', 'test', false, now());
         INSERT INTO artists(id, name, normalized_name, created_at)
         SELECT md5('artist'||i)::uuid, 'Artist '||i, 'artist '||i, now() FROM generate_series(0,1) i;
         INSERT INTO genres(id, name, normalized_name, created_at)
         VALUES (md5('genre')::uuid, 'Rock', 'rock', now());
         INSERT INTO albums(id, title, normalized_title, artist_id, cover_path, created_at)
         VALUES (md5('album')::uuid, 'Album', 'album', md5('artist0')::uuid, 'cover.webp', now());
         INSERT INTO tracks(id, title, normalized_title, artist_id, album_id, genre_id, disc_number,
                            track_number, year, duration_seconds, file_path, original_file_name,
                            mime_type, file_size, content_hash, created_at)
         SELECT md5(i::text)::uuid, 'Song '||(i%2), 'song '||(i%2), md5('artist'||(i%2))::uuid,
                CASE WHEN i%3<>0 THEN md5('album')::uuid END, md5('genre')::uuid, i%2, i%4,
                CASE WHEN i%4<>0 THEN 2020+i%3 END, 180+i%3, i||'.mp3', i||'.mp3',
                'audio/mpeg', 10, md5(i::text), now()
         FROM generate_series(1,13) i;
         INSERT INTO track_artists(track_id, artist_id, position)
         SELECT t.id, a.id, (a.id<>t.artist_id)::int FROM tracks t CROSS JOIN artists a;
         INSERT INTO favorites(user_id, track_id, created_at)
         SELECT u.id, t.id, now() FROM users u CROSS JOIN tracks t WHERE t.duration_seconds=181;",
    )
    .execute(db)
    .await?;
    sqlx::query(
        "INSERT INTO track_cues(track_id, source_hash, version, succeeded, audio_start_seconds,
                                audio_end_seconds, outro_start_seconds, tempo_bpm, loudness_lufs,
                                true_peak_db, musical_key, analyzed_at)
         SELECT id, content_hash, $1, true, 0, 180, 175, 90+track_number, -12+track_number,
                -1, track_number, now() FROM tracks WHERE album_id IS NOT NULL;",
    )
    .bind(media::cues::VERSION)
    .execute(db)
    .await?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn paged_dtos_match_the_full_order_with_ties_and_nulls(db: PgPool) -> anyhow::Result<()> {
    seed(&db).await?;
    let user = sqlx::query_scalar("SELECT id FROM users").fetch_one(&db).await?;
    let filter = TrackFilter::default();
    use TrackSort::*;
    for sort in [Title, Recent, Artist, Album, Bpm, Key, Loudness, Duration, Year] {
        for direction in [None, Some(SortDirection::Asc), Some(SortDirection::Desc)] {
            let mut query = select(user);
            query.push(" ORDER BY ");
            sort.push_order(&mut query, direction);
            let expected = fetch(&db, query).await?;
            let mut actual = Vec::new();
            for (number, size) in (1..).zip([5, 5, 3, 0]) {
                let request = PageRequest::new(Some(number), Some(5));
                let result = list(&db, user, request, sort, direction, None, &filter).await?;
                assert_eq!((result.total, result.total_pages), (13, 3));
                assert_eq!(result.items.len(), size);
                actual.extend(result.items);
            }
            assert_eq!(serde_json::to_value(actual)?, serde_json::to_value(expected)?, "{sort:?} {direction:?}");
        }
    }
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn filtered_pages_use_stable_tie_breakers(db: PgPool) -> anyhow::Result<()> {
    seed(&db).await?;
    let (user, artist, genre) =
        sqlx::query_as("SELECT u.id, a.id, g.id FROM users u, artists a, genres g LIMIT 1").fetch_one(&db).await?;
    let request = PageRequest::new(Some(2), Some(3));
    let expected: Vec<Uuid> =
        sqlx::query_scalar("SELECT id FROM tracks ORDER BY title, id LIMIT 3 OFFSET 3").fetch_all(&db).await?;
    let by_artist = artists::detail(&db, user, artist, request).await?.tracks;
    let by_genre = genres::tracks(&db, user, genre, request).await?;
    for result in [by_artist, by_genre] {
        assert_eq!(result.total, 13);
        assert_eq!(result.items.iter().map(|t| t.id).collect::<Vec<_>>(), expected);
    }
    let favorites = favorites::list(&db, user, request).await?;
    let expected: Vec<Uuid> =
        sqlx::query_scalar("SELECT track_id FROM favorites ORDER BY track_id LIMIT 3 OFFSET 3").fetch_all(&db).await?;
    assert_eq!(favorites.total, 5);
    assert!(favorites.items.iter().all(|t| t.is_favorite));
    assert_eq!(favorites.items.iter().map(|t| t.id).collect::<Vec<_>>(), expected);

    let filter =
        TrackFilter { bpm_min: Some(91.0), bpm_max: Some(92.0), keys: vec![MusicalKey { index: 1, confidence: 1.0 }] };
    let request = PageRequest::new(Some(2), Some(2));
    let filtered = list(&db, user, request, TrackSort::Key, None, Some("rock"), &filter).await?;
    assert_eq!((filtered.total, filtered.items.len()), (3, 1));
    assert_eq!(filtered.items[0].track_number, Some(1));
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn import_during_count_is_visible_only_on_the_next_request(db: PgPool) -> anyhow::Result<()> {
    seed(&db).await?;
    let mut import = db.begin().await?;
    sqlx::query("SELECT pg_advisory_xact_lock(42)").execute(&mut *import).await?;
    sqlx::query(
        "INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,
                 original_file_name,mime_type,file_size,content_hash,created_at)
                 SELECT gen_random_uuid(),'New','new',id,180,'new','new','audio/mpeg',1,'new',now()
                 FROM artists LIMIT 1",
    )
    .execute(&mut *import)
    .await?;

    // Hold the count after it takes its snapshot, then commit the import before
    // the query that reads the page. No assumptions about query timing.
    let request = PageRequest::new(Some(2), Some(10));
    let reader = page(
        &db,
        Uuid::nil(),
        |q| {
            q.push(" CROSS JOIN pg_advisory_xact_lock(42)");
        },
        |q| {
            q.push("t.id");
        },
        request,
    );
    let writer = async {
        while !sqlx::query_scalar::<_, bool>(
            "SELECT EXISTS(SELECT FROM pg_locks WHERE locktype='advisory' AND NOT granted
             AND pg_backend_pid()=ANY(pg_blocking_pids(pid)))",
        )
        .fetch_one(&mut *import)
        .await?
        {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        import.commit().await
    };
    let (before, committed) =
        tokio::time::timeout(Duration::from_secs(5), async { tokio::join!(reader, writer) }).await?;
    committed?;
    let before = before?;
    assert_eq!((before.total, before.items.len()), (13, 3));
    let after = list(&db, Uuid::nil(), request, TrackSort::Title, None, None, &TrackFilter::default()).await?;
    assert_eq!((after.total, after.items.len()), (14, 4));
    Ok(())
}
