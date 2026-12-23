// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::BTreeMap;
use std::time::Duration;

use app::recommendations::home::MixKind;
use app::sync;
use axum::body::Body;
use axum::http::{HeaderMap, StatusCode, header};
use axum::response::{IntoResponse, Response};
use axum::{
    Router,
    extract::State,
    routing::{get, post},
};
use futures_util::StreamExt;
use serde::Deserialize;
use serde_json::json;
use tokio::sync::{Semaphore, SemaphorePermit};
use tokio_util::io::ReaderStream;
use uuid::Uuid;

use crate::auth::CurrentUser;
use crate::extract::{Json, Query, RoutePath};
use crate::files::FileReply;
use crate::problem::ApiResult;
use crate::state::AppState;

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/sync/snapshot", get(snapshot))
        .route("/api/sync/state", get(user_state))
        .layer(tower_http::compression::CompressionLayer::new().gzip(true))
        .route("/api/sync/status", get(status))
        .route("/api/sync/identity", get(identity))
        .route("/api/sync/vectors", get(vectors))
        .route("/api/sync/actions", post(actions))
        .route("/api/sync/tracks/{id}/tags", get(tags))
        .route("/api/sync/tracks/{id}/audio", get(audio))
        .layer(axum::middleware::map_response(|mut response: Response| async move {
            response.headers_mut().insert(header::CACHE_CONTROL, header::HeaderValue::from_static("private, no-store"));
            response
        }))
}

async fn identity(State(state): State<AppState>, CurrentUser(user): CurrentUser) -> ApiResult<impl IntoResponse> {
    let server_id: Uuid = sqlx::query_scalar("SELECT id FROM sync_identity").fetch_one(&state.db).await?;
    Ok(([("Cache-Control", "private, no-store")], Json(json!({"serverId":server_id,"userId":user.user_id}))))
}

// Bound temporary disk use even when readers are slow or disconnected.
static EXPORTS: Semaphore = Semaphore::const_new(2);

fn reserve_export() -> ApiResult<SemaphorePermit<'static>> {
    EXPORTS.try_acquire().map_err(|_| {
        app::AppError::too_many_requests("Too many attempts. Try again in {0} s.", Duration::from_secs(5)).arg(5).into()
    })
}

fn download(export: sync::Export, permit: SemaphorePermit<'static>) -> Response {
    let stream = ReaderStream::with_capacity(export.file, 64 * 1024).map(move |chunk| {
        let _keep_until_body_drops = &permit;
        chunk
    });
    (
        [
            (header::CACHE_CONTROL, "private, no-store".to_owned()),
            (header::CONTENT_TYPE, "application/json".to_owned()),
            (header::CONTENT_LENGTH, export.length.to_string()),
        ],
        Body::from_stream(stream),
    )
        .into_response()
}

fn recommendations_revision(state: &AppState) -> Option<String> {
    state.recommendations.enabled.then(|| state.recommendations.index.published_revision())
}

async fn current(state: &AppState, user: Uuid) -> ApiResult<sync::Status> {
    let mut conn = state.db.acquire().await?;
    Ok(sync::status(&mut conn, user, recommendations_revision(state).as_deref()).await?)
}

async fn status(State(state): State<AppState>, CurrentUser(user): CurrentUser) -> ApiResult<impl IntoResponse> {
    Ok(Json(current(&state, user.user_id).await?))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct StateQuery {
    catalog_revision: String,
}

async fn user_state(
    State(state): State<AppState>,
    CurrentUser(user): CurrentUser,
    Query(query): Query<StateQuery>,
) -> ApiResult<Response> {
    export(&state, user.user_id, Some(&query.catalog_revision)).await
}

async fn snapshot(State(state): State<AppState>, CurrentUser(user): CurrentUser) -> ApiResult<Response> {
    export(&state, user.user_id, None).await
}

async fn export(state: &AppState, user: Uuid, expected: Option<&str>) -> ApiResult<Response> {
    let permit = reserve_export()?;
    for _ in 0..2 {
        let (mut output, revision) =
            sync::export(&state.db, &state.storage, user, recommendations_revision(state).as_deref(), expected).await?;
        if expected.is_some_and(|catalog| catalog != revision.catalog_revision) {
            return Ok(StatusCode::PRECONDITION_FAILED.into_response());
        }
        // These services use their own pool connections. Never label their
        // result with a later revision, or reuse a previous day's listener.
        personal_fields(state, user, &mut output).await?;
        if current(state, user).await? == revision {
            return Ok((
                [
                    ("X-Caimack-Catalog-Revision", revision.catalog_revision),
                    ("X-Caimack-State-Revision", revision.state_revision),
                ],
                download(output.finish().await?, permit),
            )
                .into_response());
        }
    }
    Err(app::AppError::conflict("The library changed during export. Try again.").into())
}

async fn personal_fields(state: &AppState, user: Uuid, snapshot: &mut sync::Manifest) -> ApiResult<()> {
    let reco = &state.recommendations;
    reco.listeners.forget(user);
    snapshot.field("recommendationsEnabled", &reco.enabled).await?;
    if reco.enabled {
        let mut mixes = BTreeMap::new();
        for kind in [MixKind::Daily, MixKind::New, MixKind::Top] {
            mixes.insert(format!("{kind:?}").to_lowercase(), reco.mix(user, kind).await?);
        }
        snapshot.field("mixes", &mixes).await?;
        snapshot.field("radio", &reco.offline_radio(user).await?).await?;
    } else {
        snapshot.field("mixes", &json!({})).await?;
        snapshot.field("radio", &json!({"tracks":[]})).await?;
    }
    snapshot
        .field("feed", &reco.feed(&state.storage, &app::catalog::overview::StatsCache::default(), user, 20).await?)
        .await?;
    snapshot.field("settings", &app::library::settings::get(&state.db, user).await?).await?;
    Ok(())
}

#[derive(Deserialize)]
struct VectorQuery {
    version: Option<String>,
}

async fn vectors(State(state): State<AppState>, Query(query): Query<VectorQuery>) -> ApiResult<Response> {
    let permit = reserve_export()?;
    let result = sync::vectors(&state.db, query.version.as_deref()).await?;
    Ok(vector_response(result, permit))
}

fn vector_response(result: sync::VectorExport, permit: SemaphorePermit<'static>) -> Response {
    let response = match result.export {
        Some(export) => download(export, permit),
        None => (StatusCode::PRECONDITION_FAILED, [(header::CACHE_CONTROL, "private, no-store")]).into_response(),
    };
    ([(header::ETAG, format!("\"{}\"", result.version))], response).into_response()
}

async fn actions(
    State(state): State<AppState>,
    CurrentUser(user): CurrentUser,
    Json(batch): Json<sync::actions::Batch>,
) -> ApiResult<impl IntoResponse> {
    let result = sync::actions::exchange(&state.db, &state.storage, user.user_id, batch).await?;
    state.recommendations.listeners.forget(user.user_id);
    Ok(Json(result))
}

#[derive(Deserialize)]
struct Version {
    version: String,
}

async fn tags(
    State(state): State<AppState>,
    RoutePath(id): RoutePath<Uuid>,
    Query(query): Query<Version>,
) -> ApiResult<impl IntoResponse> {
    Ok(Json(sync::tags::get(&state.db, &state.storage, id, &query.version).await?))
}

async fn audio(
    State(state): State<AppState>,
    RoutePath(id): RoutePath<Uuid>,
    Query(query): Query<Version>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    let track = app::streaming::open_track(&state.db, &state.storage, id).await?;
    if track.etag != format!("\"{}\"", query.version) {
        return Ok(StatusCode::PRECONDITION_FAILED.into_response());
    }
    Ok(FileReply {
        source: track.source,
        content_type: track.content_type,
        etag: track.etag,
        cache_control: "private, no-store",
        ranges: true,
    }
    .send(&headers)
    .await)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn vector_download_reports_the_current_version_even_on_mismatch() -> anyhow::Result<()> {
        static SLOT: Semaphore = Semaphore::const_new(1);
        let file = tokio::fs::File::open("Cargo.toml").await?;
        let length = file.metadata().await?.len();
        let response = vector_response(
            sync::VectorExport { version: "current".into(), export: Some(sync::Export { file, length }) },
            SLOT.try_acquire()?,
        );
        assert_eq!(response.status(), StatusCode::OK);
        assert_eq!(response.headers()[header::ETAG], "\"current\"");
        drop(response);

        let response =
            vector_response(sync::VectorExport { version: "next".into(), export: None }, SLOT.try_acquire()?);
        assert_eq!(response.status(), StatusCode::PRECONDITION_FAILED);
        assert_eq!(response.headers()[header::ETAG], "\"next\"");
        assert_eq!(response.headers()[header::CACHE_CONTROL], "private, no-store");
        assert!(axum::body::to_bytes(response.into_body(), 1).await?.is_empty());
        Ok(())
    }

    static SLOT_TEST: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn status_needs_no_export_slots_or_catalog_rows(db: sqlx::PgPool) -> anyhow::Result<()> {
        let _lock = SLOT_TEST.lock().await;
        let _slots = EXPORTS.try_acquire_many(2)?;
        let mut tx = db.begin().await?;
        sqlx::query("LOCK TABLE tracks, track_embeddings IN ACCESS EXCLUSIVE MODE").execute(&mut *tx).await?;
        let mut conn = db.acquire().await?;
        sqlx::query("SET statement_timeout = '2s'").execute(&mut *conn).await?;
        let response = sync::status(&mut conn, Uuid::now_v7(), Some(&"a".repeat(64))).await?;
        assert!(serde_json::to_vec(&response)?.len() <= 1024);
        Ok(())
    }

    #[tokio::test]
    async fn dropping_an_unfinished_download_frees_an_export_slot() -> anyhow::Result<()> {
        let _lock = SLOT_TEST.lock().await;
        let file = tokio::fs::File::open("Cargo.toml").await?;
        let length = file.metadata().await?.len();
        let response = download(sync::Export { file, length }, reserve_export().unwrap());
        assert_eq!(response.headers()[header::CONTENT_TYPE], "application/json");
        assert_eq!(response.headers()[header::CONTENT_LENGTH], length.to_string());
        assert_eq!(response.headers()[header::CACHE_CONTROL], "private, no-store");
        let body = response.into_body();
        let _second = reserve_export().unwrap();
        let busy = reserve_export().unwrap_err().into_response();
        assert_eq!(busy.status(), StatusCode::TOO_MANY_REQUESTS);
        assert_eq!(busy.headers()[header::RETRY_AFTER], "5");
        drop(body);
        assert!(reserve_export().is_ok());
        Ok(())
    }
}
