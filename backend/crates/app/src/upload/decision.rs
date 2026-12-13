// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::HashSet;

use serde::Serialize;
use uuid::Uuid;

use crate::catalog::tags::split_artist_names;
use crate::text::normalize_key;

pub(crate) const DURATION_TOLERANCE_SECONDS: i32 = 3;

pub(crate) fn durations_match(a: i32, b: i32) -> bool {
    a.abs_diff(b) <= DURATION_TOLERANCE_SECONDS.unsigned_abs()
}

pub(super) fn artist_keys(names: &[String]) -> HashSet<String> {
    // A credit such as "Earth, Wind & Fire" may be stored as one artist.
    let mut keys = HashSet::new();
    for name in names {
        let parts = split_artist_names(name);
        if !parts.is_empty() {
            keys.insert(normalize_key(name));
            keys.extend(parts.iter().map(|part| normalize_key(part)));
        }
    }
    keys
}

pub(crate) enum UploadMode {
    Default,
    KeepExisting,
    Replace { id: Uuid, hash: String },
}

#[derive(Debug, Serialize, PartialEq, Eq)]
pub enum ImportDecision {
    New,
    Duplicate,
    PossibleMatch,
    // Only the explicit upgrade operation can supply this target. It must
    // still be checked against the locked row before publishing the file.
    #[serde(skip)]
    ConfirmedReplacement {
        id: Uuid,
        hash: String,
    },
}

impl UploadMode {
    pub(super) fn decide(self, exact_hash: bool, possible_match: bool) -> ImportDecision {
        if exact_hash {
            return ImportDecision::Duplicate;
        }
        match self {
            Self::Replace { id, hash } => ImportDecision::ConfirmedReplacement { id, hash },
            _ if possible_match => ImportDecision::PossibleMatch,
            _ => ImportDecision::New,
        }
    }
}
