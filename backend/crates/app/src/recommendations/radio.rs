// SPDX-License-Identifier: AGPL-3.0-only

use std::sync::Arc;

use reco::radio::{self, Focus, RadioRequest};
use reco::session::Session;
use reco::taste;
use serde::{Deserialize, Serialize};
use serde_with::skip_serializing_none;
use uuid::Uuid;

use super::impressions::{self, ExactShown, RadioContext};
use super::{ReasonDto, Recommendations, RecommendedTrackDto, SignalsDto, reasons, session};
use crate::catalog::tracks;
use crate::library::playlists;
use crate::{AppError, AppResult};

pub const MAX_BATCH: i64 = 20;
const DEFAULT_BATCH: i64 = 6;

#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RadioRequestDto {
    pub session_id: Option<Uuid>,
    pub seed_track_id: Option<Uuid>,
    pub playlist_id: Option<Uuid>,
    pub exclude: Option<Vec<Uuid>>,
    pub limit: Option<i64>,
    pub focus: Option<String>,
    pub radio_mode: RadioMode,
    pub radio_client: Option<RadioClient>,
    pub transition_from_track_id: Option<Uuid>,
}

#[derive(Debug, Clone, Copy, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum RadioClient {
    Web,
    Desktop,
    Android,
}

impl RadioClient {
    const fn key(self) -> &'static str {
        match self {
            Self::Web => "web",
            Self::Desktop => "desktop",
            Self::Android => "android",
        }
    }
}

#[derive(Debug, Clone, Copy, Default, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum RadioMode {
    #[default]
    Personal,
    Autoplay,
    Track,
    Playlist,
}

impl RadioMode {
    const fn keys(self) -> (&'static str, &'static str) {
        match self {
            Self::Personal => ("personal", "radio"),
            Self::Autoplay => ("autoplay", "radio:autoplay"),
            Self::Track => ("track", "radio:track"),
            Self::Playlist => ("playlist", "radio:playlist"),
        }
    }
}

#[skip_serializing_none]
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RadioBatchDto {
    pub tracks: Vec<RecommendedTrackDto>,
    pub seed_track_id: Option<Uuid>,
    pub playlist_seed_count: Option<usize>,
}

impl Recommendations {
    pub async fn radio(&self, user: Uuid, request: RadioRequestDto) -> AppResult<RadioBatchDto> {
        if (request.radio_mode == RadioMode::Playlist) != request.playlist_id.is_some() {
            return Err(AppError::validation("The playlist ID and playlist radio mode must be provided together."));
        }
        self.radio_batch(user, request, true).await
    }

    pub async fn playlist_suggestions(&self, user: Uuid, playlist: Uuid) -> AppResult<RadioBatchDto> {
        self.radio_batch(
            user,
            RadioRequestDto {
                playlist_id: Some(playlist),
                radio_mode: RadioMode::Playlist,
                limit: Some(12),
                focus: Some("closer".into()),
                ..Default::default()
            },
            false,
        )
        .await
    }

    /// Preparing an offline station is not a listening impression. Only the
    /// phone's actual playback events should influence the listener profile.
    pub async fn offline_radio(&self, user: Uuid) -> AppResult<RadioBatchDto> {
        let mut tracks = Vec::new();
        let mut excluded = Vec::new();
        // A station spans several ordinary radio batches. Artist diversity caps
        // apply to a short batch, not to the entire day-long offline station.
        for _ in 0..100 {
            let remaining = 100 - tracks.len();
            if remaining == 0 {
                break;
            }
            let batch = self
                .radio_batch(
                    user,
                    RadioRequestDto {
                        limit: Some(i64::try_from(remaining.min(20)).unwrap_or(20)),
                        transition_from_track_id: excluded.last().copied(),
                        exclude: Some(excluded.clone()),
                        ..Default::default()
                    },
                    false,
                )
                .await?;
            if batch.tracks.is_empty() {
                break;
            }
            for track in batch.tracks {
                if !excluded.contains(&track.track.id) {
                    excluded.push(track.track.id);
                    tracks.push(track);
                }
            }
        }
        Ok(RadioBatchDto { tracks, seed_track_id: None, playlist_seed_count: None })
    }

    async fn radio_batch(&self, user: Uuid, request: RadioRequestDto, record: bool) -> AppResult<RadioBatchDto> {
        let limit = request.limit.unwrap_or(DEFAULT_BATCH);
        if !(1..=MAX_BATCH).contains(&limit) {
            return Err(AppError::validation("Radio limit must be between 1 and {0}.").arg(MAX_BATCH));
        }
        let focus = match request.focus.as_deref() {
            None | Some("" | "balanced") => Focus::Balanced,
            Some("closer") => Focus::Closer,
            Some("wider") => Focus::Wider,
            Some(other) => return Err(AppError::validation("Unknown radio focus '{0}'.").arg(other)),
        };
        let members = match request.playlist_id {
            Some(playlist) => Some(playlists::track_ids(&self.db, user, playlist).await?),
            None => None,
        };
        let (mode, source) = request.radio_mode.keys();
        let client = request.radio_client.map_or("unknown", RadioClient::key);

        let library = self.index.library();
        let snapshot = &library.snapshot;
        if snapshot.is_empty() {
            return Ok(RadioBatchDto {
                tracks: vec![],
                seed_track_id: None,
                playlist_seed_count: members.as_ref().map(|_| 0),
            });
        }

        let listener = self.listeners.get(&self.db, user).await?;
        let events = if members.is_some() && !record {
            Vec::new()
        } else {
            session::load(&self.db, user, request.session_id).await?
        };

        let queue = request.exclude.unwrap_or_default();
        let seed = request.seed_track_id;
        let previous = request.transition_from_track_id;
        let playlist_id = request.playlist_id;
        let session_id = request.session_id;
        let model = if record {
            self.radio_models.get(&self.db, user).await.unwrap_or_else(|error| {
                tracing::warn!(%error, "Loading radio model failed");
                None
            })
        } else {
            None
        };
        let model_version = model.as_ref().map(|published| published.revision);
        let computing_library = Arc::clone(&library);
        let db = self.db.clone();
        let (batch, playlist_seed_count) = self
            .compute
            .run(move || {
                let snapshot = &computing_library.snapshot;
                let taste = taste::taste(snapshot, &listener);
                let session = Session::build(snapshot, &events, chrono::Utc::now().timestamp());
                // ComputePool runs this on a bounded blocking worker. Only the
                // ranking pass knows which tracks made the candidate pool.
                let load_sections = |ids: &[Uuid]| {
                    tokio::runtime::Handle::current()
                        .block_on(super::index::radio_sections(&db, snapshot, ids))
                        .unwrap_or_else(|error| {
                            tracing::warn!(%error, "Ranking radio without section vectors");
                            Default::default()
                        })
                };
                let request = RadioRequest {
                    load_sections: Some(&load_sections),
                    seed,
                    queue: &queue,
                    recent: &session.heard[session.heard.len().saturating_sub(3)..],
                    session: Some(&session),
                    limit: usize::try_from(limit).unwrap_or(1),
                    focus,
                    transition_from: previous,
                    model: model.as_ref().map(|published| &published.model),
                };
                if let Some(members) = members {
                    let (batch, seed_count) = radio::for_playlist(snapshot, &listener, &taste, &request, &members);
                    (batch, Some(seed_count))
                } else {
                    (radio::next(snapshot, &listener, &taste, &request), None)
                }
            })
            .await?;

        let anchor = batch.anchor.map(|row| snapshot.meta(row).track_id);
        let ids: Vec<Uuid> = batch.picks.iter().map(|pick| snapshot.meta(pick.row).track_id).chain(anchor).collect();
        let found = tracks::by_ids(&self.db, user, &ids).await?;
        let anchor_title = anchor.and_then(|id| found.get(&id)).map(|track| track.title.clone());

        let (mut tracks, shown): (Vec<_>, Vec<_>) = batch
            .picks
            .iter()
            .enumerate()
            .filter_map(|(index, pick)| {
                let id = snapshot.meta(pick.row).track_id;
                let reason = if pick.explore {
                    ReasonDto { subject_id: anchor, ..ReasonDto::new(reasons::DISCOVERY) }
                } else if batch.moved && index == 0 {
                    ReasonDto::new(reasons::MATCHES_YOUR_TASTE)
                } else if playlist_seed_count.is_some_and(|count| count > 1) {
                    ReasonDto::new(reasons::SOUNDS_LIKE_PLAYLIST)
                } else if let Some(title) = &anchor_title {
                    ReasonDto { kind: reasons::SOUNDS_LIKE, subject: Some(title.clone()), subject_id: anchor }
                } else {
                    ReasonDto::new(reasons::MATCHES_YOUR_TASTE)
                };
                let track = RecommendedTrackDto {
                    track: found.get(&id)?.clone(),
                    reason,
                    score: Some(f64::from(pick.score)),
                    signals: Some(SignalsDto { explore: pick.explore, impression_id: None }),
                };
                Some((
                    track,
                    ExactShown {
                        track: id,
                        explore: pick.explore,
                        score: pick.score,
                        reference_score: pick.reference_score,
                        features: pick.features,
                        category: pick.category.key(),
                        trainable: !(batch.moved && index == 0),
                    },
                ))
            })
            .unzip();
        if record {
            let context = RadioContext {
                mode,
                client,
                source,
                session_id,
                policy_version: radio::POLICY_VERSION,
                model_version,
                details: serde_json::json!({
                    "seedTrackId": seed, "anchorTrackId": anchor, "transitionFromTrackId": previous,
                    "playlistId": playlist_id, "focus": request.focus.as_deref().unwrap_or("balanced"),
                }),
            };
            match impressions::record_exact(&self.db, user, &context, &shown).await {
                Ok(ids) => {
                    for (track, id) in tracks.iter_mut().zip(ids) {
                        if let Some(signals) = &mut track.signals {
                            signals.impression_id = Some(id);
                        }
                    }
                }
                Err(error) => tracing::error!(%error, count = shown.len(), "Recording exact radio impressions failed"),
            }
        }
        Ok(RadioBatchDto { tracks, seed_track_id: anchor, playlist_seed_count })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn online_radio_has_an_explicit_mode() {
        assert!(serde_json::from_value::<RadioRequestDto>(serde_json::json!({})).is_err());
        let autoplay =
            serde_json::from_value::<RadioRequestDto>(serde_json::json!({ "radioMode": "autoplay" })).unwrap();
        assert_eq!(autoplay.radio_mode, RadioMode::Autoplay);
    }
}
