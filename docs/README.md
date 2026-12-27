# From a folder to your first track

Have a folder of MP3s or FLACs? Connect it to Caimack and press play in your browser. You’ll need a Linux x86-64 server with Bash, Git, Docker and Docker Compose. The player runs without a GPU.

1. **Point a domain at your server.** Allow incoming TCP connections on ports 80 and 443 so Caddy can set up HTTPS.
2. **Run the installer** in a terminal on the server.

        git clone https://github.com/BulatRuslanovich/caimack.git
        cd caimack
        ./caimack.sh

3. **Connect your music.** Enter the domain without `https://`, the full path to your folder (for example `/srv/music`) and an admin username. Caimack mounts the folder read-only by default.
4. **Play a track.** Open the HTTPS address printed by the installer. Sign in with the credentials it shows, open an album and press play.

![The web player with the library open and a track playing](screenshots/landing/moonlight/home-en.webp)

## If the library is empty

The first scan starts automatically. Check that the folder contains music and that the server can read it. As an administrator, open **Upload** to start a new scan or upload a file. If you see an error, [check the server logs](operations.md).

To listen together, open **Users → Invite a user**. Copy the invitation before closing it. The link appears once and lasts seven days. Each listener gets their own playlists, favourites and history.

## Listen on your devices

- [Take an album offline](offline.md) or [sync the whole library on Android](android-library-sync.md).
- [Install the Windows or Linux app](desktop.md) to play music from the tray.
- [Choose which settings follow you](settings.md) and [see your most played tracks](listening-stats.md).

## Music library

- [Explore the map](library-map.md) and start a radio station from one track.
- [Add an audiobook](audiobooks.md) and pick it up on another device.
- [Find synced lyrics](lyrics.md) or [write artwork and tags to your files](library-files.md).

### Import from music services

[Connect a music source and import a playlist](music-sources.md) or [set up the VK Music extension](../extensions/vk-music/README.md). If an import stops, [retry unfinished tracks](music-sources.md#resume-an-import) without creating another playlist.

## Run a server

[Install a specific release](server-manager.md), [configure Compose](configuration.md), [turn on recommendations](mert.md) or [make a backup](operations.md). For schema changes, see [database migrations](../db/README.md).

## Develop and release

Start with [local setup and tests](development.md), [architecture](architecture.md), [client API conventions](api.md) and [contributing](../CONTRIBUTING.md). Maintainers can follow the [release guide](releases.md) and [Android signing instructions](android-release.md).
