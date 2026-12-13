// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use futures_util::{FutureExt, future::BoxFuture};
use reqwest::Url;
use uuid::Uuid;

use super::{Capabilities, MusicProvider, ProviderContext, SourceStatus};
use crate::integrations::music::audio::Audio;
use crate::integrations::music::{Candidate, PlaylistSnapshot, Recording, SearchAlbum, SearchResults};
use crate::integrations::yandex::{
    client::{TOKEN_REJECTED, YandexClient, YandexTrack, thumbnail_url},
    importer, playlist,
};
use crate::{AppError, AppResult};

const LIKES: &str = "/collection/tracks";
const TOKEN_TTL: Duration = Duration::from_secs(7200);

pub(super) fn register(context: &ProviderContext) -> Arc<dyn MusicProvider> {
    Arc::new(Yandex { client: YandexClient::new(context.yandex.clone()), tokens: Mutex::default() })
}

struct Yandex {
    client: YandexClient,
    tokens: Mutex<HashMap<Uuid, (Instant, String)>>,
}

impl Yandex {
    fn tokens(&self) -> std::sync::MutexGuard<'_, HashMap<Uuid, (Instant, String)>> {
        let mut tokens = self.tokens.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        tokens.retain(|_, (seen, _)| seen.elapsed() < TOKEN_TTL);
        tokens
    }

    async fn connected<T>(&self, user: Uuid, request: impl AsyncFnOnce(&str) -> AppResult<T>) -> AppResult<T> {
        let token = self
            .tokens()
            .get(&user)
            .map(|(_, token)| token.clone())
            .ok_or_else(|| AppError::validation("Add a Yandex Music token in the settings first."))?;
        let result = request(&token).await;
        if let Err(error) = &result
            && error.message().is_some_and(|message| message.template == TOKEN_REJECTED)
        {
            // A new connection can have been registered during the request.
            self.tokens().retain(|id, (_, current)| *id != user || *current != token);
        }
        result
    }
}

impl MusicProvider for Yandex {
    fn id(&self) -> &'static str {
        "yandex"
    }

    fn name(&self) -> &'static str {
        "Yandex Music"
    }

    fn set_token(&self, user: Uuid, token: Option<&str>) {
        if let Some(token) = token.map(str::trim) {
            let mut tokens = self.tokens();
            if token.is_empty() || token.len() > 512 {
                tokens.remove(&user);
            } else {
                tokens.insert(user, (Instant::now(), token.to_owned()));
            }
        }
    }

    fn capabilities(&self) -> Capabilities {
        Capabilities { tracks: true, albums: true, playlist: true, audio: true }
    }

    fn status(&self, user: Uuid) -> SourceStatus {
        if self.tokens().contains_key(&user) { SourceStatus::Ready } else { SourceStatus::NeedsToken }
    }

    fn parse_link(&self, url: &Url) -> Option<String> {
        if url.host_str() != Some("music.yandex.ru") {
            return None;
        }
        if url.path().trim_end_matches('/') == LIKES {
            return Some(LIKES.into());
        }
        if let Some(id) = url.path().trim_end_matches('/').strip_prefix("/album/") {
            return valid_id(id).then(|| format!("/album/{id}"));
        }
        playlist::api_path(url.as_str())
    }

    fn creates_playlist(&self, id: &str) -> bool {
        id != LIKES && !id.starts_with("/album/")
    }

    fn search<'a>(&'a self, user: Uuid, query: &'a str, albums: bool) -> BoxFuture<'a, AppResult<SearchResults>> {
        self.connected(user, async move |token| {
            let (tracks, found_albums) = self.client.search(token, query).await?;
            let albums = if albums {
                found_albums
                    .into_iter()
                    .filter(|album| valid_id(&album.id))
                    .map(|album| SearchAlbum {
                        url: format!("https://music.yandex.ru/album/{}", album.id),
                        title: album.title,
                        artist: album.artists.join(", "),
                        track_count: album.track_count,
                        cover_url: thumbnail_url(album.cover_uri.as_deref()),
                    })
                    .collect()
            } else {
                Vec::new()
            };
            Ok(SearchResults { tracks: tracks.into_iter().map(track).collect(), albums })
        })
        .boxed()
    }

    fn playlist<'a>(&'a self, user: Uuid, id: &'a str) -> BoxFuture<'a, AppResult<PlaylistSnapshot>> {
        self.connected(user, async move |token| {
            let client = &self.client;
            let (name, tracks) = if id == LIKES {
                let ids = client.liked_track_ids(token).await?;
                if ids.len() > crate::integrations::music::jobs::MAX_PLAYLIST_ITEMS {
                    return Err(AppError::validation("The playlist exceeds the import size limit."));
                }
                ("Yandex Music · Мне нравится".into(), client.tracks(token, &ids).await?)
            } else if let Some(id) = id.strip_prefix("/album/") {
                let (album, tracks) = client.album(token, id).await?;
                (album.title, tracks)
            } else {
                client.playlist(token, id).await?
            };
            if tracks.is_empty() {
                return Err(AppError::validation("Nothing to import here."));
            }
            Ok(PlaylistSnapshot { name, tracks: tracks.into_iter().map(track).collect(), omitted: 0, partial: false })
        })
        .boxed()
    }

    fn stage<'a>(
        &'a self,
        user: Uuid,
        candidate: &'a Candidate,
        _query: &'a str,
        _playlist_id: Option<&'a str>,
    ) -> BoxFuture<'a, AppResult<Audio>> {
        self.connected(user, async move |token| {
            if !valid_id(&candidate.id) {
                return Err(AppError::validation("Invalid Yandex Music track."));
            }
            let client = &self.client;
            let tracks = client.tracks(token, std::slice::from_ref(&candidate.id)).await?;
            let track = tracks
                .into_iter()
                .find(|track| track.id == candidate.id && track.available)
                .ok_or_else(|| AppError::validation("The Yandex Music track is unavailable."))?;
            importer::prepare(client, token, &track).await
        })
        .boxed()
    }
}

fn valid_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 20 && id.bytes().all(|byte| byte.is_ascii_digit())
}

fn track(track: YandexTrack) -> Candidate {
    let artist = importer::artist(&track);
    Candidate {
        track: Recording { title: track.title, artist, duration: track.duration_seconds, isrc: None },
        source: "yandex".into(),
        id: track.id,
        format: None,
        bitrate: None,
        cover_url: thumbnail_url(track.cover_uri.as_deref()),
        album: track.album.map(|album| album.title),
        restricted: !track.available,
    }
}
