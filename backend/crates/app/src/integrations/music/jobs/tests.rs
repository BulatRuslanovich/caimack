// SPDX-License-Identifier: AGPL-3.0-only

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

use serde_json::{Value, json};
use sqlx::PgPool;
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;
use tokio_util::sync::CancellationToken;

use super::super::audio::Scratch;
use super::*;
use crate::integrations::enrichment::EnrichmentQueue;
use crate::storage::Storage;
use crate::upload::Uploads;

const SPOTIFY: &str = "https://open.spotify.com/playlist/0123456789012345678901";

fn candidate(id: &str, title: &str, source: &str, artist: &str) -> Value {
    json!({ "id": id, "title": title, "artist": artist, "source": source, "duration": 10 })
}

async fn fake_sources(
    listener: TcpListener,
    available: Arc<AtomicBool>,
    requests: Arc<AtomicUsize>,
    mp3: Vec<u8>,
    flac: Vec<u8>,
) {
    let mp3 = Arc::new(mp3);
    let flac = Arc::new(flac);
    while let Ok((socket, _)) = listener.accept().await {
        let (available, requests, mp3, flac) = (available.clone(), requests.clone(), mp3.clone(), flac.clone());
        tokio::spawn(async move {
            let mut socket = BufReader::new(socket);
            let mut first = String::new();
            socket.read_line(&mut first).await?;
            let path = first.split_whitespace().nth(1).unwrap_or("");
            let mut length = 0;
            let mut rejected = false;
            loop {
                let mut header = String::new();
                if socket.read_line(&mut header).await? == 0 || header == "\r\n" {
                    break;
                }
                if header.trim().eq_ignore_ascii_case("authorization: OAuth rejected-connection") {
                    rejected = true;
                }
                if let Some(("content-length", content)) = header.to_lowercase().trim().split_once(':') {
                    length = content.trim().parse().unwrap_or_default();
                }
            }
            let mut request = vec![0; length];
            socket.read_exact(&mut request).await?;
            let request: Value = serde_json::from_slice(&request).unwrap_or_default();
            if rejected {
                socket
                    .write_all(b"HTTP/1.1 401 Unauthorized\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
                    .await?;
                return Ok(());
            }
            let json_response = |body: Value| (body.to_string().into_bytes(), "Content-Type: application/json\r\n");
            let (body, headers) = match path {
                "/account/status" => json_response(json!({"result":{"account":{"uid":1}}})),
                "/users/1/likes/tracks" => {
                    requests.fetch_add(1, Ordering::SeqCst);
                    json_response(json!({"result":{"library":{"tracks":[{"id":1},{"id":2}]}}}))
                }
                "/tracks" => json_response(json!({"result":[
                    {"id":1,"title":"First","available":false},
                    {"id":2,"title":"Second","available":false}
                ]})),
                path if path.starts_with("/search?") => json_response(json!({"result":{}})),
                "/spotify" => {
                    let changes = requests.fetch_add(1, Ordering::SeqCst);
                    let tracks = ["First", "Second", "Third"]
                        .into_iter()
                        .enumerate()
                        .map(|(index, title)| candidate(&index.to_string(), title, "spotify", "Artist"))
                        .collect::<Vec<_>>();
                    (json!({ "name": if changes == 0 { "Import mix" } else { "Source changed" }, "tracks": tracks, "partial": false }).to_string().into_bytes(), "Content-Type: application/json\r\n")
                }
                "/search" => {
                    let found = match request["source"].as_str() {
                        Some("soundcloud") => {
                            let mut found = vec![candidate("cover", "Second", "soundcloud", "Another artist")];
                            if available.load(Ordering::SeqCst) {
                                let mut short = candidate("preview", "Second", "soundcloud", "Artist");
                                short["format"] = "flac".into();
                                found.push(short);
                            }
                            found
                        }
                        Some("zvu4no") if available.load(Ordering::SeqCst) => {
                            vec![candidate("mp3", "Second", "zvu4no", "Artist")]
                        }
                        _ => vec![],
                    };
                    (json!(found).to_string().into_bytes(), "Content-Type: application/json\r\n")
                }
                "/download" if request["id"] == "mp3" => (mp3.to_vec(), "X-Audio-Format: mp3\r\n"),
                "/download" if request["id"] == "preview" => (flac.to_vec(), "X-Audio-Format: flac\r\n"),
                _ => (Vec::new(), ""),
            };
            socket
                .write_all(
                    format!("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: {}\r\n{headers}\r\n", body.len())
                        .as_bytes(),
                )
                .await?;
            socket.write_all(&body).await?;
            Ok::<_, std::io::Error>(())
        });
    }
}

async fn audio_fixture(scratch: &Scratch, name: &str, seconds: u32) -> anyhow::Result<Vec<u8>> {
    let path = scratch.file(name);
    let status = tokio::process::Command::new(media::ffmpeg::EXECUTABLE)
        .args([
            "-nostdin",
            "-hide_banner",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440",
            "-t",
            &seconds.to_string(),
        ])
        .arg(&path)
        .status()
        .await?;
    anyhow::ensure!(status.success(), "could not create the audio fixture");
    Ok(tokio::fs::read(path).await?)
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn playlist_recovers_expired_lease_and_retries_in_original_order(db: PgPool) -> anyhow::Result<()> {
    if !media::ffmpeg::is_present().await {
        eprintln!("ffmpeg is required to create test audio");
        return Ok(());
    }
    let scratch = Scratch::new().await?;
    let user = Uuid::now_v7();
    let first = Uuid::now_v7();
    let third = Uuid::now_v7();
    let artist = Uuid::now_v7();
    sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES ($1,'music-test','unused',now())")
        .bind(user)
        .execute(&db)
        .await?;
    sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
        .bind(artist)
        .execute(&db)
        .await?;
    sqlx::query(
        "INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,mime_type,
           file_size,content_hash,codec,created_at)
         VALUES ($1,'First','first',$3,10,'first.flac','first.flac','audio/flac',100,'first','flac',now()),
                ($2,'Third','third',$3,10,'third.flac','third.flac','audio/flac',100,'third','flac',now())",
    ).bind(first).bind(third).bind(artist).execute(&db).await?;
    sqlx::query("INSERT INTO track_artists(track_id,artist_id,position) VALUES ($1,$3,0), ($2,$3,0)")
        .bind(first)
        .bind(third)
        .bind(artist)
        .execute(&db)
        .await?;

    let listener = TcpListener::bind("127.0.0.1:0").await?;
    let url = reqwest::Url::parse(&format!("http://{}/", listener.local_addr()?))?;
    let available = Arc::new(AtomicBool::new(false));
    let reads = Arc::new(AtomicUsize::new(0));
    let server = tokio::spawn(fake_sources(
        listener,
        available.clone(),
        reads.clone(),
        audio_fixture(&scratch, "fixture.mp3", 10).await?,
        audio_fixture(&scratch, "preview.flac", 2).await?,
    ));
    let (enrichment, _enrichment_jobs) = EnrichmentQueue::new();
    let uploads = Uploads {
        db: db.clone(),
        storage: Storage::open(&scratch.file("storage"))?,
        enrichment,
        hashes: Default::default(),
    };
    let yandex =
        crate::config::YandexMusicConfig { base_url: url.to_string(), client: "test".into(), sign_key: "test".into() };
    let make_service = || -> AppResult<Music> {
        let music = Music::new(uploads.clone(), "yt-dlp".into(), yandex.clone())?;
        music.transport.use_test_endpoint(url.clone());
        Ok(music)
    };
    let service = make_service()?;
    assert_eq!(service.playlist_link(SPOTIFY)?.provider.id(), "spotify");
    let at_limit = format!("{SPOTIFY:1000}");
    assert!(service.playlist_link(&at_limit).is_ok());
    assert!(service.playlist_link(&(at_limit + " ")).is_err());
    assert_eq!(service.playlist_link("https://vk.ru/music/playlist/-1_2")?.provider.id(), "vk");
    assert_eq!(service.playlist_link("https://music.yandex.ru/users/owner/playlists/1")?.provider.id(), "yandex");
    assert!(service.playlist_link("https://open.spotify.com.example.org/playlist/0123456789012345678901").is_err());
    let (preview, _) = service.preview_playlist(user, SPOTIFY).await?;
    let job_id = service
        .enqueue(
            user,
            ImportRequest::Playlist {
                url: SPOTIFY.into(),
                sources: vec!["soundcloud".into(), "zvu4no".into()],
                allow_partial: false,
                preview_id: Some(preview),
            },
        )
        .await?;

    let claim = service.claim().await?.expect("first worker claimed the job");
    assert_eq!(claim.id, job_id);
    drop(service);
    sqlx::query("UPDATE music_imports SET locked_until=now()-interval '1 second' WHERE id=$1")
        .bind(job_id)
        .execute(&db)
        .await?;

    let recovered = make_service()?;
    let shutdown = CancellationToken::new();
    for _ in 0..10 {
        let Some(claim) = recovered.claim().await? else { break };
        recovered.run_claim(&claim, &shutdown).await;
    }
    let jobs = recovered.imports(user).await?;
    assert_eq!((jobs[0].title.as_deref(), jobs[0].total, jobs[0].done, jobs[0].failed), (Some("Import mix"), 3, 3, 1));
    assert_eq!(jobs[0].playlist_id, Some(job_id));
    assert_eq!(reads.load(Ordering::SeqCst), 1, "import uses the same track list the user previewed");
    assert!(recovered.items(Uuid::nil(), job_id, 0).await?.is_empty());

    available.store(true, Ordering::SeqCst);
    recovered.retry(user, job_id).await?;
    for _ in 0..10 {
        let Some(claim) = recovered.claim().await? else { break };
        recovered.run_claim(&claim, &shutdown).await;
    }
    let rows = recovered.items(user, job_id, 0).await?;
    assert_eq!(rows[1].state, "added", "{:?}", rows[1]);
    assert!(
        rows[1]
            .attempts
            .as_array()
            .unwrap()
            .iter()
            .any(|a| a["source"] == "soundcloud" && a["state"] == "download-failed")
    );
    let playlist = crate::library::playlists::detail(&db, user, job_id).await?;
    assert!(!playlist.is_public);
    assert_eq!(
        playlist.tracks.iter().map(|track| track.id).collect::<Vec<_>>(),
        vec![first, rows[1].track_id.unwrap(), third]
    );
    assert_eq!(playlist.tracks[1].codec.as_deref(), Some("mp3"));
    sqlx::query("UPDATE music_imports SET runnable_at=now()-interval '31 days' WHERE id=$1")
        .bind(job_id)
        .execute(&db)
        .await?;
    assert_eq!(recovered.prune_history().await?, 1);
    assert!(recovered.items(user, job_id, 0).await?.is_empty());
    assert_eq!(crate::library::playlists::detail(&db, user, job_id).await?.tracks.len(), 3);
    assert_eq!(reads.load(Ordering::SeqCst), 1);
    server.abort();
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn upgrade_uses_only_the_current_recording_fingerprint(db: PgPool) -> anyhow::Result<()> {
    if !media::ffmpeg::is_present().await {
        eprintln!("ffmpeg is required to create test audio");
        return Ok(());
    }
    let scratch = Scratch::new().await?;
    let uploads = Uploads {
        db: db.clone(),
        storage: Storage::open(&scratch.file("storage"))?,
        enrichment: EnrichmentQueue::new().0,
        hashes: Default::default(),
    };
    let bytes = audio_fixture(&scratch, "candidate.flac", 16).await?;
    let candidate = scratch.file("candidate.flac");
    let local = LocalTrack {
        id: Uuid::now_v7(),
        artist: "Artist".into(),
        duration: 16,
        codec: Some("flac".into()),
        file_path: "music/local.flac".into(),
        content_hash: crate::sync::hash(&bytes),
    };
    let path = uploads.storage.resolve(&local.file_path)?;
    tokio::fs::write(&path, &bytes).await?;
    sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,'Artist','artist',now())")
        .bind(local.id)
        .execute(&db)
        .await?;
    sqlx::query(
        "INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,mime_type,
                           file_size,content_hash,created_at)
         VALUES ($1,'Track','track',$1,16,$2,$2,'audio/flac',$3,$4,now())",
    ).bind(local.id).bind(&local.file_path).bind(bytes.len() as i64).bind(&local.content_hash).execute(&db).await?;

    // No prior analysis is required for an upgrade.
    assert!(local.same_audio(&uploads, &candidate).await?);
    let print = media::analysis::fingerprint_only(&candidate)?.unwrap();
    let stored: Vec<_> = print.iter().map(|item| i32::from_ne_bytes(item.to_ne_bytes())).collect();
    sqlx::query(
        "INSERT INTO track_cues(track_id,source_hash,version,succeeded,analyzed_at) VALUES ($1,$2,$3,true,now())",
    )
    .bind(local.id)
    .bind(&local.content_hash)
    .bind(media::cues::VERSION)
    .execute(&db)
    .await?;
    sqlx::query("INSERT INTO track_fingerprints(track_id,fingerprint) VALUES ($1,$2)")
        .bind(local.id)
        .bind(&stored)
        .execute(&db)
        .await?;
    assert!(local.same_audio(&uploads, &candidate).await?);

    // An unscanned edit must not be approved using the cached match.
    tokio::fs::write(&path, b"changed").await?;
    assert!(!local.same_audio(&uploads, &candidate).await?);
    tokio::fs::write(&path, bytes).await?;

    // A conflicting fingerprint proves that a current cache hit skips decoding.
    let different: Vec<_> = stored.iter().map(|item| !item).collect();
    sqlx::query("UPDATE track_fingerprints SET fingerprint=$1").bind(&different).execute(&db).await?;
    assert!(!local.same_audio(&uploads, &candidate).await?);
    sqlx::query("UPDATE track_cues SET source_hash='old'").execute(&db).await?;
    assert!(local.same_audio(&uploads, &candidate).await?);
    sqlx::query("UPDATE tracks SET content_hash='replacement'").execute(&db).await?;
    assert!(!local.same_audio(&uploads, &candidate).await?);
    Ok(())
}

fn service(db: PgPool, storage: Storage, base_url: String) -> AppResult<Music> {
    Music::new(
        Uploads { db, storage, enrichment: EnrichmentQueue::new().0, hashes: Default::default() },
        "yt-dlp".into(),
        crate::config::YandexMusicConfig { base_url, client: "test".into(), sign_key: "test".into() },
    )
}

async fn admin(db: &PgPool) -> sqlx::Result<Uuid> {
    let user = Uuid::now_v7();
    sqlx::query("INSERT INTO users(id,username,password_hash,is_admin,created_at) VALUES ($1,$2,'test',true,now())")
        .bind(user)
        .bind(user.to_string())
        .execute(db)
        .await?;
    Ok(user)
}

fn yandex(path: &str) -> ImportRequest {
    ImportRequest::Playlist {
        url: format!("https://music.yandex.ru/{path}"),
        sources: vec!["yandex".into()],
        allow_partial: false,
        preview_id: None,
    }
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn concurrent_imports_and_retries_share_capacity_across_admins(db: PgPool) -> anyhow::Result<()> {
    let scratch = Scratch::new().await?;
    let music = service(db.clone(), Storage::open(&scratch.file("storage"))?, "http://127.0.0.1:1".into())?;
    let first = admin(&db).await?;
    let second = admin(&db).await?;
    let start = |user, id| music.enqueue(user, yandex(&format!("album/{id}")));
    let (a, b, other) = tokio::join!(start(first, 1), start(first, 1), start(second, 1));
    let (job, duplicate) = if a.is_ok() { (a?, b) } else { (b?, a) };
    assert!(matches!(duplicate, Err(AppError::Conflict(_))));
    assert_eq!(music.imports(second).await?[0].id, other?);
    music.cancel(second, job).await?;
    assert_eq!(music.imports(first).await?[0].state, "queued");
    for id in 2..ACTIVE_PER_USER {
        start(first, id).await?;
    }
    let (a, b) = tokio::join!(start(first, 100), start(first, 101));
    assert_ne!(a.is_ok(), b.is_ok());
    assert!(matches!(a.and(b), Err(AppError::TooManyRequests { .. })));
    music.cancel(first, job).await?;
    start(first, 102).await?;
    assert!(matches!(music.retry(first, job).await, Err(AppError::TooManyRequests { .. })));
    for id in 2..=ACTIVE_PER_USER {
        start(second, id).await?;
    }
    let third = admin(&db).await?;
    assert!(matches!(start(third, 1).await, Err(AppError::TooManyRequests { .. })));
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn cancellation_invalidates_the_lease_and_history_keeps_active_imports(db: PgPool) -> anyhow::Result<()> {
    let scratch = Scratch::new().await?;
    let music = service(db.clone(), Storage::open(&scratch.file("storage"))?, "http://127.0.0.1:1".into())?;
    let user = admin(&db).await?;
    assert_eq!(music.next_claim_delay().await?, 300);
    let job = music.enqueue(user, yandex("album/1")).await?;
    let claim = music.claim().await?.unwrap();
    assert!((1..=45).contains(&music.next_claim_delay().await?));
    music.cancel(user, job).await?;
    assert_eq!(music.next_claim_delay().await?, 300);
    music.finish(&claim).await?;
    assert_eq!(music.imports(user).await?[0].state, "cancelled");
    music.retry(user, job).await?;
    for _ in 0..41 {
        let id = music.enqueue(user, yandex("album/2")).await?;
        music.cancel(user, id).await?;
    }
    let jobs = music.imports(user).await?;
    assert_eq!(jobs.len(), 40);
    assert_eq!((jobs[0].id, jobs[0].state.as_str()), (job, "queued"));
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn yandex_likes_wait_for_reconnection_and_resume_from_the_snapshot(db: PgPool) -> anyhow::Result<()> {
    let scratch = Scratch::new().await?;
    let user = admin(&db).await?;
    let listener = TcpListener::bind("127.0.0.1:0").await?;
    let base_url = format!("http://{}", listener.local_addr()?);
    let reads = Arc::new(AtomicUsize::new(0));
    let server = tokio::spawn(fake_sources(listener, Arc::new(AtomicBool::new(false)), reads.clone(), vec![], vec![]));
    let storage = Storage::open(&scratch.file("storage"))?;
    let original = service(db.clone(), storage.clone(), base_url.clone())?;
    let shutdown = CancellationToken::new();
    let job = original.enqueue(user, yandex("collection/tracks")).await?;
    original.register_token(user, Some("rejected-connection"));
    original.run_claim(&original.claim().await?.unwrap(), &shutdown).await;
    assert_eq!(original.imports(user).await?[0].state, "waiting");
    assert!(original.provider("yandex").unwrap().status(user).needs_connection());
    original.register_token(user, Some("first-connection"));
    original.retry(user, job).await?;
    for _ in 0..2 {
        original.run_claim(&original.claim().await?.unwrap(), &shutdown).await;
    }
    let progress = original.imports(user).await?.remove(0);
    assert_eq!((progress.done, progress.total), (1, 2));
    let interrupted = original.claim().await?.unwrap();
    drop(original);
    let recovered = service(db.clone(), storage, base_url)?;
    assert!(recovered.claim().await?.is_none());
    sqlx::query("UPDATE music_imports SET locked_until=now()-interval '1 second'").execute(&db).await?;
    recovered.run_claim(&recovered.claim().await?.unwrap(), &shutdown).await;
    let paused = recovered.imports(user).await?.remove(0);
    assert_eq!((paused.state.as_str(), paused.done), ("waiting", 1));
    recovered.register_token(user, Some("second-connection"));
    recovered.retry(user, job).await?;
    assert_eq!(recovered.imports(user).await?[0].done, 1);
    let next = recovered.claim().await?.unwrap();
    recovered.release(&interrupted, "finished", Some("stale worker")).await?;
    recovered.run_claim(&next, &shutdown).await;
    recovered.run_claim(&recovered.claim().await?.unwrap(), &shutdown).await;
    let result = recovered.imports(user).await?.remove(0);
    assert_eq!((result.id, result.state.as_str(), result.done, result.playlist_id), (job, "finished", 2, None));
    assert_eq!(reads.load(Ordering::SeqCst), 1);
    let stored: String = sqlx::query_scalar("SELECT row_to_json(j)::text FROM music_imports j WHERE id=$1")
        .bind(job)
        .fetch_one(&db)
        .await?;
    assert!(!stored.contains("-connection"));
    server.abort();
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn history_preserves_pending_work_and_recent_cancellations(db: PgPool) -> anyhow::Result<()> {
    let scratch = Scratch::new().await?;
    let music = service(db.clone(), Storage::open(&scratch.file("storage"))?, "http://127.0.0.1:1".into())?;
    let user = admin(&db).await?;
    for (index, state) in
        ["queued", "running", "waiting", "cancelled", "finished", "finished", "finished"].iter().enumerate()
    {
        let id = music.enqueue(user, yandex(&format!("album/{index}"))).await?;
        sqlx::query(
            "UPDATE music_imports SET state=$2,runnable_at=now()-interval '31 days',partial=$3,error=$4 WHERE id=$1",
        )
        .bind(id)
        .bind(state)
        .bind(index == 4)
        .bind((index == 5).then_some("retry"))
        .execute(&db)
        .await?;
        if index == 6 {
            sqlx::query("INSERT INTO music_import_items(job_id,position,recording,state) VALUES($1,0,'{}','review')")
                .bind(id)
                .execute(&db)
                .await?;
        }
    }
    let recent = music.enqueue(user, yandex("album/99")).await?;
    music.cancel(user, recent).await?;
    assert_eq!(music.prune_history().await?, 1);
    assert_eq!(music.prune_history().await?, 0);
    let history = music.imports(user).await?;
    assert_eq!(history.len(), 7);
    assert!(history.iter().any(|entry| entry.id == recent));
    assert!(!history.iter().any(|entry| entry.uses_browser));
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn rejected_token_does_not_hide_another_sources_results(db: PgPool) -> anyhow::Result<()> {
    let scratch = Scratch::new().await?;
    let user = admin(&db).await?;
    let listener = TcpListener::bind("127.0.0.1:0").await?;
    let url = reqwest::Url::parse(&format!("http://{}/", listener.local_addr()?))?;
    let server = tokio::spawn(fake_sources(listener, Arc::new(AtomicBool::new(true)), Arc::default(), vec![], vec![]));
    let music = service(db, Storage::open(&scratch.file("storage"))?, url.to_string())?;
    music.transport.use_test_endpoint(url);
    music.register_token(user, Some("rejected-connection"));
    let requested = vec!["yandex".into(), "zvu4no".into(), "unknown".into(), "zvu4no".into()];
    let sources = music.search_sources(user, &requested, super::super::SearchKind::Tracks);
    let mut results =
        music.search(user, sources, "Artist Second".into(), false).collect::<std::collections::HashMap<_, _>>().await;
    assert_eq!(results.len(), 2);
    assert!(results["yandex"].is_err());
    assert_eq!(results.remove("zvu4no").unwrap()?.tracks[0].id, "mp3");
    assert_eq!(music.search_sources(user, &requested, super::super::SearchKind::Tracks), ["zvu4no"]);
    assert!(music.search_sources(user, &[], super::super::SearchKind::All).is_empty());
    server.abort();
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn partial_preview_requires_consent_and_waits_for_any_connected_source(db: PgPool) -> anyhow::Result<()> {
    let scratch = Scratch::new().await?;
    let music = service(db.clone(), Storage::open(&scratch.file("storage"))?, "http://127.0.0.1:1".into())?;
    let user = admin(&db).await?;
    let preview = Uuid::now_v7();
    music.previews.lock().unwrap().insert(
        user,
        super::super::Preview {
            id: preview,
            read_at: std::time::Instant::now(),
            url: SPOTIFY.into(),
            snapshot: PlaylistSnapshot {
                name: "Partial".into(),
                partial: true,
                omitted: 1,
                tracks: vec![serde_json::from_value(candidate("s", "Song", "spotify", "Artist"))?],
            },
        },
    );
    let request = |allow_partial| ImportRequest::Playlist {
        url: SPOTIFY.into(),
        sources: vec!["vk".into(), "yandex".into()],
        allow_partial,
        preview_id: Some(preview),
    };
    assert!(music.enqueue(user, request(false)).await.is_err());
    assert!(music.imports(user).await?.is_empty());
    let id = music.enqueue(user, request(true)).await?;
    assert!(music.enqueue(user, request(true)).await.is_err());
    let job = music.claim().await?.unwrap();
    music.step(&job).await?;
    let waiting = music.imports(user).await?.remove(0);
    assert_eq!((waiting.state.as_str(), waiting.total, waiting.done, waiting.omitted), ("waiting", 1, 0, 1));
    assert!(waiting.uses_browser && waiting.partial);
    assert!((1..=12).contains(&music.next_claim_delay().await?));
    music.register_token(user, Some("restored"));
    music.retry(user, id).await?;
    let resumed = music.claim().await?.unwrap();
    let item: Item = sqlx::query_as(
        "SELECT position,recording,state,track_id,error,attempts,upgrade,selection FROM music_import_items WHERE job_id=$1",
    ).bind(id).fetch_one(&db).await?;
    assert!(!music.needs_connection(&resumed, &item));
    assert_eq!(music.items(user, id, 0).await?.len(), 1);
    Ok(())
}
