# Caimack documentation

Choose a guide based on what you want to do. New to Caimack? Start with the
[README](../README.md#quick-start) to deploy the server and sign in.
See the [Caimack website](https://bulatruslanovich.github.io/caimack/) for a tour
of the app.

## Listen on your devices

| Guide | What you'll find |
| --- | --- |
| [App settings](settings.md) | Which preferences follow your account, what stays on each device and how offline changes work. |
| [Android downloads](android-downloads.md) | Download specific tracks, albums, or playlists and browse them offline. |
| [Android library synchronization](android-library-sync.md) | Get your entire music library onto your phone over your home network. |
| [Local HTTP on Android](android-local-http.md) | Connect to a configured HTTP endpoint on your local network. |
| [Windows and Linux desktop apps](desktop.md) | Connect, download music, synchronize a folder, and keep playback running in the tray. |
| [Listening stats](listening-stats.md) | Read weekly rankings, listening time, and monthly recaps. |

## Run a server

| Guide | What you'll find |
| --- | --- |
| [Server manager](server-manager.md) | Installation, upgrades, backup locations, and owner password recovery. |
| [Optional recommendations module](mert.md) | Enable MERT on NVIDIA or AMD and diagnose the worker. |
| [Configuration](configuration.md) | Environment variables, defaults and Compose overrides. |
| [Operations](operations.md) | Back up, restore and diagnose a server. |
| [Database migrations](../db/README.md) | Apply the schema, upgrade older deployments, and run database tests. |

## Music library

| Guide | What you'll find |
| --- | --- |
| [Audiobooks](audiobooks.md) | Add books, choose artwork, and sync listening progress. |
| [Lyrics lookup and synchronization](lyrics.md) | Understand lyric matching, karaoke timing, and provider settings. |
| [Music files and metadata](library-files.md) | Rename music and write artwork or lyrics to disk. |
| [Library map](library-map.md) | Explore sound similarity and understand why points appear or move. |

### Import from music services

Use **Settings → Music sources** to set up providers and independently enable
external search and import from links on this device. Use **Sources** in Search
to change the selection for the current search. Save a token to connect Yandex Music.
For VK, follow the [browser extension setup](../extensions/vk-music/README.md)
and keep a signed-in VK Music tab open.

Administrators can search for a song or paste a VK Music, Yandex Music or
public Spotify playlist link into the same search field. A song result groups
available versions by recording. For a link, select **Read playlist** to see
the preview, then **Add to library**. Caimack reuses matching library tracks
and creates a private playlist in source order. For Spotify it obtains audio
from the selected sources. Expand the status beside the track or playlist
link to retry missing tracks or choose a match manually.

Spotify imports use the public embedded playlist. Spotify can limit the
number of tracks it returns. Review the partial playlist warning and
unavailable count before importing. If no tracks can be read, try a
smaller public playlist.

Each administrator can keep one preview for up to 15 minutes. Reading
another playlist replaces it. Once an import starts, the server saves its
progress. Retry processes missing tracks, failed items and tracks awaiting
a manual match. It keeps completed tracks and the existing private playlist.
After restarting the browser, open **Settings → Music sources** or run an
external search to reconnect VK for unfinished imports.

The server checks import history hourly and removes up to 40 successful
or cancelled jobs older than 30 days per pass. It retains partial imports,
errors, pending matches and upgrade offers unless you cancel the job.
Cleaning up history leaves library files and playlists intact.

The backend image includes FFmpeg and yt-dlp for YouTube and SoundCloud.
A local backend looks for yt-dlp on PATH and next to the server executable.
Set `MUSIC_EXTRACTOR` for a custom path. SoundCloud search also works
without yt-dlp. Audio downloads need it.

See [adding a music provider](development.md#music-integration-modules) for
the source layout and registration contract.

## Develop and release

| Guide | What you'll find |
| --- | --- |
| [Contributing](../CONTRIBUTING.md) | What to include in a pull request and how contributions are licensed. |
| [Development](development.md) | Run the app locally, find the relevant source directory, and run checks. |
| [Architecture](architecture.md) and [API conventions](api.md) | Follow media, account and client data through the system. |
| [Releases](releases.md) | Bump versions, create a tag, and publish Docker images and app packages. |
| [Android release automation](android-release.md) | Configure signing and update checks, publish the APK, and retry a release. |
