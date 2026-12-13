// SPDX-License-Identifier: AGPL-3.0-only

use std::path::Path;

use chrono::Utc;
use media::formats::{self, AudioFormat};
use media::tags::AudioMetadata;
use sqlx::PgConnection;
use uuid::Uuid;

use super::decision::{DURATION_TOLERANCE_SECONDS, ImportDecision, UploadMode, artist_keys};
use crate::catalog::lyrics::{self, LyricsSource};
use crate::catalog::tags::{self, TagResolver};
use crate::storage::StoredFile;
use crate::text::normalize_key;
use crate::{AppError, AppResult};

const MAX_ORIGINAL_NAME_LENGTH: usize = 260;

pub(super) struct Saved {
    pub(super) id: Uuid,
    pub(super) codec: &'static str,
    pub(super) bitrate_kbps: Option<i32>,

    pub(super) replaced: Option<(String, String)>,

    pub(super) new_artists: Vec<Uuid>,
    pub(super) album_without_cover: Option<Uuid>,
}

fn names_from_file_name(file_name: &str) -> Option<(String, String)> {
    let stem = Path::new(file_name).file_stem()?.to_str()?.replace('_', " ");
    let mut parts: Vec<&str> = Vec::new();
    for piece in stem.split(" - ").flat_map(|p| p.split(" – ")).flat_map(|p| p.split(" — ")) {
        let piece = piece.trim();
        if !piece.is_empty() {
            parts.push(piece);
        }
    }
    let parts: Vec<&str> = parts.into_iter().skip_while(|part| part.chars().all(|c| c.is_ascii_digit())).collect();
    (parts.len() >= 2).then(|| (parts[0].to_owned(), parts[1..].join(" - ")))
}

pub(super) async fn assemble(
    conn: &mut PgConnection,
    file_name: &str,
    stored: &StoredFile,
    mut metadata: AudioMetadata,
    format: AudioFormat,
    mode: UploadMode,
) -> AppResult<Saved> {
    let verified = metadata.title.as_deref().is_some_and(|s| !s.trim().is_empty())
        && metadata.artists.iter().chain(&metadata.album_artists).any(|s| !s.trim().is_empty());
    if metadata.title.is_none()
        && metadata.artists.is_empty()
        && metadata.album_artists.is_empty()
        && let Some((artist, title)) = names_from_file_name(file_name)
    {
        metadata.artists = vec![artist];
        metadata.title = Some(title);
    }

    let codec: &'static str = metadata.codec.unwrap_or_else(|| format.codec());
    let stem = Path::new(file_name).file_stem().and_then(|s| s.to_str()).unwrap_or(file_name);
    let title = metadata.title.clone().unwrap_or_else(|| stem.to_owned());
    let leaf = file_name.replace('\\', "/").rsplit('/').next().unwrap_or(file_name).trim().to_owned();
    let original_name: String = {
        let count = leaf.chars().count();
        leaf.chars().skip(count.saturating_sub(MAX_ORIGINAL_NAME_LENGTH)).collect()
    };
    let title_key = normalize_key(&title);
    let names = if metadata.artists.is_empty() { &metadata.album_artists } else { &metadata.artists };

    // All entry points must agree on the current copy, including when no track exists yet.
    sqlx::query("SELECT pg_advisory_xact_lock(hashtextextended($1, 613983))")
        .bind(&title_key)
        .execute(&mut *conn)
        .await?;
    let duplicate = sqlx::query_scalar!("SELECT id FROM tracks WHERE content_hash = $1", stored.content_hash)
        .fetch_optional(&mut *conn)
        .await?;

    // Tags and duration can match unrelated recordings. Only an explicit replacement
    // may change the audio behind an existing track ID.
    let candidates = if duplicate.is_some() || matches!(mode, UploadMode::Default) {
        Vec::new()
    } else {
        let artist_keys: Vec<_> = artist_keys(names).into_iter().collect();
        sqlx::query!(
            r#"SELECT t.id, t.codec, t.file_path, t.content_hash, COALESCE(t.media_cache_hash,t.content_hash) AS "cache_hash!" FROM tracks t
         WHERE t.normalized_title = $1 AND t.duration_seconds BETWEEN $2 AND $3
           AND EXISTS (SELECT 1 FROM track_artists ta JOIN artists a ON a.id = ta.artist_id
                       WHERE ta.track_id = t.id AND a.normalized_name = ANY($4))
         ORDER BY t.id FOR UPDATE OF t"#,
            title_key,
            metadata.duration_seconds.saturating_sub(DURATION_TOLERANCE_SECONDS),
            metadata.duration_seconds.saturating_add(DURATION_TOLERANCE_SECONDS),
            &artist_keys
        )
        .fetch_all(&mut *conn)
        .await?
    };
    let keep_existing = matches!(mode, UploadMode::KeepExisting);
    match mode.decide(duplicate.is_some(), !candidates.is_empty()) {
        ImportDecision::Duplicate => return Err(AppError::conflict("This file is already in the library.")),
        ImportDecision::PossibleMatch if keep_existing => {
            return Err(AppError::conflict("This recording is already in the library."));
        }
        ImportDecision::New | ImportDecision::PossibleMatch => {}
        ImportDecision::ConfirmedReplacement { id, hash } => {
            let lossy = candidates.into_iter().find(|track| {
                track.id == id && track.content_hash == hash && !formats::is_lossless(track.codec.as_deref())
            });
            let Some(lossy) = lossy.filter(|_| formats::is_lossless(Some(codec))) else {
                return Err(AppError::conflict("The library copy changed. Look for an upgrade again."));
            };
            sqlx::query!(
                "UPDATE tracks SET file_path = $2, original_file_name = $3, mime_type = $4, file_size = $5, content_hash = $6,
                               duration_seconds = $7, codec = $8, bitrate_kbps = $9, sample_rate_hz = $10, bits_per_sample = $11, media_cache_hash = NULL
             WHERE id = $1",
                lossy.id,
                stored.relative_path,
                original_name,
                format.mime_type,
                stored.size_bytes,
                stored.content_hash,
                metadata.duration_seconds,
                codec,
                metadata.bitrate_kbps,
                metadata.sample_rate_hz,
                metadata.bits_per_sample
            )
            .execute(&mut *conn)
            .await?;
            tracing::info!("Track {} ({title}) upgraded to {codec} from {file_name}", lossy.id);
            return Ok(Saved {
                id: lossy.id,
                codec,
                bitrate_kbps: metadata.bitrate_kbps,
                replaced: Some((lossy.file_path, lossy.cache_hash)),
                new_artists: vec![],
                album_without_cover: None,
            });
        }
    }

    let mut resolver = TagResolver::default();
    let name_refs: Vec<&str> = names.iter().map(String::as_str).collect();
    let credits = resolver.resolve_artists(conn, &name_refs).await?;
    let track_artist = credits[0];

    let (album_id, album_without_cover) = if let Some(album_title) =
        metadata.album.as_deref().map(str::trim).filter(|a| !a.is_empty())
    {
        let release_credit = tags::album_artist_name(&metadata.album_artists, &metadata.artists, metadata.compilation);
        let album_artist = match release_credit {
            Some(name) => resolver.resolve_album_artist(conn, name).await?,
            None => track_artist,
        };
        let (id, needs_cover) = tags::upsert_album(conn, album_title, album_artist, metadata.year).await?;
        (Some(id), needs_cover.then_some(id))
    } else {
        (None, None)
    };

    let genre_id = match metadata.genre.as_deref().map(str::trim).filter(|g| !g.is_empty()) {
        Some(genre) => Some(tags::genre(conn, genre).await?),
        None => None,
    };

    let id = Uuid::now_v7();
    sqlx::query!(
        "INSERT INTO tracks (id, title, normalized_title, artist_id, album_id, genre_id, track_number, disc_number, year,
                             duration_seconds, file_path, original_file_name, mime_type, file_size, content_hash, codec,
                             bitrate_kbps, sample_rate_hz, bits_per_sample, created_at, file_name_verified)
         VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17, $18, $19, $20, $21)",
        id,
        title,
        title_key,
        track_artist,
        album_id,
        genre_id,
        metadata.track_number,
        metadata.disc_number,
        metadata.year,
        metadata.duration_seconds,
        stored.relative_path,
        original_name,
        format.mime_type,
        stored.size_bytes,
        stored.content_hash,
        codec,
        metadata.bitrate_kbps,
        metadata.sample_rate_hz,
        metadata.bits_per_sample,
        Utc::now(),
        verified
    )
    .execute(&mut *conn)
    .await
    .map_err(|error| {
        // Identical audio can be uploaded concurrently under different file-derived titles.
        if error.as_database_error().and_then(|db| db.constraint()) == Some("ix_tracks_content_hash") {
            AppError::conflict("This file is already in the library.")
        } else {
            AppError::from(error)
        }
    })?;

    sqlx::query!(
        "INSERT INTO track_artists (track_id, artist_id, position)
         SELECT $1, id, (ordinality-1)::int FROM unnest($2::uuid[]) WITH ORDINALITY AS credits(id, ordinality)",
        id,
        &credits
    )
    .execute(&mut *conn)
    .await?;

    let parsed = lyrics::parse(metadata.lyrics.as_deref());
    if !parsed.is_empty() {
        sqlx::query!(
            "INSERT INTO track_lyrics (track_id, plain, synced, source, updated_at) VALUES ($1, $2, $3, $4, $5)",
            id,
            parsed.plain,
            sqlx::types::Json(&parsed.lines) as _,
            LyricsSource::Embedded as i32,
            Utc::now()
        )
        .execute(&mut *conn)
        .await?;
    }

    Ok(Saved {
        id,
        codec,
        bitrate_kbps: metadata.bitrate_kbps,
        replaced: None,
        new_artists: resolver.created().to_vec(),
        album_without_cover,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn file_name_gives_artist_and_title() {
        assert_eq!(
            names_from_file_name("03 - Loose Thread Collective - Loose_Thread - Live.mp3"),
            Some(("Loose Thread Collective".to_owned(), "Loose Thread - Live".to_owned()))
        );
        for separator in ["–", "—"] {
            assert_eq!(
                names_from_file_name(&format!("Artist {separator} Song.mp3")),
                Some(("Artist".to_owned(), "Song".to_owned()))
            );
        }
    }

    #[test]
    fn single_part_name_gives_nothing() {
        assert_eq!(names_from_file_name("recording.mp3"), None);
    }
}

#[cfg(all(test, feature = "integration-tests"))]
mod album_import_tests {
    use super::*;
    use sqlx::PgPool;

    async fn import(
        conn: &mut PgConnection,
        title: &str,
        artists: &[&str],
        album_artists: &[&str],
        compilation: bool,
        year: Option<i32>,
    ) -> AppResult<Uuid> {
        let id = Uuid::now_v7();
        let stored =
            StoredFile { relative_path: format!("music/{id}.mp3"), size_bytes: 100, content_hash: id.to_string() };
        let metadata = AudioMetadata {
            title: Some(title.to_owned()),
            artists: artists.iter().map(|name| (*name).to_owned()).collect(),
            album_artists: album_artists.iter().map(|name| (*name).to_owned()).collect(),
            compilation,
            year,
            album: Some("Example Release".into()),
            duration_seconds: 180,
            ..AudioMetadata::default()
        };
        Ok(assemble(conn, "example.mp3", &stored, metadata, formats::MP3, UploadMode::Default).await?.id)
    }

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn repeated_file_uploads_commit_once_and_report_a_conflict(db: PgPool) -> AppResult<()> {
        let upload = || async {
            let mut tx = db.begin().await?;
            let metadata = AudioMetadata {
                title: Some("Song".into()),
                artists: vec!["Band".into(), "Guest".into()],
                duration_seconds: 180,
                ..AudioMetadata::default()
            };
            let stored = StoredFile {
                relative_path: format!("music/{}.mp3", Uuid::now_v7()),
                size_bytes: 100,
                content_hash: "same".into(),
            };
            let saved = assemble(&mut tx, "Song.mp3", &stored, metadata, formats::MP3, UploadMode::Default).await?;
            tx.commit().await?;
            Ok::<_, AppError>(saved.id)
        };
        let (first, second) = tokio::join!(upload(), upload());
        let id = match (first, second) {
            (Ok(id), Err(AppError::Conflict(_))) | (Err(AppError::Conflict(_)), Ok(id)) => id,
            result => panic!("unexpected upload results: {result:?}"),
        };
        let credits: Vec<String> = sqlx::query_scalar("SELECT a.name FROM track_artists ta JOIN artists a ON a.id=ta.artist_id WHERE ta.track_id=$1 ORDER BY ta.position")
            .bind(id).fetch_all(&db).await?;
        assert_eq!(credits, ["Band", "Guest"]);
        Ok(())
    }

    async fn identity(conn: &mut PgConnection, id: Uuid) -> AppResult<(Uuid, String, String)> {
        Ok(sqlx::query_as("SELECT t.album_id,ar.name,aa.name FROM tracks t JOIN artists ar ON ar.id=t.artist_id JOIN albums a ON a.id=t.album_id JOIN artists aa ON aa.id=a.artist_id WHERE t.id=$1")
            .bind(id).fetch_one(conn).await?)
    }

    async fn check_order(db: PgPool, featured_first: bool) -> AppResult<()> {
        let mut conn = db.acquire().await?;
        let credits = if featured_first {
            ["Example/Ensemble feat. Guest", "Example/Ensemble"]
        } else {
            ["Example/Ensemble", "Example/Ensemble feat. Guest"]
        };
        let first = import(&mut conn, "First Song", &[credits[0]], &[], false, None).await?;
        let second = import(&mut conn, "Second Song", &[credits[1]], &[], false, None).await?;
        assert_eq!(identity(&mut conn, first).await?.0, identity(&mut conn, second).await?.0);
        Ok(())
    }

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn mixed_album_artist_tags_keep_the_same_release_and_performer(db: PgPool) -> AppResult<()> {
        let mut conn = db.acquire().await?;
        let first = import(&mut conn, "First Song", &["AC/DC"], &[], false, None).await?;
        let second = import(&mut conn, "Second Song", &["AC/DC"], &["AC/DC"], false, None).await?;
        let third = import(&mut conn, "Third Song", &["AC/DC"], &[], false, None).await?;
        let first = identity(&mut conn, first).await?;
        assert_eq!(first, identity(&mut conn, second).await?);
        assert_eq!(first, identity(&mut conn, third).await?);
        assert_eq!(first.1, "AC/DC");
        assert_eq!(first.2, "AC/DC");
        Ok(())
    }

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn a_shared_compilation_credit_distinguishes_release_years(db: PgPool) -> AppResult<()> {
        let mut conn = db.acquire().await?;
        let first = import(&mut conn, "First Song", &["Artist A"], &[], true, Some(2001)).await?;
        let second = import(&mut conn, "Second Song", &["Artist B"], &[], true, Some(2024)).await?;
        let third = import(&mut conn, "Third Song", &["Artist C"], &["Various Artists"], false, Some(2024)).await?;
        let undated = import(&mut conn, "Undated Song", &["Artist D"], &[], true, None).await?;
        let undated_again = import(&mut conn, "Another Undated Song", &["Artist E"], &[], true, None).await?;
        let first = identity(&mut conn, first).await?.0;
        let second = identity(&mut conn, second).await?.0;
        let undated = identity(&mut conn, undated).await?.0;
        assert_ne!(first, second);
        assert_ne!(undated, first);
        assert_ne!(undated, second);
        assert_eq!(second, identity(&mut conn, third).await?.0);
        assert_eq!(undated, identity(&mut conn, undated_again).await?.0);
        Ok(())
    }

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn ordinary_then_featured_track_share_an_album(db: PgPool) -> AppResult<()> {
        check_order(db, false).await
    }

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn featured_then_ordinary_track_share_an_album(db: PgPool) -> AppResult<()> {
        check_order(db, true).await
    }

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn compilation_does_not_supply_a_missing_track_artist(db: PgPool) -> AppResult<()> {
        let mut conn = db.acquire().await?;
        let id = import(&mut conn, "Example Song", &[], &[], true, None).await?;
        let (_, performer, album_artist) = identity(&mut conn, id).await?;
        assert_eq!(performer, "Unknown Artist");
        assert_eq!(album_artist, "Various Artists");
        Ok(())
    }

    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn explicit_album_artist_takes_priority_and_keeps_its_full_name(db: PgPool) -> AppResult<()> {
        let mut conn = db.acquire().await?;
        let first = import(&mut conn, "First Song", &["Performer A"], &["Example/Ensemble"], true, Some(2001)).await?;
        let second =
            import(&mut conn, "Second Song", &["Performer B feat. Guest"], &["Example/Ensemble"], true, Some(2024))
                .await?;
        let a = identity(&mut conn, first).await?;
        let b = identity(&mut conn, second).await?;
        assert_eq!(a.0, b.0);
        assert_eq!(a.2, "Example/Ensemble");
        assert_eq!(a.1, "Performer A");
        assert_eq!(b.1, "Performer B");
        Ok(())
    }
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn compilation_keeps_the_file_name_fallback(db: PgPool) -> AppResult<()> {
        let mut conn = db.acquire().await?;
        let id = Uuid::now_v7();
        let stored =
            StoredFile { relative_path: format!("music/{id}.mp3"), size_bytes: 100, content_hash: id.to_string() };
        let metadata = AudioMetadata {
            compilation: true,
            album: Some("Example Release".into()),
            duration_seconds: 180,
            ..AudioMetadata::default()
        };
        let saved = assemble(
            &mut conn,
            "Example Performer - Example Song.mp3",
            &stored,
            metadata,
            formats::MP3,
            UploadMode::Default,
        )
        .await?;
        let (_, performer, album_artist) = identity(&mut conn, saved.id).await?;
        assert_eq!(performer, "Example Performer");
        assert_eq!(album_artist, "Various Artists");
        Ok(())
    }
}
