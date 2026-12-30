// SPDX-License-Identifier: AGPL-3.0-only

#![cfg(feature = "integration-tests")]

use app::library::playlists::{self, MembershipChange, PlaylistRequest};
use app::paging::PageRequest;
use app::sync::actions::{self, Action, Batch};
use chrono::{Duration, Utc};
use media::mert;
use serde_json::{Value, json};
use sqlx::PgPool;
use uuid::Uuid;

async fn snapshot_json(db: &PgPool, storage: &app::storage::Storage, user: Uuid) -> anyhow::Result<Value> {
    let export = app::sync::snapshot(db, storage, user).await?.finish().await?;
    Ok(serde_json::from_reader(export.file.into_std().await)?)
}

async fn fixture(db: &PgPool) -> anyhow::Result<(Uuid, Uuid, Vec<Uuid>)> {
    let user = Uuid::now_v7();
    let artist = Uuid::now_v7();
    sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES ($1,'offline','unused',now())")
        .bind(user)
        .execute(db)
        .await?;
    sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
        .bind(artist)
        .execute(db)
        .await?;
    let mut tracks = Vec::new();
    for n in 0..3 {
        let id = Uuid::now_v7();
        sqlx::query("INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,mime_type,file_size,content_hash,created_at)
            VALUES ($1,'Song','song',$2,12,$3,$3,'audio/mpeg',15,$4,now())")
            .bind(id).bind(artist).bind(format!("music/{n}.mp3")).bind(format!("hash{n}")).execute(db).await?;
        tracks.push(id);
    }
    let server = sqlx::query_scalar("SELECT id FROM sync_identity").fetch_one(db).await?;
    Ok((user, server, tracks))
}

fn action(kind: &str, entity: Option<Uuid>, payload: Value) -> Action {
    Action {
        id: Uuid::now_v7(),
        kind: kind.to_owned(),
        entity_id: entity,
        occurred_at: Utc::now() - Duration::days(40),
        payload,
    }
}
fn batch(user: Uuid, server: Uuid, actions: &[Action]) -> anyhow::Result<Batch> {
    Ok(serde_json::from_value(json!({"userId":user,"serverId":server,"actions":actions}))?)
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn artist_pages_top_and_snapshot_share_play_count_order(db: PgPool) -> anyhow::Result<()> {
    let (user, _, tracks) = fixture(&db).await?;
    let directory = tempfile::tempdir()?;
    let storage = app::storage::Storage::open(directory.path())?;
    sqlx::query("INSERT INTO track_artists(track_id,artist_id,position) SELECT id,artist_id,0 FROM tracks")
        .execute(&db)
        .await?;
    let artist = sqlx::query_scalar::<_, Uuid>("SELECT id FROM artists").fetch_one(&db).await?;
    // The most played song sorts last by title and has fewer recent plays.
    sqlx::query("UPDATE tracks SET title='Zulu' WHERE id=$1").bind(tracks[2]).execute(&db).await?;
    sqlx::query(
        "INSERT INTO track_stats(track_id,play_count,popularity_score,skipped_early_count)
         VALUES ($1,5,0.6,0), ($2,10,0.5,0)",
    )
    .bind(tracks[1])
    .bind(tracks[2])
    .execute(&db)
    .await?;

    let expected = [tracks[2], tracks[1], tracks[0]];
    let top = app::catalog::artists::top_tracks(&db, user, artist, 2).await?;
    assert_eq!(top.iter().map(|t| t.id).collect::<Vec<_>>(), expected[..2]);
    let mut pages = Vec::new();
    for page in 1..=2 {
        let detail = app::catalog::artists::detail(&db, user, artist, PageRequest::new(Some(page), Some(2))).await?;
        pages.extend(detail.tracks.items.iter().map(|t| t.id));
    }
    assert_eq!(pages, expected);
    let snapshot = snapshot_json(&db, &storage, user).await?;
    let ids = snapshot["tracks"].as_array().unwrap().iter().map(|t| &t["id"]).collect::<Vec<_>>();
    assert_eq!(json!(ids), json!(expected));

    sqlx::query("UPDATE track_stats SET play_count=10 WHERE track_id=$1").bind(tracks[1]).execute(&db).await?;
    let updated = snapshot_json(&db, &storage, user).await?;
    assert_eq!(updated["tracks"][0]["id"], json!(tracks[1]));
    let top = app::catalog::artists::top_tracks(&db, user, artist, 1).await?;
    assert_eq!(top[0].id, tracks[1]);
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn offline_history_is_bounded_and_merges_out_of_order_plays(db: PgPool) -> anyhow::Result<()> {
    let (user, server, tracks) = fixture(&db).await?;
    let directory = std::env::temp_dir().join(format!("caimack-sync-actions-{}", Uuid::now_v7()));
    let storage = app::storage::Storage::open(&directory)?;
    let mut newer = action("history", None, json!({"trackId":tracks[0],"listenedSeconds":11,"playbackPosition":11}));
    newer.occurred_at = Utc::now() - Duration::hours(2);
    let mut older = action("history", None, json!({"trackId":tracks[0],"listenedSeconds":11,"playbackPosition":5}));
    older.occurred_at = newer.occurred_at - Duration::minutes(10);
    actions::exchange(&db, &storage, user, batch(user, server, &[newer, older])?).await?;
    let positions: Vec<i32> = sqlx::query_scalar("SELECT playback_position FROM listening_history WHERE user_id=$1")
        .bind(user)
        .fetch_all(&db)
        .await?;
    assert_eq!(positions, vec![11], "an older offline event must not rewind a newer history entry");

    sqlx::query(
        "INSERT INTO listening_history(id,user_id,track_id,played_at,playback_position)
        SELECT gen_random_uuid(),$1,$2,now()-interval '1 day',0 FROM generate_series(1,1100)",
    )
    .bind(user)
    .bind(tracks[1])
    .execute(&db)
    .await?;
    let latest = action("history", None, json!({"trackId":tracks[2],"listenedSeconds":11,"playbackPosition":11}));
    actions::exchange(&db, &storage, user, batch(user, server, &[latest])?).await?;
    let count: i64 =
        sqlx::query_scalar("SELECT count(*) FROM listening_history WHERE user_id=$1").bind(user).fetch_one(&db).await?;
    assert_eq!(count, 1000);
    std::fs::remove_dir_all(directory)?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn offline_playlist_deletion_removes_cover_renditions_and_can_be_retried(db: PgPool) -> anyhow::Result<()> {
    let (user, server, _) = fixture(&db).await?;
    let directory = std::env::temp_dir().join(format!("caimack-sync-delete-{}", Uuid::now_v7()));
    let storage = app::storage::Storage::open(&directory)?;
    let playlist = app::library::playlists::create(
        &db,
        user,
        app::library::playlists::PlaylistRequest { name: "Covered".into(), description: None, is_public: false },
    )
    .await?;
    let cover = format!("playlists/{}.webp", playlist.id.simple());
    for size in [app::storage::CoverSize::Full, app::storage::CoverSize::Thumb, app::storage::CoverSize::Large] {
        let path = app::storage::Storage::cover_variant(&cover, size);
        std::fs::write(storage.resolve(&path)?, b"cover")?;
    }
    sqlx::query("UPDATE playlists SET cover_path=$2 WHERE id=$1").bind(playlist.id).bind(&cover).execute(&db).await?;
    let edits = vec![action("playlistDelete", Some(playlist.id), json!({}))];
    // A receipt failure rolls back the deletion and must leave its files intact.
    sqlx::query("ALTER TABLE sync_receipts ADD CONSTRAINT reject_receipt CHECK (false) NOT VALID").execute(&db).await?;
    assert!(actions::exchange(&db, &storage, user, batch(user, server, &edits)?).await.is_err());
    assert_eq!(std::fs::read_dir(directory.join("playlists"))?.count(), 3);
    assert!(
        sqlx::query_scalar::<_, bool>("SELECT EXISTS(SELECT 1 FROM playlists WHERE id=$1)")
            .bind(playlist.id)
            .fetch_one(&db)
            .await?
    );
    sqlx::query("ALTER TABLE sync_receipts DROP CONSTRAINT reject_receipt").execute(&db).await?;
    let first = actions::exchange(&db, &storage, user, batch(user, server, &edits)?).await?;
    assert_eq!(actions::exchange(&db, &storage, user, batch(user, server, &edits)?).await?, first);
    assert_eq!(std::fs::read_dir(directory.join("playlists"))?.count(), 0);
    std::fs::remove_dir_all(directory)?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn concurrent_retries_do_not_duplicate_events_or_change_offline_timestamps(db: PgPool) -> anyhow::Result<()> {
    let (user, server, tracks) = fixture(&db).await?;
    let directory = std::env::temp_dir().join(format!("caimack-sync-actions-{}", Uuid::now_v7()));
    let storage = app::storage::Storage::open(&directory)?;
    let events = vec![
        action(
            "signal",
            None,
            json!({"type":"trackCompleted","trackId":tracks[0],"listenedSeconds":11,"durationSeconds":12,"source":"radio"}),
        ),
        action("history", None, json!({"trackId":tracks[0],"listenedSeconds":11,"playbackPosition":11})),
    ];
    let (a, b) = tokio::join!(
        actions::exchange(&db, &storage, user, batch(user, server, &events)?),
        actions::exchange(&db, &storage, user, batch(user, server, &events)?)
    );
    assert_eq!(a?, b?);
    assert_eq!(sqlx::query_scalar::<_, i64>("SELECT count(*) FROM playback_events").fetch_one(&db).await?, 1);
    assert_eq!(sqlx::query_scalar::<_, i64>("SELECT count(*) FROM listening_history").fetch_one(&db).await?, 1);
    let timestamp: chrono::DateTime<Utc> =
        sqlx::query_scalar("SELECT occurred_at FROM playback_events").fetch_one(&db).await?;
    assert!((timestamp - events[0].occurred_at).num_milliseconds().abs() < 1);
    std::fs::remove_dir_all(directory)?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn playlist_edits_merge_members_and_independent_fields_and_do_not_resurrect_deleted_tracks(
    db: PgPool,
) -> anyhow::Result<()> {
    let (user, server, tracks) = fixture(&db).await?;
    let directory = std::env::temp_dir().join(format!("caimack-sync-actions-{}", Uuid::now_v7()));
    let storage = app::storage::Storage::open(&directory)?;
    let playlist = Uuid::now_v7();
    let create = vec![
        action("playlistCreate", Some(playlist), json!({"name":"First"})),
        action("playlistAdd", Some(playlist), json!({"trackIds":tracks})),
    ];
    actions::exchange(&db, &storage, user, batch(user, server, &create)?).await?;
    sqlx::query("UPDATE playlists SET description='Edited on PC' WHERE id=$1").bind(playlist).execute(&db).await?;
    sqlx::query("DELETE FROM playlist_tracks WHERE playlist_id=$1 AND track_id=$2")
        .bind(playlist)
        .bind(tracks[0])
        .execute(&db)
        .await?;
    let edits = vec![
        action("playlistUpdate", Some(playlist), json!({"name":"Edited on phone"})),
        action("playlistOrder", Some(playlist), json!({"trackIds":[tracks[1],tracks[0]]})),
    ];
    actions::exchange(&db, &storage, user, batch(user, server, &edits)?).await?;
    let row: (String, String) =
        sqlx::query_as("SELECT name,description FROM playlists WHERE id=$1").bind(playlist).fetch_one(&db).await?;
    assert_eq!(row, ("Edited on phone".into(), "Edited on PC".into()));
    let members: Vec<Uuid> =
        sqlx::query_scalar("SELECT track_id FROM playlist_tracks WHERE playlist_id=$1 ORDER BY position")
            .bind(playlist)
            .fetch_all(&db)
            .await?;
    assert_eq!(members, vec![tracks[1], tracks[2]]);
    std::fs::remove_dir_all(directory)?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn playlist_memberships_copy_and_offline_edits_preserve_independent_changes(db: PgPool) -> anyhow::Result<()> {
    let (user, server, tracks) = fixture(&db).await?;
    let directory = std::env::temp_dir().join(format!("caimack-playlists-{}", Uuid::now_v7()));
    let storage = app::storage::Storage::open(&directory)?;
    let request = || PlaylistRequest { name: "Playlist".into(), description: None, is_public: false };
    let key = Uuid::now_v7();
    let initial = [tracks[1], tracks[0]];
    let (first, retry) = tokio::join!(
        playlists::create_with_tracks_once(&db, user, request(), &initial, Some(key)),
        playlists::create_with_tracks_once(&db, user, request(), &initial, Some(key)),
    );
    let source = first?.id;
    assert_eq!(source, retry?.id);
    assert_eq!(source, key);
    let replay =
        [action("playlistCreate", Some(source), json!({"name":"Playlist","requestId":key,"trackIds":initial}))];
    let receipt = actions::exchange(&db, &storage, user, batch(user, server, &replay)?).await?;
    assert_eq!(receipt["results"][0]["status"], "applied");
    let destination = Uuid::now_v7();
    let create = [action(
        "playlistCreate",
        Some(destination),
        json!({"name":"Offline","requestId":destination,"trackIds":[tracks[0]]}),
    )];
    actions::exchange(&db, &storage, user, batch(user, server, &create)?).await?;
    assert_eq!(
        playlists::create_with_tracks_once(&db, user, request(), &[tracks[0]], Some(destination)).await?.id,
        destination,
    );
    let legacy = playlists::create_with_tracks(&db, user, request(), &[tracks[0]]).await?.id;
    sqlx::query("UPDATE playlist_tracks SET added_at = NULL WHERE playlist_id = $1").bind(legacy).execute(&db).await?;
    assert!(playlists::detail(&db, user, legacy).await?.track_added_at.is_empty());

    let membership = playlists::memberships(&db, user, tracks[1]).await?;
    assert_eq!(membership.len(), 3);
    assert_eq!(
        membership.iter().filter(|item| item.contains_track).map(|item| item.playlist.id).collect::<Vec<_>>(),
        vec![source]
    );
    let copied = playlists::copy_tracks(&db, user, source, destination).await?;
    assert_eq!((copied.changed, copied.unchanged), (1, 1));
    assert_eq!(playlists::track_ids(&db, user, destination).await?, vec![tracks[0], tracks[1]]);
    let duplicate = playlists::copy_tracks(&db, user, source, destination).await?;
    assert_eq!((duplicate.changed, duplicate.unchanged), (0, 2));

    let edits = [action("playlistRemove", Some(destination), json!({"trackIds":[tracks[0]]}))];
    let (phone, web) = tokio::join!(
        actions::exchange(&db, &storage, user, batch(user, server, &edits)?),
        playlists::add_tracks(&db, user, destination, &tracks[2..]),
    );
    assert_eq!(phone?["results"][0]["status"], "applied");
    web?;
    actions::exchange(&db, &storage, user, batch(user, server, &edits)?).await?;
    let remove_again = MembershipChange { track_ids: vec![tracks[0]], present: false };
    assert_eq!(playlists::change_membership(&db, user, destination, remove_again).await?.changed, 0);
    let detail = playlists::detail(&db, user, destination).await?;
    assert_eq!(detail.tracks.iter().map(|track| track.id).collect::<Vec<_>>(), vec![tracks[1], tracks[2]]);
    assert_eq!(detail.track_added_at.len(), 2);

    let other = Uuid::now_v7();
    sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES ($1,'other','unused',now())")
        .bind(other)
        .execute(&db)
        .await?;
    assert!(playlists::memberships(&db, other, tracks[1]).await?.is_empty());
    assert!(playlists::track_ids(&db, other, source).await.is_err());
    let change = MembershipChange { track_ids: vec![tracks[1]], present: false };
    assert!(playlists::change_membership(&db, other, destination, change).await.is_err());
    playlists::delete(&db, &storage, user, source).await?;
    assert!(playlists::create_with_tracks_once(&db, user, request(), &tracks, Some(key)).await.is_err());
    let replay = [action("playlistCreate", Some(source), json!({"name":"Playlist","requestId":key}))];
    let receipt = actions::exchange(&db, &storage, user, batch(user, server, &replay)?).await?;
    assert_eq!(receipt["results"][0]["status"], "rejected");
    std::fs::remove_dir_all(directory)?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn a_rejected_edit_does_not_block_following_actions_and_receipts_bind_the_payload(
    db: PgPool,
) -> anyhow::Result<()> {
    let (user, server, tracks) = fixture(&db).await?;
    let directory = std::env::temp_dir().join(format!("caimack-sync-actions-{}", Uuid::now_v7()));
    let storage = app::storage::Storage::open(&directory)?;
    let mut edits = vec![
        action("playlistUpdate", Some(Uuid::now_v7()), json!({"name":"Deleted elsewhere"})),
        action("favorite", Some(tracks[0]), json!({"value":true})),
    ];
    let result = actions::exchange(&db, &storage, user, batch(user, server, &edits)?).await?;
    assert_eq!(result["results"][0]["status"], "rejected");
    assert_eq!(result["results"][1]["status"], "applied");
    assert_eq!(sqlx::query_scalar::<_, i64>("SELECT count(*) FROM favorites").fetch_one(&db).await?, 1);
    let replay = actions::exchange(&db, &storage, user, batch(user, server, &edits)?).await?;
    assert_eq!(replay, result);
    edits[1].payload = json!({"value":false});
    assert!(matches!(
        actions::exchange(&db, &storage, user, batch(user, server, &edits)?).await,
        Err(app::AppError::Conflict(_))
    ));
    assert!(matches!(
        actions::exchange(&db, &storage, user, batch(user, Uuid::now_v7(), &[])?).await,
        Err(app::AppError::Conflict(_))
    ));
    std::fs::remove_dir_all(directory)?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn metadata_exports_keep_audio_identity_but_replacements_change_it(db: PgPool) -> anyhow::Result<()> {
    let (user, _, tracks) = fixture(&db).await?;
    let directory = std::env::temp_dir().join(format!("caimack-sync-{}", Uuid::now_v7()));
    let storage = app::storage::Storage::open(&directory)?;
    let before = snapshot_json(&db, &storage, user).await?;
    sqlx::query("UPDATE tracks SET media_cache_hash=content_hash,content_hash='tagged' WHERE id=$1")
        .bind(tracks[0])
        .execute(&db)
        .await?;
    let tagged = snapshot_json(&db, &storage, user).await?;
    assert_eq!(before["files"][0]["audioVersion"], tagged["files"][0]["audioVersion"]);
    assert_ne!(before["files"][0]["fileHash"], tagged["files"][0]["fileHash"]);
    sqlx::query("UPDATE tracks SET media_cache_hash=NULL,content_hash='new-audio' WHERE id=$1")
        .bind(tracks[0])
        .execute(&db)
        .await?;
    let replaced = snapshot_json(&db, &storage, user).await?;
    assert_ne!(tagged["files"][0]["audioVersion"], replaced["files"][0]["audioVersion"]);
    std::fs::remove_dir_all(directory)?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn external_tag_edits_keep_the_encoded_audio_identity(db: PgPool) -> anyhow::Result<()> {
    let (user, _, tracks) = fixture(&db).await?;
    let directory = std::env::temp_dir().join(format!("caimack-sync-{}", Uuid::now_v7()));
    let storage = app::storage::Storage::open(&directory)?;
    let path = directory.join("music/0.mp3");
    let original = b"ID3\x04\x00\x00\x00\x00\x00\x05helloENCODED AUDIO";
    std::fs::write(&path, original)?;
    let before = snapshot_json(&db, &storage, user).await?;
    let edited = b"ID3\x04\x00\x00\x00\x00\x00\x07goodbyeENCODED AUDIO";
    std::fs::write(&path, edited)?;
    sqlx::query("UPDATE tracks SET content_hash=$2,media_cache_hash=NULL WHERE id=$1")
        .bind(tracks[0])
        .bind(app::sync::hash(edited))
        .execute(&db)
        .await?;
    let after = snapshot_json(&db, &storage, user).await?;
    assert_eq!(before["files"][0]["audioVersion"], after["files"][0]["audioVersion"]);
    let replacement = b"ID3\x04\x00\x00\x00\x00\x00\x07goodbyeDIFFERENT AUDIO";
    std::fs::write(&path, replacement)?;
    sqlx::query("UPDATE tracks SET content_hash=$2,media_cache_hash=NULL WHERE id=$1")
        .bind(tracks[0])
        .bind(app::sync::hash(replacement))
        .execute(&db)
        .await?;
    let replaced = snapshot_json(&db, &storage, user).await?;
    assert_ne!(after["files"][0]["audioVersion"], replaced["files"][0]["audioVersion"]);
    std::fs::remove_dir_all(directory)?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn snapshot_preserves_rich_lyrics_and_provider_attribution(db: PgPool) -> anyhow::Result<()> {
    let (user, _, tracks) = fixture(&db).await?;
    let directory = std::env::temp_dir().join(format!("caimack-rich-sync-{}", Uuid::now_v7()));
    let storage = app::storage::Storage::open(&directory)?;
    let lines = json!([{"at":1000,"text":"Hello","words":[{"at":1000,"end":2000,"text":"Hello"}]}]);
    sqlx::query("INSERT INTO track_lyrics(track_id,plain,synced,source,provider,source_format,attribution,original_lyrics,updated_at)
        VALUES($1,'Hello',$2,2,'Test provider','ttml',$3,'original rich text',now())")
        .bind(tracks[0]).bind(&lines).bind(json!({"url":"https://example.test/lyrics"})).execute(&db).await?;
    let snapshot = snapshot_json(&db, &storage, user).await?;
    let lyric = &snapshot["lyrics"][tracks[0].to_string()];
    assert_eq!(lyric["lines"], lines);
    assert_eq!(lyric["provider"], "Test provider");
    assert_eq!(lyric["source"], "Provider");
    assert_eq!(lyric["syncType"], "syllable");
    assert_eq!(lyric["attribution"]["url"], "https://example.test/lyrics");
    std::fs::remove_dir_all(directory)?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn metadata_only_exports_preserve_provider_lyrics(db: PgPool) -> anyhow::Result<()> {
    let (_, _, tracks) = fixture(&db).await?;
    sqlx::query("INSERT INTO track_lyrics(track_id,plain,synced,source,updated_at) VALUES($1,'Words','[]',2,now())")
        .bind(tracks[0])
        .execute(&db)
        .await?;
    sqlx::query("UPDATE tracks SET media_cache_hash=content_hash,content_hash='tag-export' WHERE id=$1")
        .bind(tracks[0])
        .execute(&db)
        .await?;
    let count: i64 = sqlx::query_scalar("SELECT count(*) FROM track_lyrics WHERE track_id=$1")
        .bind(tracks[0])
        .fetch_one(&db)
        .await?;
    assert_eq!(count, 1, "embedding artwork must not delete provider lyrics");
    sqlx::query("UPDATE tracks SET media_cache_hash=NULL,content_hash='replacement' WHERE id=$1")
        .bind(tracks[0])
        .execute(&db)
        .await?;
    let count: i64 = sqlx::query_scalar("SELECT count(*) FROM track_lyrics WHERE track_id=$1")
        .bind(tracks[0])
        .fetch_one(&db)
        .await?;
    assert_eq!(count, 0, "replacing the audio must invalidate provider lyrics");
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn duration_edits_restart_provider_lookup_after_audio_identity_migration(db: PgPool) -> anyhow::Result<()> {
    let (_, _, tracks) = fixture(&db).await?;
    sqlx::query(
        "UPDATE enrichment_jobs SET last_outcome='not_found',next_attempt_at=now()+interval '7 days' WHERE track_id=$1",
    )
    .bind(tracks[0])
    .execute(&db)
    .await?;
    sqlx::query("UPDATE tracks SET duration_seconds=duration_seconds+1 WHERE id=$1")
        .bind(tracks[0])
        .execute(&db)
        .await?;
    let outcomes: Vec<Option<String>> =
        sqlx::query_scalar("SELECT last_outcome FROM enrichment_jobs WHERE track_id=$1")
            .bind(tracks[0])
            .fetch_all(&db)
            .await?;
    assert_eq!(outcomes, vec![None, None]);
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn concurrent_cold_snapshots_share_the_audio_hash(db: PgPool) -> anyhow::Result<()> {
    let (user, _, tracks) = fixture(&db).await?;
    let directory = tempfile::tempdir()?;
    let storage = app::storage::Storage::open(directory.path())?;
    let bytes = b"\xff\xfbfixture-audio";
    std::fs::write(storage.resolve("music/0.mp3")?, bytes)?;
    // A second upsert would hide duplicate work behind the same final hash.
    sqlx::raw_sql(
        "CREATE FUNCTION reject_rehash() RETURNS trigger LANGUAGE plpgsql AS $$
         BEGIN RAISE EXCEPTION 'duplicate audio hash'; END $$;
         CREATE TRIGGER reject_rehash BEFORE UPDATE ON sync_audio_payloads
         FOR EACH ROW EXECUTE FUNCTION reject_rehash();",
    )
    .execute(&db)
    .await?;
    let (first, second) = tokio::try_join!(snapshot_json(&db, &storage, user), snapshot_json(&db, &storage, user))?;
    assert_eq!(first["files"], second["files"]);
    assert_eq!(first["files"][0]["id"], json!(tracks[0]));
    assert_eq!(first["files"][0]["audioVersion"], app::sync::hash(bytes));
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn snapshot_preserves_playlist_order_visibility_and_missing_dates(db: PgPool) -> anyhow::Result<()> {
    let (user, _, tracks) = fixture(&db).await?;
    let directory = tempfile::tempdir()?;
    let storage = app::storage::Storage::open(directory.path())?;
    let other = Uuid::now_v7();
    sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES ($1,'other','unused',now())")
        .bind(other)
        .execute(&db)
        .await?;
    let mut ids = Vec::new();
    for (owner, public) in [(user, false), (other, true), (other, false)] {
        let id = Uuid::now_v7();
        ids.push(id);
        sqlx::query(
            "INSERT INTO playlists(id,name,user_id,is_public,created_at,updated_at)
                     VALUES ($1,'List',$2,$3,now(),now())",
        )
        .bind(id)
        .bind(owner)
        .bind(public)
        .execute(&db)
        .await?;
        sqlx::query(
            "INSERT INTO playlist_tracks(id,playlist_id,track_id,position,added_at)
                     VALUES (gen_random_uuid(),$1,$2,2,NULL), (gen_random_uuid(),$1,$3,1,'2026-01-02T03:04:05Z')",
        )
        .bind(id)
        .bind(tracks[0])
        .bind(tracks[1])
        .execute(&db)
        .await?;
    }
    let snapshot = snapshot_json(&db, &storage, user).await?;
    let order = json!([tracks[1], tracks[0]]);
    let dates = json!({ (tracks[1].to_string()): "2026-01-02T03:04:05Z" });
    assert_eq!(snapshot["playlistTracks"], json!({(ids[0].to_string()):order, (ids[1].to_string()):order}));
    assert_eq!(snapshot["playlistTrackAddedAt"], json!({(ids[0].to_string()):dates, (ids[1].to_string()):dates}));
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn vector_export_keeps_protocol_one_and_checks_the_snapshot_version(db: PgPool) -> anyhow::Result<()> {
    let empty = app::sync::vectors(&db, None).await?;
    let data: Value = serde_json::from_reader(empty.export.unwrap().file.into_std().await)?;
    assert_eq!(data, json!({"protocol":1,"items":[]}));

    let (user, _, tracks) = fixture(&db).await?;
    let directory = tempfile::tempdir()?;
    let storage = app::storage::Storage::open(directory.path())?;
    let mut vector = vec![0.0_f32; mert::DIMENSION];
    vector[..2].copy_from_slice(&[0.25, -0.5]);
    sqlx::query(
        "INSERT INTO track_embeddings(track_id,vector,dimension,model_id,strategy,source_hash,succeeded,analyzed_at)
         VALUES ($1,$2,$3,$4,$5,'hash0',true,now())",
    )
    .bind(tracks[0])
    .bind(&vector)
    .bind(mert::DIMENSION as i32)
    .bind(mert::MODEL_ID)
    .bind(mert::windows::STRATEGY)
    .execute(&db)
    .await?;
    let snapshot = snapshot_json(&db, &storage, user).await?;
    let expected = snapshot["vectorVersion"].as_str().unwrap();
    assert_ne!(expected, empty.version);
    let result = app::sync::vectors(&db, Some(expected)).await?;
    assert_eq!(result.version, expected);
    let data: Value = serde_json::from_reader(result.export.unwrap().file.into_std().await)?;
    assert_eq!(
        data,
        json!({"protocol":1,"items":[{
            "trackId":tracks[0],"modelId":mert::MODEL_ID,"strategy":mert::windows::STRATEGY,
            "dimension":mert::DIMENSION,"sourceHash":"hash0","vector":vector
        }]})
    );

    // A backfill can replace the vector without changing the source or timestamp.
    sqlx::query("UPDATE track_embeddings SET vector[1] = 0.75").execute(&db).await?;
    let changed = app::sync::vectors(&db, Some(expected)).await?;
    assert!(changed.export.is_none());
    assert_ne!(changed.version, expected);
    assert_eq!(snapshot_json(&db, &storage, user).await?["vectorVersion"], changed.version);

    // Replacing audio invalidates the old embedding even before reanalysis.
    sqlx::query("UPDATE tracks SET content_hash = 'replacement' WHERE id = $1").bind(tracks[0]).execute(&db).await?;
    let stale = app::sync::vectors(&db, Some(&changed.version)).await?;
    assert!(stale.export.is_none());
    assert_eq!(stale.version, empty.version);
    sqlx::query("UPDATE track_embeddings SET analyzed_at = now()").execute(&db).await?;
    let retry = app::sync::vectors(&db, Some(&stale.version)).await?;
    let data: Value = serde_json::from_reader(retry.export.unwrap().file.into_std().await)?;
    assert_eq!(data, json!({"protocol":1,"items":[]}));

    sqlx::query("UPDATE track_embeddings SET source_hash = 'replacement'").execute(&db).await?;
    let fresh = snapshot_json(&db, &storage, user).await?;
    let expected = fresh["vectorVersion"].as_str().unwrap();
    assert_ne!(expected, stale.version);
    let result = app::sync::vectors(&db, Some(expected)).await?;
    let data: Value = serde_json::from_reader(result.export.unwrap().file.into_std().await)?;
    assert_eq!(data["items"][0]["sourceHash"], "replacement");
    assert_eq!(data["items"][0]["vector"][0], 0.75);
    Ok(())
}

async fn revisions(db: &PgPool, user: Uuid) -> anyhow::Result<app::sync::Status> {
    Ok(app::sync::status(&mut *db.acquire().await?, user, Some("index")).await?)
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn catalog_batches_only_advance_sync_for_committed_changes(db: PgPool) -> anyhow::Result<()> {
    let (user, _, _) = fixture(&db).await?;
    let before = revisions(&db, user).await?;
    let insert = "INSERT INTO genres(id,name,normalized_name,created_at)
                  SELECT md5(i::text)::uuid, 'Genre '||i, 'genre '||i, now() FROM generate_series(1,100) i
                  ON CONFLICT DO NOTHING";
    let mut tx = db.begin().await?;
    sqlx::query(insert).execute(&mut *tx).await?;
    assert_eq!(before, revisions(&db, user).await?);
    tx.rollback().await?;
    assert_eq!(before, revisions(&db, user).await?);

    let counter = "SELECT sum(changes)::bigint FROM sync_revision_counters WHERE scope='catalog'";
    let start: i64 = sqlx::query_scalar(counter).fetch_one(&db).await?;
    sqlx::query(insert).execute(&db).await?;
    let added = revisions(&db, user).await?;
    assert_ne!(before.catalog_revision, added.catalog_revision);
    assert_eq!(before.state_revision, added.state_revision);
    sqlx::query(insert).execute(&db).await?;
    sqlx::query("UPDATE genres SET name = 'empty' WHERE false").execute(&db).await?;
    assert_eq!(added, revisions(&db, user).await?);
    sqlx::query("UPDATE genres SET name = upper(name)").execute(&db).await?;
    let edited = revisions(&db, user).await?;
    assert_ne!(added.catalog_revision, edited.catalog_revision);
    sqlx::query("DELETE FROM genres").execute(&db).await?;
    assert_ne!(edited.catalog_revision, revisions(&db, user).await?.catalog_revision);
    assert_eq!(sqlx::query_scalar::<_, i64>(counter).fetch_one(&db).await?, start + 3);
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn revisions_isolate_accounts_and_follow_playlist_visibility(db: PgPool) -> anyhow::Result<()> {
    let (a, _, tracks) = fixture(&db).await?;
    let b = Uuid::now_v7();
    sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES($1,'b','unused',now())")
        .bind(b)
        .execute(&db)
        .await?;
    let first = revisions(&db, a).await?;
    let other = revisions(&db, b).await?;
    assert!(serde_json::to_vec(&first)?.len() < 1024);
    assert_eq!(first, revisions(&db, a).await?);
    app::library::favorites::add(&db, a, tracks[0]).await?;
    let liked = revisions(&db, a).await?;
    assert_eq!(first.catalog_revision, liked.catalog_revision);
    assert_ne!(first.state_revision, liked.state_revision);
    assert_eq!(other, revisions(&db, b).await?);
    let temp = tempfile::tempdir()?;
    let storage = app::storage::Storage::open(temp.path())?;
    let (state, revision) = app::sync::export(&db, &storage, a, Some("index"), Some(&first.catalog_revision)).await?;
    let value: Value = serde_json::from_reader(state.finish().await?.file.into_std().await)?;
    assert_eq!(revision, liked);
    assert_eq!(value["favoriteIds"], json!([tracks[0]]));
    assert_eq!(value["stateRevision"], liked.state_revision);
    for key in ["files", "tracks", "waveforms", "vectorVersion", "lyrics"] {
        assert!(value.get(key).is_none());
    }
    assert_eq!(liked, revisions(&db, a).await?);
    let playlist =
        playlists::create(&db, a, PlaylistRequest { name: "Private".into(), description: None, is_public: false })
            .await?;
    assert_eq!(other, revisions(&db, b).await?);
    sqlx::query("UPDATE playlists SET is_public=true WHERE id=$1").bind(playlist.id).execute(&db).await?;
    let public = revisions(&db, b).await?;
    assert_ne!(other.state_revision, public.state_revision);
    sqlx::query("INSERT INTO playlist_tracks(id,playlist_id,track_id,position) VALUES(gen_random_uuid(),$1,$2,0)")
        .bind(playlist.id)
        .bind(tracks[1])
        .execute(&db)
        .await?;
    let member = revisions(&db, b).await?;
    assert_ne!(public.state_revision, member.state_revision);
    sqlx::query("UPDATE playlists SET is_public=false WHERE id=$1").bind(playlist.id).execute(&db).await?;
    let private = revisions(&db, b).await?;
    assert_ne!(private.state_revision, member.state_revision);
    sqlx::query("DELETE FROM playlists WHERE id=$1").bind(playlist.id).execute(&db).await?;
    assert_eq!(private, revisions(&db, b).await?);
    assert_ne!(private.state_revision, app::sync::status(&mut *db.acquire().await?, b, None).await?.state_revision);
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn revisions_commit_with_rows_and_detect_external_images(db: PgPool) -> anyhow::Result<()> {
    let (user, _, tracks) = fixture(&db).await?;
    let initial = revisions(&db, user).await?;
    let refreshed = app::sync::status(&mut *db.acquire().await?, user, Some("refreshed")).await?;
    assert_eq!(initial.catalog_revision, refreshed.catalog_revision);
    assert_ne!(initial.state_revision, refreshed.state_revision);
    let mut tx = db.begin().await?;
    sqlx::query("UPDATE tracks SET title='Pending' WHERE id=$1").bind(tracks[0]).execute(&mut *tx).await?;
    assert_eq!(initial, revisions(&db, user).await?);
    assert_ne!(initial.catalog_revision, app::sync::status(&mut tx, user, Some("index")).await?.catalog_revision);
    tx.rollback().await?;
    assert_eq!(initial, revisions(&db, user).await?);
    let mut tx = db.begin().await?;
    sqlx::query("UPDATE tracks SET title='First' WHERE id=$1").bind(tracks[0]).execute(&mut *tx).await?;
    sqlx::query("UPDATE tracks SET title='Second' WHERE id=$1").bind(tracks[1]).execute(&db).await?;
    let second = revisions(&db, user).await?;
    tx.commit().await?;
    assert_ne!(initial.catalog_revision, second.catalog_revision);
    assert_ne!(second.catalog_revision, revisions(&db, user).await?.catalog_revision);
    let temp = tempfile::tempdir()?;
    let storage = app::storage::Storage::open(temp.path())?;
    let file = storage.resolve("artists/test.webp")?;
    std::fs::write(&file, b"test")?;
    sqlx::query("UPDATE artists SET image_path='artists/test.webp'").execute(&db).await?;
    app::sync::scan_images(&db, &storage).await?;
    let before = revisions(&db, user).await?;
    app::sync::scan_images(&db, &storage).await?;
    assert_eq!(before, revisions(&db, user).await?);
    let (snapshot, version) = app::sync::export(&db, &storage, user, Some("index"), None).await?;
    std::fs::write(&file, b"next")?;
    app::sync::scan_images(&db, &storage).await?;
    assert_eq!(version, before);
    assert_ne!(version.catalog_revision, revisions(&db, user).await?.catalog_revision);
    drop(snapshot);
    Ok(())
}
