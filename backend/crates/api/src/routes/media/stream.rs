// SPDX-License-Identifier: AGPL-3.0-only

use app::library::settings::AudioQuality;
use app::streaming::{self, HlsUnavailable};
use axum::extract::State;
use axum::http::{HeaderMap, HeaderValue, StatusCode, header};
use axum::response::{IntoResponse, Response};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::extract::{Json, Query, RoutePath};
use crate::files::{FileReply, etag_matches};
use crate::problem::{ApiError, ApiResult, validation_problem};
use crate::state::AppState;

const HLS_STATUS: &str = "x-caimack-hls-status";
const REVALIDATE: &str = "private, no-cache";

pub(super) async fn stream(
    State(state): State<AppState>,
    RoutePath(id): RoutePath<Uuid>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    let track = streaming::open_track(&state.db, &state.storage, id).await?;
    let reply = FileReply {
        source: track.source,
        content_type: track.content_type,
        etag: track.etag,
        cache_control: REVALIDATE,
        ranges: true,
    };
    Ok(reply.send(&headers).await)
}

#[derive(Serialize)]
struct Waveform {
    peaks: Vec<i32>,
    version: i32,
}

pub(super) async fn waveform(
    State(state): State<AppState>,
    RoutePath(id): RoutePath<Uuid>,
) -> ApiResult<impl IntoResponse> {
    let peaks = streaming::waveform(&state.db, id).await?;
    Ok(([(header::CACHE_CONTROL, "private, max-age=86400")], Json(Waveform { peaks, version: media::cues::VERSION })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct MasterQuery {
    max_quality: Option<String>,
    #[serde(default)]
    fixed_quality: bool,
}

fn quality(field: &str, value: Option<&str>, default: AudioQuality) -> Result<AudioQuality, Box<Response>> {
    match value.map(str::trim).filter(|v| !v.is_empty()) {
        None => Ok(default),
        Some(text) => AudioQuality::parse(text)
            .ok_or_else(|| Box::new(validation_problem(field, format!("The value '{text}' is not valid.")))),
    }
}

pub(super) async fn hls_master(
    State(state): State<AppState>,
    RoutePath(id): RoutePath<Uuid>,
    Query(query): Query<MasterQuery>,
    request: HeaderMap,
) -> Response {
    let max = match quality("maxQuality", query.max_quality.as_deref(), AudioQuality::Normal) {
        Ok(max) => max,
        Err(rejection) => return *rejection,
    };
    let master =
        match streaming::hls_master(&state.db, &state.storage, &state.transcodes, id, max, query.fixed_quality).await {
            Ok(master) => master,
            Err(error) => return ApiError::from(error).into_response(),
        };

    master_response(master, &request)
}

fn master_response(master: streaming::HlsMaster, request: &HeaderMap) -> Response {
    let mut headers = HeaderMap::new();
    if let Ok(etag) = HeaderValue::from_str(&master.etag) {
        headers.insert(header::ETAG, etag);
    }
    match master.playlist {
        Ok(playlist) => {
            headers.insert(header::CACHE_CONTROL, HeaderValue::from_static(REVALIDATE));
            if etag_matches(request, &master.etag) {
                return (StatusCode::NOT_MODIFIED, headers).into_response();
            }
            headers.insert(header::CONTENT_TYPE, HeaderValue::from_static("application/vnd.apple.mpegurl"));
            (StatusCode::OK, headers, playlist).into_response()
        }
        Err(reason) => {
            let status = match reason {
                HlsUnavailable::Original => "original",
                HlsUnavailable::Preparing => "preparing",
                HlsUnavailable::Busy => "busy",
            };
            headers.insert(HLS_STATUS, HeaderValue::from_static(status));
            headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
            if reason != HlsUnavailable::Original {
                headers.insert(header::RETRY_AFTER, HeaderValue::from_static("2"));
            }
            (StatusCode::ACCEPTED, headers).into_response()
        }
    }
}

#[derive(Deserialize)]
pub(super) struct AssetPath {
    id: Uuid,
    version: Option<String>,
    quality: String,
    file_name: String,
}

impl AssetPath {
    fn cache_control(&self) -> &'static str {
        if self.version.is_some() { "private, max-age=31536000, immutable" } else { REVALIDATE }
    }
}

pub(super) async fn hls_asset(
    State(state): State<AppState>,
    RoutePath(path): RoutePath<AssetPath>,
    headers: HeaderMap,
) -> Response {
    let quality = match quality("quality", Some(&path.quality), AudioQuality::Normal) {
        Ok(quality) => quality,
        Err(rejection) => return *rejection,
    };
    match streaming::hls_asset(
        &state.db,
        &state.storage,
        &state.hashes,
        path.id,
        quality,
        &path.file_name,
        path.version.as_deref(),
    )
    .await
    {
        Ok(asset) => {
            let reply = FileReply {
                source: asset.source,
                content_type: asset.content_type.to_owned(),
                etag: asset.etag,
                cache_control: path.cache_control(),
                ranges: true,
            };
            reply.send(&headers).await
        }
        Err(error) => ApiError::from(error).into_response(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn only_versioned_paths_are_immutable() -> anyhow::Result<()> {
        use axum::Router;
        use axum::body::Body;
        use axum::http::Request;
        use axum::routing::get;
        use tower::ServiceExt;

        let handler =
            |RoutePath(path): RoutePath<AssetPath>| async move { [(header::CACHE_CONTROL, path.cache_control())] };
        let router = Router::new()
            .route("/{id}/hls/{quality}/{file_name}", get(handler))
            .route("/{id}/hls/{version}/{quality}/{file_name}", get(handler));
        for (prefix, expected) in [
            (String::new(), "private, no-cache"),
            (format!("{}/", "a".repeat(64)), "private, max-age=31536000, immutable"),
        ] {
            for name in [media::ffmpeg::HLS_INDEX, media::ffmpeg::HLS_MEDIA] {
                let uri = format!("/{}/hls/{prefix}low/{name}", Uuid::nil());
                let response = router.clone().oneshot(Request::builder().uri(uri).body(Body::empty())?).await?;
                assert_eq!(response.status(), StatusCode::OK);
                assert_eq!(response.headers()[header::CACHE_CONTROL], expected);
            }
        }
        Ok(())
    }

    #[test]
    fn revalidate_the_master_even_when_a_previous_rendition_was_cached() {
        let master =
            |etag: &str| streaming::HlsMaster { playlist: Ok("#EXTM3U\n".into()), etag: format!("\"{etag}\"") };
        let mut request = HeaderMap::new();
        request.insert(header::IF_NONE_MATCH, HeaderValue::from_static("\"old\""));
        for (etag, status) in [("old", StatusCode::NOT_MODIFIED), ("new", StatusCode::OK)] {
            let response = master_response(master(etag), &request);
            assert_eq!(response.status(), status);
            assert_eq!(response.headers()[header::CACHE_CONTROL], "private, no-cache");
        }
        for (reason, status, retry) in [
            (HlsUnavailable::Original, "original", None),
            (HlsUnavailable::Preparing, "preparing", Some("2")),
            (HlsUnavailable::Busy, "busy", Some("2")),
        ] {
            let pending = streaming::HlsMaster { playlist: Err(reason), etag: "\"old\"".into() };
            let response = master_response(pending, &request);
            assert_eq!(response.status(), StatusCode::ACCEPTED);
            assert_eq!(response.headers()[header::CACHE_CONTROL], "no-store");
            assert_eq!(response.headers()[HLS_STATUS], status);
            assert_eq!(response.headers().get(header::RETRY_AFTER).map(|h| h.to_str().unwrap()), retry);
        }
    }
}
