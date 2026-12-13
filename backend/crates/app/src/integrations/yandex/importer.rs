// SPDX-License-Identifier: AGPL-3.0-only

use std::path::PathBuf;

use media::formats;
use media::tags::AudioTags;

use super::client::{FileInfo, YandexClient, YandexTrack};
use crate::integrations::music::audio::{Audio, Scratch};
use crate::{AppError, AppResult};

const LOSSLESS_CODECS: [&str; 2] = ["flac-mp4", "mp3"];
const LOSSY_CODECS: [&str; 1] = ["mp3"];

pub fn artist(track: &YandexTrack) -> String {
    if track.artists.is_empty() { "Unknown Artist".to_owned() } else { track.artists.join(", ") }
}

pub(crate) async fn prepare(yandex: &YandexClient, token: &str, track: &YandexTrack) -> AppResult<Audio> {
    let file = resolve_file(yandex, token, &track.id).await?;
    prepare_file(yandex, token, track, file).await
}

async fn resolve_file(yandex: &YandexClient, token: &str, id: &str) -> AppResult<FileInfo> {
    Ok(match yandex.file_info(token, id, "lossless", &LOSSLESS_CODECS).await? {
        Some(file) => file,
        None => yandex
            .file_info(token, id, "hq", &LOSSY_CODECS)
            .await?
            .ok_or_else(|| AppError::validation("Yandex Music did not give a download link for this track."))?,
    })
}

async fn prepare_file(yandex: &YandexClient, token: &str, track: &YandexTrack, file: FileInfo) -> AppResult<Audio> {
    let lossless = matches!(file.codec.as_str(), "flac-mp4" | "flac");

    if !lossless && file.codec != "mp3" {
        return Err(
            AppError::validation("Yandex Music offered only {0}, which Caimack does not store.").arg(&file.codec)
        );
    }

    let format = if lossless { formats::FLAC } else { formats::MP3 };
    let scratch = Scratch::new().await?;
    let downloaded = scratch.file("source");
    let audio = scratch.file(&format!("track{}", format.extension));

    yandex.download(&file.url, &downloaded).await?;
    if file.codec == "flac-mp4" {
        if !media::ffmpeg::remux_flac(&downloaded, &audio).await? {
            return Err(AppError::validation("The FLAC stream could not be unpacked."));
        }
    } else {
        tokio::fs::rename(&downloaded, &audio).await.map_err(AppError::internal)?;
    }

    let album = track.album.as_ref();
    let (cover, lyrics) = tokio::join!(
        yandex.cover(album.and_then(|a| a.cover_uri.as_deref()).or(track.cover_uri.as_deref())),
        yandex.lyrics(token, &track.id),
    );
    let tags = AudioTags {
        title: track.title.clone(),
        artists: track.artists.clone(),
        album_artists: album
            .map(|a| a.artists.clone())
            .filter(|a| !a.is_empty())
            .unwrap_or_else(|| track.artists.clone()),
        album: album.map(|a| a.title.clone()),
        genre: album.and_then(|a| a.genre.clone()),
        year: album.and_then(|a| a.year),
        track_number: album.and_then(|a| a.track_number),
        disc_number: album.and_then(|a| a.disc_number),
        cover,
        lyrics,
    };
    write_tags(audio.clone(), tags).await?;
    Ok(Audio { path: audio, format, original_bitrate: None, album: None, cover: None, _scratch: scratch })
}

async fn write_tags(path: PathBuf, tags: AudioTags) -> AppResult<()> {
    tokio::task::spawn_blocking(move || media::tags::write(&path, &tags))
        .await
        .map_err(AppError::internal)?
        .map_err(AppError::Internal)
}
