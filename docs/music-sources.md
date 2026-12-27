# Bring in a playlist

An administrator can paste a playlist link into web search. Caimack looks for tracks you already have, finds missing recordings and creates a private playlist in the original order.

## Connect a source

1. Open **Settings → Music sources**. On this device you can enable external search and playlist links independently.
2. Choose providers. Save a token for Yandex Music. For VK Music, [install the browser extension](../extensions/vk-music/README.md) and keep a signed-in VK Music tab open.
3. In **Search**, open **Sources** to change the selection for just this search. Search for a song to see available versions grouped by recording.

## Read the playlist

1. Paste a VK Music, Yandex Music or public Spotify playlist link into the same search field.
2. Choose **Read playlist**. Check the preview and the number of unavailable tracks.
3. Select **Add to library**. The server saves your progress once the import starts.

Each administrator can keep one preview for up to 15 minutes. Reading another playlist replaces it.

## Resume an import

After restarting the browser, open **Settings → Music sources** or run an external search to reconnect VK for unfinished imports.

Expand the status next to the playlist link or an individual track. **Retry unfinished tracks** processes missing tracks, failed items and tracks awaiting a manual match. It keeps completed tracks and the existing private playlist. To pick a specific recording, select **Choose track manually**.

## Import history

The server checks import history hourly and removes up to 40 successful or cancelled jobs older than 30 days per pass. It retains partial imports, errors, pending matches and upgrade offers unless you cancel the job. Cleaning up history leaves library files and playlists intact.

## Missing tracks on Spotify

Caimack reads the public embedded playlist and gets audio from your selected sources. Spotify may return only part of the list. Review any partial playlist warning before importing. If the preview is empty, try a smaller public playlist.

## Search works but downloads fail

The server image includes FFmpeg and yt-dlp for YouTube and SoundCloud. A local backend looks for yt-dlp on `PATH` and next to the server executable. Set `MUSIC_EXTRACTOR` for a custom path. SoundCloud can search without yt-dlp but needs it for audio downloads.

To add a new provider to Caimack, see [music integration modules](development.md#music-integration-modules).
