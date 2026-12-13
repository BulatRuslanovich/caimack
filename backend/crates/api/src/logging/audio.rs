// SPDX-License-Identifier: AGPL-3.0-only

use std::sync::{Arc, Mutex};
use std::task::Poll;
use std::time::Instant;

use axum::body::{Body, Bytes};
use axum::http::{StatusCode, header};
use axum::response::Response;
use futures_util::{StreamExt, stream};
use serde::Serialize;

#[derive(Clone, Default)]
pub struct AudioTransfers(Arc<Mutex<Totals>>);

#[derive(Clone, Copy, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Totals {
    completed: u64,
    cancelled: u64,
    read_errors: u64,
    bytes: u64,
}

impl AudioTransfers {
    pub fn snapshot(&self) -> Totals {
        *self.0.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub(super) fn observe(self, response: Response) -> Response {
        if !matches!(response.status(), StatusCode::OK | StatusCode::PARTIAL_CONTENT)
            || !response.headers().get(header::CONTENT_TYPE).is_some_and(|v| v.as_bytes().starts_with(b"audio/"))
        {
            return response;
        }
        let Some(expected) = response.headers().get(header::CONTENT_LENGTH).and_then(|v| v.to_str().ok()?.parse().ok())
        else {
            return response;
        };
        let mut transfer = Transfer {
            totals: self,
            span: tracing::Span::current(),
            started: Instant::now(),
            status: response.status().as_u16(),
            expected,
            bytes: 0,
            failed: false,
        };
        response.map(|body| {
            let mut stream = body.into_data_stream();
            Body::from_stream(stream::poll_fn(move |cx| {
                let item = stream.poll_next_unpin(cx);
                if let Poll::Ready(chunk) = &item {
                    transfer.record(chunk.as_ref());
                }
                item
            }))
        })
    }
}

struct Transfer {
    totals: AudioTransfers,
    span: tracing::Span,
    started: Instant,
    status: u16,
    expected: u64,
    bytes: u64,
    failed: bool,
}

impl Transfer {
    fn record(&mut self, chunk: Option<&Result<Bytes, axum::Error>>) {
        match chunk {
            Some(Ok(chunk)) => self.bytes += chunk.len() as u64,
            Some(Err(_)) => self.failed = true,
            None => self.failed |= self.bytes != self.expected,
        }
    }
}

impl Drop for Transfer {
    fn drop(&mut self) {
        // HTTP may drop the body immediately after the last advertised byte,
        // without polling for EOF. An observed short EOF is a read error.
        let mut totals = self.totals.0.lock().unwrap_or_else(|e| e.into_inner());
        totals.bytes += self.bytes;
        let outcome = if self.failed {
            totals.read_errors += 1;
            "read_error"
        } else if self.bytes == self.expected {
            totals.completed += 1;
            "completed"
        } else {
            totals.cancelled += 1;
            "cancelled"
        };
        drop(totals);

        let _entered = self.span.enter();
        let status = self.status;
        let bytes = self.bytes;
        let expected_bytes = self.expected;
        let transfer_ms = self.started.elapsed().as_millis() as u64;
        if self.failed {
            tracing::error!(target: "http", status, outcome, bytes, expected_bytes, transfer_ms, "Audio transfer failed");
        } else {
            tracing::debug!(target: "http", status, outcome, bytes, expected_bytes, transfer_ms, "Audio transfer ended");
        }
    }
}
