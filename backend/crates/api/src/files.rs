// SPDX-License-Identifier: AGPL-3.0-only

use std::io::SeekFrom;

use app::storage::OpenedFile;
use axum::body::Body;
use axum::http::{HeaderMap, HeaderValue, StatusCode, header};
use axum::response::{IntoResponse, Response};
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use tokio_util::io::ReaderStream;

use crate::problem::ApiError;

pub struct FileReply {
    pub source: OpenedFile,
    pub content_type: String,
    pub etag: String,
    pub cache_control: &'static str,
    pub ranges: bool,
}

impl FileReply {
    pub async fn send(self, request: &HeaderMap) -> Response {
        match self.respond(request).await {
            Ok(response) => response,
            Err(error) => ApiError::from(app::AppError::Internal(error)).into_response(),
        }
    }

    async fn respond(self, request: &HeaderMap) -> anyhow::Result<Response> {
        let mut headers = HeaderMap::new();
        insert(&mut headers, header::CACHE_CONTROL, self.cache_control);
        insert(&mut headers, header::ETAG, &self.etag);

        if etag_matches(request, &self.etag) {
            return Ok((StatusCode::NOT_MODIFIED, headers).into_response());
        }

        let mut file = self.source.file;
        let length = self.source.metadata.len();

        insert(&mut headers, header::CONTENT_TYPE, &self.content_type);
        if self.ranges {
            insert(&mut headers, header::ACCEPT_RANGES, "bytes");
        }

        // We publish a strong ETag and no Last-Modified validator.
        let range =
            if self.ranges && request.get(header::IF_RANGE).is_none_or(|tag| tag.as_bytes() == self.etag.as_bytes()) {
                requested_range(request, length)
            } else {
                None
            };
        let (status, start, count) = match range {
            None => (StatusCode::OK, 0, length),
            Some(Range::Unsatisfiable) => {
                insert(&mut headers, header::CONTENT_RANGE, &format!("bytes */{length}"));
                return Ok((StatusCode::RANGE_NOT_SATISFIABLE, headers).into_response());
            }
            Some(Range::Bytes(start, end)) => {
                insert(&mut headers, header::CONTENT_RANGE, &format!("bytes {start}-{end}/{length}"));
                (StatusCode::PARTIAL_CONTENT, start, end - start + 1)
            }
        };

        if start != 0 {
            file.seek(SeekFrom::Start(start)).await?;
        }
        insert(&mut headers, header::CONTENT_LENGTH, &count.to_string());
        let body = Body::from_stream(ReaderStream::new(file.take(count)));
        Ok((status, headers, body).into_response())
    }
}

fn insert(headers: &mut HeaderMap, name: header::HeaderName, value: &str) {
    if let Ok(value) = HeaderValue::from_str(value) {
        headers.insert(name, value);
    }
}

pub(crate) fn etag_matches(request: &HeaderMap, etag: &str) -> bool {
    request
        .get_all(header::IF_NONE_MATCH)
        .iter()
        .filter_map(|value| value.to_str().ok())
        .flat_map(|value| value.split(','))
        .map(|tag| tag.trim().trim_start_matches("W/"))
        .any(|tag| tag == "*" || tag == etag)
}

#[derive(Debug, PartialEq, Eq)]
enum Range {
    Bytes(u64, u64),
    Unsatisfiable,
}

fn requested_range(request: &HeaderMap, length: u64) -> Option<Range> {
    let value = request.get(header::RANGE)?.to_str().ok()?.trim();
    let spec = value.strip_prefix("bytes=")?.trim();
    if spec.contains(',') {
        return None;
    }
    let (first, last) = spec.split_once('-')?;
    let (first, last) = (first.trim(), last.trim());

    let range = match (first.is_empty(), last.is_empty()) {
        (true, true) => return None,
        (true, false) => {
            let suffix: u64 = last.parse().ok()?;
            if suffix == 0 || length == 0 {
                return Some(Range::Unsatisfiable);
            }
            Range::Bytes(length.saturating_sub(suffix), length - 1)
        }
        (false, _) => {
            let start: u64 = first.parse().ok()?;
            let end: u64 = if last.is_empty() { u64::MAX } else { last.parse().ok()? };
            if end < start {
                return None;
            }
            if start >= length {
                return Some(Range::Unsatisfiable);
            }
            Range::Bytes(start, end.min(length - 1))
        }
    };
    Some(range)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn with_range(value: &str) -> HeaderMap {
        let mut headers = HeaderMap::new();
        headers.insert(header::RANGE, HeaderValue::from_str(value).unwrap());
        headers
    }

    #[test]
    fn ranges_follow_rfc_9110() {
        let cases = ["bytes=0-99", "bytes=-10", "bytes=990-", "bytes=5000-", "bytes=0-1,5-6", "items=0-1", "bytes=9-3"];
        let parsed: Vec<_> = cases.iter().map(|value| requested_range(&with_range(value), 1000)).collect();
        assert_eq!(
            parsed,
            [
                Some(Range::Bytes(0, 99)),
                Some(Range::Bytes(990, 999)),
                Some(Range::Bytes(990, 999)),
                Some(Range::Unsatisfiable),
                None,
                None,
                None,
            ]
        );
    }

    #[tokio::test]
    async fn a_resumed_download_requires_the_current_strong_etag() -> anyhow::Result<()> {
        let path = std::env::temp_dir().join(format!("caimack-range-{}", uuid::Uuid::now_v7()));
        tokio::fs::write(&path, b"abcdef").await?;
        for (validator, status, expected) in [
            (r#""current""#, StatusCode::PARTIAL_CONTENT, "def"),
            (r#""old""#, StatusCode::OK, "abcdef"),
            (r#"W/"current""#, StatusCode::OK, "abcdef"),
        ] {
            let mut headers = with_range("bytes=3-");
            headers.insert(header::IF_RANGE, HeaderValue::from_static(validator));
            let reply = FileReply {
                source: OpenedFile::open(&path).await?.unwrap(),
                content_type: "audio/mpeg".into(),
                etag: r#""current""#.into(),
                cache_control: "private",
                ranges: true,
            };
            let response = reply.send(&headers).await;
            assert_eq!(response.status(), status);
            assert_eq!(axum::body::to_bytes(response.into_body(), 6).await?, expected);
        }
        tokio::fs::remove_file(path).await?;
        Ok(())
    }

    #[tokio::test]
    async fn ranges_use_the_open_file_after_its_path_is_replaced() -> anyhow::Result<()> {
        let path = std::env::temp_dir().join(format!("caimack-open-{}", uuid::Uuid::now_v7()));
        let moved = path.with_extension("moved");
        tokio::fs::write(&path, b"original").await?;
        let source = OpenedFile::open(&path).await?.unwrap();
        tokio::fs::rename(&path, &moved).await?;
        tokio::fs::write(&path, b"new").await?;
        let reply = FileReply {
            source,
            content_type: "audio/mpeg".into(),
            etag: r#""original""#.into(),
            cache_control: "private",
            ranges: true,
        };
        let response = reply.send(&with_range("bytes=3-")).await;
        assert_eq!(response.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(response.headers()[header::CONTENT_RANGE], "bytes 3-7/8");
        assert_eq!(response.headers()[header::CONTENT_LENGTH], "5");
        assert_eq!(axum::body::to_bytes(response.into_body(), 5).await?, "ginal");
        tokio::fs::remove_file(path).await?;
        tokio::fs::remove_file(moved).await?;
        Ok(())
    }

    #[test]
    fn if_none_match_accepts_lists_and_weak_tags() {
        let mut headers = HeaderMap::new();
        headers.insert(header::IF_NONE_MATCH, HeaderValue::from_static("\"a\", W/\"b\""));
        assert!(etag_matches(&headers, "\"b\""));
    }
}
