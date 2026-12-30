// SPDX-License-Identifier: AGPL-3.0-only
#![cfg(feature = "integration-tests")]
#[allow(dead_code)]
mod common;

use app::catalog::search;
use app::library::playlists::{self, PlaylistRequest};
use sqlx::PgPool;

#[sqlx::test(migrations = "../../../db/migrations")]
async fn catalog_ranks_titles_and_credits_consistently_across_pages(db: PgPool) -> anyhow::Result<()> {
    let user = common::user(&db, "alice", false).await?;
    sqlx::raw_sql(
        "INSERT INTO artists (id, name, normalized_name, created_at)
         VALUES (md5('main')::uuid, 'Echo', 'echo', now()), (md5('guest')::uuid, 'Guest', 'guest', now())",
    )
    .execute(&db)
    .await?;
    for (index, title) in [
        "Echo (Remix)",
        "Echo",
        "Ёлка — Снег",
        "Orbit (feat. Guest)",
        "Satellite",
        "100%_Real",
        "100xxReal",
        "Echo [Remastered]",
    ]
    .iter()
    .enumerate()
    {
        sqlx::query("INSERT INTO tracks (id, title, normalized_title, artist_id, duration_seconds, file_path, original_file_name, mime_type, file_size, content_hash, created_at)
                     VALUES (md5($1)::uuid, $2, $3, md5('main')::uuid, 180, $1, $1, 'audio/mpeg', 1, md5($1), now())")
            .bind(index.to_string()).bind(title).bind(title.to_lowercase()).execute(&db).await?;
    }
    sqlx::raw_sql(
        "INSERT INTO track_artists SELECT id, artist_id, 0 FROM tracks WHERE title <> 'Satellite';
                   INSERT INTO track_artists VALUES (md5('3')::uuid, md5('guest')::uuid, 1)",
    )
    .execute(&db)
    .await?;
    for (q, expected) in [
        ("  ЕЛКА\tснег ", "Ёлка — Снег"),
        ("orbit ft guest", "Orbit (feat. Guest)"),
        ("echo remix", "Echo (Remix)"),
        ("echo remastered", "Echo [Remastered]"),
        ("satelilte", "Satellite"),
        ("satelite", "Satellite"),
        ("sattellite", "Satellite"),
        ("satallite", "Satellite"),
        ("100%_", "100%_Real"),
    ] {
        let results = search::search(&db, user, Some(q), 1).await?;
        assert_eq!(results.tracks.first().map(|t| t.title.as_str()), Some(expected), "{q}");
        assert_eq!(results.top.unwrap().kind, search::SearchResultKind::Track);
        let page = search::search_tracks(&db, user, Some(q), Default::default()).await?;
        assert_eq!(page.total, 1, "{q}");
        assert_eq!(page.items[0].id, results.tracks[0].id);
        let filtered = app::catalog::tracks::list(
            &db,
            user,
            Default::default(),
            Default::default(),
            None,
            Some(q),
            &Default::default(),
        )
        .await?;
        assert_eq!(filtered.total, 1, "{q}");
        assert_eq!(filtered.items[0].id, results.tracks[0].id);
    }
    let echo = search::search_tracks(&db, user, Some("echo"), Default::default()).await?;
    assert_eq!(echo.total, 8);
    assert_eq!(echo.items[0].title, "Echo");
    let guest = search::search_tracks(&db, user, Some("guest"), Default::default()).await?;
    assert_eq!(guest.total, 1);
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
#[ignore = "local timing fixture with 50,000 tracks"]
async fn catalog_search_latency(db: PgPool) -> anyhow::Result<()> {
    let user = common::user(&db, "alice", false).await?;
    // Populate this disposable test database without scheduling enrichment
    // jobs or incrementing sync revision counters for each synthetic row.
    sqlx::raw_sql(
        "ALTER TABLE artists DISABLE TRIGGER USER;
         ALTER TABLE tracks DISABLE TRIGGER USER;
         ALTER TABLE track_artists DISABLE TRIGGER USER;
         INSERT INTO artists(id,name,normalized_name,created_at)
         SELECT md5('artist'||i)::uuid,'Artist '||i,'artist '||i,now() FROM generate_series(1,2000) i;
         INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,mime_type,file_size,content_hash,created_at)
         SELECT md5(i::text)::uuid,title,title,md5('artist'||(1+i%2000))::uuid,180,i||'.mp3',i||'.mp3','audio/mpeg',1,md5(i::text),now()
         FROM (SELECT i, CASE WHEN i = 42 THEN 'satellite' ELSE 'song '||substr(md5(i::text),1,12) END title FROM generate_series(1,50000) i) songs;
         INSERT INTO track_artists SELECT id,artist_id,0 FROM tracks;
         ALTER TABLE artists ENABLE TRIGGER USER;
         ALTER TABLE tracks ENABLE TRIGGER USER;
         ALTER TABLE track_artists ENABLE TRIGGER USER;
         ANALYZE artists; ANALYZE tracks; ANALYZE track_artists;"
    ).execute(&db).await?;
    for term in ["satellite", "artist 1932", "satelilte", "zz", "song"] {
        let mut times = Vec::new();
        for _ in 0..11 {
            let start = std::time::Instant::now();
            let _ = search::search(&db, user, Some(term), 25).await?;
            times.push(start.elapsed());
        }
        times.sort();
        eprintln!("{term}: median {:?}", times[5]);
    }
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn short_search_includes_only_own_and_public_playlists(db: PgPool) -> anyhow::Result<()> {
    let alice = common::user(&db, "alice", false).await?;
    let bob = common::user(&db, "bob", false).await?;
    for (user, name, is_public) in
        [(alice, "No", false), (alice, "Quiet", false), (bob, "Nocturne", true), (bob, "No private", false)]
    {
        playlists::create(&db, user, PlaylistRequest { name: name.into(), description: None, is_public }).await?;
    }
    let results = search::search(&db, alice, Some(" nO "), 25).await?;
    let names: Vec<_> = results.playlists.iter().map(|list| list.name.as_str()).collect();
    assert_eq!(names, ["No", "Nocturne"]);
    assert_eq!(search::search(&db, alice, Some("No"), 1).await?.playlists.len(), 1);
    assert!(search::search(&db, alice, Some("N"), 25).await?.playlists.is_empty());
    Ok(())
}
