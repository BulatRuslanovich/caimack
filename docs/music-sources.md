# Bring in a playlist

An administrator can paste a playlist link into web search. Caimack looks for tracks you already have, finds missing recordings and creates a private playlist in the original order.

## Connect a source

1. Open **Settings → Music sources**. On this device you can enable external search and playlist links independently.
2. Choose providers. Save a token for Yandex Music. For VK Music, [install the browser extension](../extensions/vk-music/README.md) and keep a signed-in VK Music tab open.
3. In **Search**, open **Sources** to change the selection for just this search. Search for a song to see available versions grouped by recording.

## Read the playlist

1. Paste a VK Music, Yandex Music or public Spotify playlist link into the same search field.
2. Choose **Read playlist**. Check the preview and the number of unavailable tracks.
3. Select **Add to library**. Expand the status next to the link to retry missing tracks or choose a match manually. You can also expand the status of an individual track.

## Missing tracks on Spotify

Caimack reads the public embedded playlist and gets audio from your selected sources. Spotify may return only part of the list. Review any partial playlist warning before importing. If the preview is empty, try a smaller public playlist.

## Search works but downloads fail

The server image includes FFmpeg and yt-dlp for YouTube and SoundCloud. A local backend looks for yt-dlp on `PATH` and next to the server executable. Set `MUSIC_EXTRACTOR` for a custom path. SoundCloud can search without yt-dlp but needs it for audio downloads.

To add a new provider to Caimack, see [music integration modules](development.md#music-integration-modules).
