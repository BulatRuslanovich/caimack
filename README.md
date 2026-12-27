<p align="center">
  <img src="frontend/public/logo.svg" alt="Caimack logo" width="80">
</p>

# Caimack

Caimack streams your own music collection from a self-hosted server. Mount an
existing MP3 or FLAC library, browse it by artist or album, and give each listener
an account with their own playlists, favourites and history.

<img width="1873" height="1079" alt="image" src="https://github.com/user-attachments/assets/8486bc39-1663-4fa1-8c2c-5a7ea7bd3e81" />


- Play albums gaplessly, seek on the waveform and follow synchronized lyrics
  when available.
- Use the web app, [Android app](docs/android-downloads.md) (Android 13+, ARM64),
  or [desktop app](docs/desktop.md) (Windows and Linux). The native Android and
  Electron clients support downloads and offline library synchronization.
- Keep audiobook progress across devices and control another signed-in player
  from the web or Android.
- Optionally analyse your library with [MERT](docs/mert.md) to seed radio from
  similar-sounding tracks, build personal mixes and browse a map of audio
  similarities. The standard deployment needs no GPU.

[Player](docs/screenshots/landing/player.webp) ·
[Album](docs/screenshots/landing/album.webp) ·
[Mobile web player](docs/screenshots/landing/mobile-player.webp) ·
[Android player](docs/screenshots/landing/android-player.webp) ·
[Client downloads](https://github.com/BulatRuslanovich/caimack/releases) ·
[Website](https://bulatruslanovich.github.io/caimack/)

## Quick start

Use a Linux x86-64 Docker host with Bash and Docker Compose. Point a hostname
at the host and make TCP ports 80 and 443 reachable for Caddy HTTPS.

```bash
git clone https://github.com/BulatRuslanovich/caimack.git
cd caimack
./caimack.sh
```

Enter the hostname, music directory and owner username when prompted. Open the
HTTPS address and sign in with the credentials shown by the installer. The
server scans the mounted library on startup. To add listeners, create an invite
under **Users**.

See [server setup](docs/server-manager.md) for a pinned install, manual Compose,
updates and backups. The guides cover the library, apps and server diagnostics
in [English](docs/README.md) and [Russian](docs/ru/README.md).
Start with [development](docs/development.md)
and [contributing](CONTRIBUTING.md) to work on the code.

Caimack is licensed under [AGPL-3.0-only](LICENSE). The optional MERT weights
have [separate terms](docs/mert.md#weights-and-gpu-setup).
