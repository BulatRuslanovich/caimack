// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::{HashMap, HashSet};

use serde::{Deserialize, Serialize};
use serde_with::skip_serializing_none;
use sqlx::PgPool;
use uuid::Uuid;

use super::decision::{ImportDecision, UploadMode, artist_keys, durations_match};
use crate::AppResult;
use crate::catalog::dto::TrackDto;
use crate::catalog::tracks;
use crate::text::normalize_key;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProbeFile {
    pub file_name: String,
    pub content_hash: Option<String>,
    pub title: Option<String>,
    pub artist: Option<String>,
    pub duration_seconds: Option<i32>,
}

#[derive(Debug, Clone, Copy, Serialize, PartialEq, Eq)]
pub enum ProbeBasis {
    None,
    Tags,
    Hash,
    HashAndTags,
}

#[skip_serializing_none]
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ProbeMatch {
    pub file_name: String,
    pub verdict: ImportDecision,
    pub basis: ProbeBasis,
    #[serde(rename = "match")]
    pub matched: Option<TrackDto>,
}

#[derive(Debug, Serialize)]
pub struct ProbeResult {
    pub files: Vec<ProbeMatch>,
}

struct TagCandidate {
    title: String,
    artists: HashSet<String>,
    duration: Option<i32>,
}

pub async fn probe(db: &PgPool, user: Uuid, files: Vec<ProbeFile>) -> AppResult<ProbeResult> {
    if files.is_empty() {
        return Ok(ProbeResult { files: vec![] });
    }

    let mut hashes: HashMap<usize, String> = HashMap::new();
    let mut candidates = HashMap::new();
    for (index, file) in files.iter().enumerate() {
        if let Some(hash) = file.content_hash.as_deref().map(str::to_ascii_lowercase)
            && hash.len() == 64
            && hash.chars().all(|c| c.is_ascii_digit() || ('a'..='f').contains(&c))
        {
            hashes.insert(index, hash);
        }
        let title = file.title.as_deref().map(str::trim).filter(|t| !t.is_empty());
        if let (Some(title), Some(artist)) = (title, &file.artist) {
            let artists = artist_keys(std::slice::from_ref(artist));
            if !artists.is_empty() {
                candidates.insert(
                    index,
                    TagCandidate {
                        title: normalize_key(title),
                        artists,
                        duration: file.duration_seconds.filter(|seconds| *seconds > 0),
                    },
                );
            }
        }
    }

    let distinct: Vec<String> = hashes.values().cloned().collect::<HashSet<_>>().into_iter().collect();
    let known: HashMap<String, Uuid> = if distinct.is_empty() {
        HashMap::new()
    } else {
        sqlx::query!("SELECT content_hash, id FROM tracks WHERE content_hash = ANY($1)", &distinct)
            .fetch_all(db)
            .await?
            .into_iter()
            .map(|row| (row.content_hash, row.id))
            .collect()
    };
    let by_hash: HashMap<usize, Uuid> =
        hashes.iter().filter_map(|(index, hash)| known.get(hash).map(|id| (*index, *id))).collect();

    let by_tags = match_by_tags(db, &candidates, &by_hash).await?;

    let ids: Vec<Uuid> = by_hash.values().copied().chain(by_tags.values().copied()).collect();
    let matched = tracks::by_ids(db, user, &ids).await?;

    let results = files
        .into_iter()
        .enumerate()
        .map(|(index, file)| {
            let exact = by_hash.get(&index);
            let possible = by_tags.get(&index);
            let verdict = UploadMode::Default.decide(exact.is_some(), possible.is_some());
            let track = exact.or(possible);
            let basis = if exact.is_some() {
                ProbeBasis::Hash
            } else if possible.is_some() {
                ProbeBasis::Tags
            } else {
                match (hashes.contains_key(&index), candidates.contains_key(&index)) {
                    (true, true) => ProbeBasis::HashAndTags,
                    (true, false) => ProbeBasis::Hash,
                    (false, true) => ProbeBasis::Tags,
                    (false, false) => ProbeBasis::None,
                }
            };
            let matched = track.and_then(|id| matched.get(id).cloned());
            ProbeMatch { file_name: file.file_name, verdict, basis, matched }
        })
        .collect();
    Ok(ProbeResult { files: results })
}

async fn match_by_tags(
    db: &PgPool,
    candidates: &HashMap<usize, TagCandidate>,
    by_hash: &HashMap<usize, Uuid>,
) -> AppResult<HashMap<usize, Uuid>> {
    let unmatched = candidates.iter().filter(|(index, _)| !by_hash.contains_key(index));
    let titles: Vec<String> = unmatched.clone().map(|(_, tags)| tags.title.clone()).collect();
    if titles.is_empty() {
        return Ok(HashMap::new());
    }
    let rows = sqlx::query!(
        r#"SELECT t.id, t.normalized_title, t.duration_seconds,
                  ARRAY(SELECT a.normalized_name FROM track_artists ta JOIN artists a ON a.id = ta.artist_id
                        WHERE ta.track_id = t.id) AS "artist_keys!"
           FROM tracks t WHERE t.normalized_title = ANY($1) ORDER BY t.id"#,
        &titles
    )
    .fetch_all(db)
    .await?;

    let mut by_title = HashMap::new();
    for row in &rows {
        by_title.entry(&row.normalized_title).or_insert_with(Vec::new).push(row);
    }
    let mut matches = HashMap::new();
    for (index, tags) in unmatched {
        let Some(rows) = by_title.get(&tags.title) else { continue };
        let matching = rows.iter().filter(|row| {
            tags.duration.is_none_or(|duration| durations_match(duration, row.duration_seconds))
                && row.artist_keys.iter().any(|key| tags.artists.contains(key))
        });
        if let Some(best) =
            matching.min_by_key(|row| tags.duration.map(|duration| duration.abs_diff(row.duration_seconds)))
        {
            matches.insert(*index, best.id);
        }
    }
    Ok(matches)
}
