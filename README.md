<h1 align="center">
  <img src="docs/assets/readme/cover.svg" width="100%" alt="Caimack">
</h1>

<p align="center">
  <strong>Self-hosted music server</strong><br>
  Web · Android · Windows · Linux
</p>

<p align="center">
  <a href="https://bulatruslanovich.github.io/caimack/en/"><img src="docs/assets/readme/website.svg" alt="Website"></a>
  <a href="https://github.com/BulatRuslanovich/caimack/releases"><img src="docs/assets/readme/releases.svg" alt="Releases"></a>
  <a href="docs/README.md"><img src="docs/assets/readme/docs-en.svg" alt="Documentation in English"></a>
  <a href="docs/ru/README.md"><img src="docs/assets/readme/docs-ru.svg" alt="Документация на русском"></a>
</p>

<p align="center">
  <a href="docs/screenshots/readme/player.webp"><img src="docs/screenshots/readme/player.webp" width="76%" alt="Beethoven’s Moonlight Sonata in the desktop web player"></a>
  <a href="docs/screenshots/readme/mobile.webp"><img src="docs/screenshots/readme/mobile.webp" width="22%" alt="Satie’s Gymnopédie No. 1 in the mobile web player"></a>
</p>

## <img src="docs/assets/readme/terminal.svg" width="24" alt=""> Quick start

You'll need a Linux x86-64 server with Bash, Git, Docker and Docker Compose.
Point a domain at the server and open TCP ports 80 and 443 for Caddy to set up HTTPS.

```bash
git clone https://github.com/BulatRuslanovich/caimack.git
cd caimack
./caimack.sh
```

Enter your domain without `https://`, the full path to your music folder
and an admin username. Caimack mounts the folder **read-only by default**
and scans it for MP3 and FLAC files on startup.

Use the HTTPS address and credentials printed by the installer to sign in.
To share the library, open **Users → Invite a user**. Each listener has
separate playlists, favourites and listening history.

[Manual setup](docs/server-manager.md#configure-compose-by-hand) ·
[Updates](docs/server-manager.md#updates-and-lifecycle) ·
[Backup and recovery](docs/operations.md)

## <img src="docs/assets/readme/wave.svg" width="24" alt=""> Playback

- **Web** — play albums gaplessly, seek on the waveform, adjust the equalizer
  and follow [synced lyrics](docs/lyrics.md).
- **[Android](docs/android-downloads.md)** (13+, ARM64) — download tracks and
  playlists or [sync the entire library](docs/android-library-sync.md).
- **[Windows and Linux](docs/desktop.md)** — play from the system tray or
  [sync your collection to a local folder](docs/desktop.md#library-synchronization).

The web and Android apps can control playback on another device signed in
to the same account. [Audiobooks](docs/audiobooks.md) sync your place in
each book separately from the music queue.

## <img src="docs/assets/readme/constellation.svg" width="24" alt=""> Library map

Each star on the [map](docs/library-map.md) represents a track in your library.
Tracks that sound similar appear close together. Select a star and choose
**Radio** to play similar tracks from your collection.

![The web app’s 3D library map with tracks grouped by sound](docs/screenshots/readme/map.webp)

The map, radio and personal mixes require [MERT](docs/mert.md) and a
supported NVIDIA or AMD GPU. The default installation runs without a GPU.

## <img src="docs/assets/readme/code.svg" width="24" alt=""> Development

[Local setup and tests](docs/development.md) · [Architecture](docs/architecture.md) ·
[Contributing](CONTRIBUTING.md)

Caimack is licensed under [AGPL-3.0-only](LICENSE). The optional MERT weights
have [separate terms](docs/mert.md#weights-and-gpu-setup).
