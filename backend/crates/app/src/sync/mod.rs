// SPDX-License-Identifier: AGPL-3.0-only

pub mod actions;
mod manifest;
mod revisions;
pub use revisions::{Status, scan_images, status};
pub mod tags;

use chrono::Utc;
use futures_util::{TryStreamExt, future::ready};
use serde::Serialize;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use sqlx::{PgPool, types::Json};
use uuid::Uuid;

use crate::catalog::dto::{AlbumDto, ArtistDto, TrackDto};
use crate::catalog::{albums, artists, lyrics, tracks};
use crate::library::{collection, folders, playlists};
use crate::storage::Storage;
use crate::{AppResult, text::hex_lower};
pub use manifest::{Export, Manifest};

pub fn hash(bytes: &[u8]) -> String {
    hex_lower(&Sha256::digest(bytes))
}

#[derive(Serialize, sqlx::FromRow)]
#[serde(rename_all = "camelCase")]
struct AudioFile {
    id: Uuid,
    audio_version: String,
    file_hash: String,
    size: i64,
    extension: String,
}

#[derive(Serialize)]
struct Asset {
    path: String,
    version: String,
}

#[derive(Serialize, sqlx::FromRow)]
struct Waveform {
    #[serde(skip)]
    track_id: Uuid,
    peaks: Vec<u8>,
    version: i32,
}

pub async fn snapshot(db: &PgPool, storage: &Storage, user: Uuid) -> AppResult<Manifest> {
    Ok(export(db, storage, user, None, None).await?.0)
}

/// One MVCC view of both the version labels and their data. A state
/// request never walks the catalog, prepares audio or enumerates vectors.
pub async fn export(
    db: &PgPool,
    storage: &Storage,
    user: Uuid,
    recommendations: Option<&str>,
    expected: Option<&str>,
) -> AppResult<(Manifest, Status)> {
    let mut out = Manifest::start().await?;
    if expected.is_none() {
        tags::prepare_identities(db, storage).await?;
    }
    let mut tx = db.begin().await?;
    sqlx::query("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY").execute(&mut *tx).await?;
    let revision = status(&mut tx, user, recommendations).await?;
    if let Some(expected) = expected {
        if expected != revision.catalog_revision {
            // Return the observed revision without building an obsolete state.
            return Ok((out, revision));
        }
        out.field("statusVersion", &revision.status_version).await?;
        out.field("catalogRevision", &revision.catalog_revision).await?;
        out.field("stateRevision", &revision.state_revision).await?;
        out.field("userId", &user).await?;
        out.array(
            "favoriteIds",
            sqlx::query_scalar::<_, Uuid>("SELECT track_id FROM favorites WHERE user_id=$1 ORDER BY track_id")
                .bind(user)
                .fetch(&mut *tx),
        )
        .await?;
    } else {
        let mut tracks = tracks::select(user);
        // Offline clients filter this array by artist credit, preserving the server ranking.
        tracks.push(" ORDER BY ");
        artists::push_track_order(&mut tracks);
        out.array("tracks", tracks.build_query_as::<tracks::TrackRow>().fetch(&mut *tx).map_ok(TrackDto::from)).await?;
        let mut albums = albums::select();
        out.array("albums", albums.build_query_as::<AlbumDto>().fetch(&mut *tx)).await?;
        let mut artists = sqlx::QueryBuilder::new(artists::ARTIST_SELECT);
        artists.push(" ORDER BY a.name, a.id");
        out.array("artists", artists.build_query_as::<ArtistDto>().fetch(&mut *tx)).await?;

        let files = sqlx::query_as::<_, AudioFile>(
        "SELECT t.id, COALESCE(s.audio_hash,t.media_cache_hash,t.content_hash) AS audio_version, content_hash AS file_hash,
         file_size AS size, CASE WHEN lower(file_path) LIKE '%.flac' THEN 'flac' ELSE 'mp3' END AS extension
         FROM tracks t LEFT JOIN sync_audio_payloads s ON s.track_id=t.id AND s.source_hash=t.content_hash ORDER BY t.id",
    );
        out.array("files", files.fetch(&mut *tx)).await?;
        let genres = sqlx::query_scalar::<_, Json<Value>>(
            "SELECT jsonb_build_object('id',g.id,'name',g.name,'trackCount',count(t.id),'coverAlbumIds',
          COALESCE(jsonb_agg(DISTINCT t.album_id) FILTER (WHERE t.album_id IS NOT NULL),'[]'))
         FROM genres g LEFT JOIN tracks t ON t.genre_id=g.id GROUP BY g.id ORDER BY g.name",
        );
        out.array("genres", genres.fetch(&mut *tx)).await?;
        out.object("lyrics", lyrics::all(&mut tx).map_ok(|lyric| (lyric.track_id, lyric))).await?;
        let waveforms = sqlx::query_as::<_, Waveform>(
            "SELECT c.track_id, c.waveform AS peaks, c.version
         FROM track_cues c JOIN tracks t ON t.id = c.track_id AND t.content_hash = c.source_hash
         WHERE c.version = $1 AND c.succeeded AND c.waveform IS NOT NULL",
        )
        .bind(media::cues::VERSION);
        out.object("waveforms", waveforms.fetch(&mut *tx).map_ok(|row| (row.track_id, row))).await?;
        out.field("vectorVersion", &vector_version(&mut tx).await?).await?;
    }
    let username: String =
        sqlx::query_scalar("SELECT username FROM users WHERE id=$1").bind(user).fetch_one(&mut *tx).await?;
    out.field("serverId", &revision.server_id).await?;
    out.field("user", &json!({"id":user, "username":username})).await?;
    out.array("savedLibrary", collection::stream(&mut *tx, user)).await?;
    let order = sqlx::query_as::<_, (String, Json<Vec<String>>)>(folders::ORDER).bind(user);
    out.object("libraryOrder", order.fetch(&mut *tx)).await?;
    let folders = sqlx::query_as::<_, folders::Folder>(folders::LIST).bind(user);
    out.array("libraryFolders", folders.fetch(&mut *tx)).await?;

    let mut playlists = playlists::select();
    playlists.push(" WHERE p.user_id=").push_bind(user).push(" OR p.is_public ORDER BY p.name,p.id");
    out.array("playlists", playlists.build_query_as::<playlists::PlaylistDto>().fetch(&mut *tx)).await?;
    out.playlist_members(&mut tx, user).await?;

    let recent = sqlx::query_scalar::<_, Uuid>(
        "SELECT track_id FROM listening_history WHERE user_id=$1 GROUP BY track_id ORDER BY max(played_at) DESC LIMIT 1000"
    ).bind(user);
    out.array("recent", recent.fetch(&mut *tx)).await?;

    let assets = sqlx::query_as::<_, (String, String, Option<String>)>(
        "SELECT url, path, fingerprint FROM (
           SELECT 'api/playlists/'||id||'/cover' AS url, cover_path AS path FROM playlists
           WHERE cover_path IS NOT NULL AND (user_id=$1 OR is_public)
           UNION ALL SELECT 'api/albums/'||id||'/cover',cover_path FROM albums
           WHERE $2 AND cover_path IS NOT NULL
           UNION ALL SELECT 'api/artists/'||id||'/image',image_path FROM artists
           WHERE $2 AND image_path IS NOT NULL
         ) visible LEFT JOIN sync_image_index USING(path)",
    )
    .bind(user)
    .bind(expected.is_none());
    let assets = assets
        .fetch(&mut *tx)
        .map_ok(|(path, file, indexed)| async move {
            // Existing installations can export before the first post-upgrade scan.
            let version = match indexed {
                Some(version) => Some(version),
                None => revisions::fingerprint(storage, &file).await,
            };
            Ok(version.filter(|value| !value.is_empty()).map(|version| Asset { path, version }))
        })
        .try_buffered(8)
        .try_filter_map(|asset| ready(Ok(asset)));
    out.array(if expected.is_some() { "playlistAssets" } else { "assets" }, assets).await?;
    tx.commit().await?;
    if expected.is_none() {
        out.field("generatedAt", &Utc::now()).await?;
    }
    Ok((out, revision))
}

// Match the one-dimensional, one-based array expected by SQLx and the
// length checked by Snapshot::push. Inspect the array shape only once.
macro_rules! export_embeddings {
    ($select:tt) => {
        crate::recommendations::index::current_embeddings!(
            $select,
            "AND array_dims(e.vector) = ('[1:' || e.dimension || ']') ORDER BY e.track_id"
        )
    };
}

async fn vector_version(db: &mut sqlx::PgConnection) -> AppResult<String> {
    // As in the online index, xmin catches replacements at the same analyzed_at
    // without serializing every float on each sync. Keep the timestamp as well
    // because transaction IDs wrap and are local to the database.
    let mut rows = export_embeddings!(
        r#"SELECT e.track_id, e.model_id, e.strategy, e.dimension, e.source_hash,
                  e.analyzed_at, e.xmin::text AS "revision!"
           FROM track_embeddings e JOIN tracks t ON t.id = e.track_id"#
    )
    .fetch(db);
    let mut digest = Sha256::new();
    while let Some(row) = rows.try_next().await? {
        digest.update(row.track_id.as_bytes());
        for value in [row.model_id, row.strategy, row.source_hash] {
            digest.update(value.as_bytes());
            digest.update([0]);
        }
        digest.update(row.dimension.to_le_bytes());
        digest.update(row.analyzed_at.timestamp_micros().to_le_bytes());
        digest.update(row.revision.as_bytes());
        digest.update([0]);
    }
    Ok(hex_lower(&digest.finalize()))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Vector {
    track_id: Uuid,
    model_id: String,
    strategy: String,
    dimension: i32,
    source_hash: String,
    vector: Vec<f32>,
}

pub struct VectorExport {
    pub version: String,
    /// Absent when the requested snapshot is no longer current.
    pub export: Option<Export>,
}

pub async fn vectors(db: &PgPool, expected: Option<&str>) -> AppResult<VectorExport> {
    let mut out = Manifest::start().await?;
    let mut tx = db.begin().await?;
    sqlx::query("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY").execute(&mut *tx).await?;
    let version = vector_version(&mut tx).await?;
    if expected.is_some_and(|expected| expected != version) {
        tx.commit().await?;
        return Ok(VectorExport { version, export: None });
    }
    let rows = export_embeddings!(
        "SELECT e.track_id, e.model_id, e.strategy, e.dimension, e.source_hash, e.vector
         FROM track_embeddings e JOIN tracks t ON t.id = e.track_id"
    );
    out.array(
        "items",
        rows.fetch(&mut *tx).map_ok(|row| Vector {
            track_id: row.track_id,
            model_id: row.model_id,
            strategy: row.strategy,
            dimension: row.dimension,
            source_hash: row.source_hash,
            vector: row.vector,
        }),
    )
    .await?;
    tx.commit().await?;
    Ok(VectorExport { version, export: Some(out.finish().await?) })
}
