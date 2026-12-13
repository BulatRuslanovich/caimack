// SPDX-License-Identifier: AGPL-3.0-only

use std::sync::{Arc, LazyLock};

use futures_util::{FutureExt, future::BoxFuture};
use regex::Regex;
use reqwest::Url;
use serde_json::Value;
use uuid::Uuid;

use super::{Capabilities, MusicProvider, ProviderContext};
#[cfg(test)]
use crate::integrations::music::transport::json;
use crate::integrations::music::transport::{Transport, duration_ms, network, number, page};
use crate::integrations::music::{Candidate, PlaylistSnapshot, Recording};
use crate::{AppError, AppResult};

const EMBED_LIMIT: usize = 95;
static EMBED_STATE: LazyLock<Option<Regex>> =
    LazyLock::new(|| Regex::new(r#"(?s)<script[^>]+id="__NEXT_DATA__"[^>]*>(.*?)</script>"#).ok());

pub(super) fn register(context: &ProviderContext) -> Arc<dyn MusicProvider> {
    Arc::new(Spotify { transport: context.transport.clone() })
}

struct Spotify {
    transport: Transport,
}

impl MusicProvider for Spotify {
    fn id(&self) -> &'static str {
        "spotify"
    }

    fn name(&self) -> &'static str {
        "Spotify"
    }

    fn capabilities(&self) -> Capabilities {
        Capabilities { playlist: true, ..Default::default() }
    }

    fn parse_link(&self, url: &Url) -> Option<String> {
        if url.host_str() != Some("open.spotify.com") {
            return None;
        }
        let path = url.path().trim_matches('/');
        let path = if path.starts_with("intl-") { path.split_once('/')?.1 } else { path };
        let id = path.strip_prefix("playlist/")?;
        (id.len() == 22 && id.bytes().all(|byte| byte.is_ascii_alphanumeric())).then(|| id.to_owned())
    }

    fn playlist<'a>(&'a self, _user: Uuid, id: &'a str) -> BoxFuture<'a, AppResult<PlaylistSnapshot>> {
        self.read_spotify(id).boxed()
    }
}

impl Spotify {
    async fn read_spotify(&self, id: &str) -> AppResult<PlaylistSnapshot> {
        #[cfg(test)]
        if let Some(endpoint) = self.transport.test_endpoint.get() {
            let url = endpoint.join("spotify").map_err(AppError::internal)?;
            return json(
                self.transport.http.post(url).json(&serde_json::json!({ "id": id })).send().await.map_err(network)?,
            )
            .await;
        }
        let response = self
            .transport
            .http
            .get(format!("https://open.spotify.com/embed/playlist/{id}"))
            .send()
            .await
            .map_err(network)?;
        parse_embed(&page(response).await?)
    }
}

fn parse_embed(html: &str) -> AppResult<PlaylistSnapshot> {
    let state = EMBED_STATE
        .as_ref()
        .and_then(|regex| regex.captures(html))
        .and_then(|capture| capture.get(1))
        .ok_or_else(|| AppError::validation("Spotify did not return embedded tracks."))?;
    let body: Value = serde_json::from_str(state.as_str()).map_err(AppError::internal)?;
    let entity = &body["props"]["pageProps"]["state"]["data"]["entity"];
    let name = entity["title"].as_str().or_else(|| entity["name"].as_str()).unwrap_or("Spotify").to_owned();
    let entries = entity["trackList"]
        .as_array()
        .ok_or_else(|| AppError::validation("Spotify did not return embedded tracks."))?;
    let tracks = entries
        .iter()
        .enumerate()
        .filter_map(|(index, row)| {
            if row["entityType"].as_str().is_some_and(|kind| kind != "track") {
                return None;
            }
            let title = row["title"].as_str()?.to_owned();
            let artist = row["subtitle"].as_str()?.replace('\u{a0}', " ");
            let duration = row.get("duration").or_else(|| row.get("durationMs")).unwrap_or(&Value::Null);
            let id = row["uri"].as_str().map_or_else(|| format!("position:{index}"), str::to_owned);
            let isrc = row["isrc"].as_str().map(str::to_owned);
            Some(spotify_track(id, title, artist, duration_ms(duration), isrc))
        })
        .collect::<Vec<_>>();
    if tracks.is_empty() {
        return Err(AppError::validation("Spotify did not return a readable public playlist."));
    }
    let total = number(&entity["totalCount"])
        .or_else(|| number(&entity["trackCount"]))
        .and_then(|count| usize::try_from(count).ok());
    // Spotify can cap the embed without providing a total. Count filtered rows only once.
    let omitted = total.unwrap_or_default().max(entries.len()) - tracks.len();
    let partial = omitted > 0 || (total.is_none() && entries.len() >= EMBED_LIMIT);
    Ok(PlaylistSnapshot { name, tracks, omitted, partial })
}

fn spotify_track(id: String, title: String, artist: String, duration: i32, isrc: Option<String>) -> Candidate {
    Candidate {
        track: Recording { title, artist, duration, isrc },
        source: "spotify".into(),
        id,
        format: None,
        bitrate: None,
        album: None,
        cover_url: None,
        restricted: false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn playlist(entity: Value) -> AppResult<PlaylistSnapshot> {
        let data = json!({"props":{"pageProps":{"state":{"data":{"entity":entity}}}}});
        parse_embed(&format!(r#"<script id="__NEXT_DATA__">{data}</script>"#))
    }

    #[test]
    fn embedded_tracks_keep_order_ids_and_duration() -> AppResult<()> {
        let track = json!({"title":"First","subtitle":"Artist","duration":185000,"uri":"spotify:track:first"});
        let snapshot = playlist(json!({"title":"Mix","trackList":[track,{"title":"Next","subtitle":"Second"}]}))?;
        assert_eq!(snapshot.name, "Mix");
        assert_eq!(snapshot.tracks[0].track.duration, 185);
        assert_eq!(snapshot.tracks[0].id, "spotify:track:first");
        assert_eq!(snapshot.tracks[1].track.title, "Next");
        assert!(!snapshot.partial);
        assert_eq!(snapshot.omitted, 0);
        Ok(())
    }

    #[test]
    fn incomplete_embeds_count_missing_and_filtered_tracks_once() -> AppResult<()> {
        let rows = json!([{"title":"First","subtitle":"Artist"},{"entityType":"episode"}]);
        let snapshot = playlist(json!({"totalCount":3,"trackList":rows}))?;
        assert_eq!(snapshot.tracks.len(), 1);
        assert_eq!(snapshot.omitted, 2);
        assert!(snapshot.partial);
        assert_eq!(playlist(json!({"trackList":rows}))?.omitted, 1);
        assert!(playlist(json!({"trackList":[]})).is_err());
        assert!(parse_embed("<html></html>").is_err());
        Ok(())
    }

    #[test]
    fn explicit_total_takes_precedence_over_the_embed_limit() -> AppResult<()> {
        let tracks = vec![json!({"title":"Song","subtitle":"Artist"}); EMBED_LIMIT];
        assert!(playlist(json!({"trackList": tracks}))?.partial);
        assert!(!playlist(json!({"trackList": tracks, "trackCount": EMBED_LIMIT}))?.partial);
        Ok(())
    }

    #[tokio::test]
    #[ignore = "fetches a public playlist from Spotify"]
    async fn live_public_playlist_uses_the_native_reader() -> AppResult<()> {
        let source = Spotify { transport: Transport::new("yt-dlp".into())? };
        let snapshot = source.read_spotify("37i9dQZEVXbMwmF30ppw50").await?;
        assert!(!snapshot.tracks.is_empty());
        assert!(!snapshot.partial);
        assert!(snapshot.tracks.iter().all(|track| track.track.duration > 0));
        Ok(())
    }
}
