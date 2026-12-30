# Android downloads

Pick a track, album or playlist and keep it available when your phone loses
signal. Install the [Android app](https://github.com/BulatRuslanovich/caimack/releases)
on Android 13 or later (ARM64). To copy every original recording, use
[full library synchronization](android-library-sync.md).

If the download controls are missing, check **Settings → Downloads**.
Full sync manages downloads even while paused. Turn it off to select individual
tracks again. Completed downloads stay on your phone.

## Save music for offline listening

| What to download | Where to find the control |
| --- | --- |
| All favorites | Open **Library → Favorites** and tap **Download all** next to Play. |
| A track | Open its **⋮** menu and choose **Download**. |
| An album or playlist | Use the download button next to the playback controls. |
| Audiobooks | Download each book from [its own menu](audiobooks.md#listen-and-download). |

<p align="center">
  <img src="screenshots/landing/android-daily-mix.webp" width="280" alt="Android playlist screen with the download button beside playback controls">
</p>

Use the individual controls when full library sync is inactive. Tap the download
icon beside your profile on **Home**, or open **Library → Downloads**, to see
progress, storage usage and available audio. A track's menu
offers **Cancel download** while queued or running, **Retry download** after
a failure, and **Remove download** once complete. Removing a download leaves
the original server file in place.

For an album or playlist, tap the progress indicator to cancel unfinished
downloads. Tracks already on your phone stay available. Once the collection
is complete, removing its local copies requires confirmation.

Configured automatic downloads still run. Opening a page does not download its
audio. A download also leaves your list of saved albums, artists, and playlists
as it was.

## Favorites and automatic downloads

**Download all** reads every page of your likes, including tracks beyond the
visible list. It keeps existing copies without downloading them twice. Tap
the progress indicator to cancel this operation. Completed files and earlier
requests stay in place. Retry a failed download to check the list again.
Removing a like does not remove a manual download. To remove an individual
copy, use its track menu or Downloads.

In **Settings → Downloads**, enable automatic downloads and choose **Favorites
download limit**. The default is 100. Choose 50, 100, 200, 500, 1,000 or All.
The next successful background run keeps the newest likes plus the entire
Daily Mix. Android schedules a check every six hours while charging on an
unmetered connection. Lowering the limit only removes obsolete automatic
copies. Manual copies and originals from full sync stay available.

Full library sync takes over while enabled, even when paused. Disabling it
restores the saved automatic settings and schedule. The restored job first
becomes eligible in the last hour of its six-hour interval. Switching modes
does not start a batch download.

## Browse and play offline

- In **Library**, select **Downloaded** to see music available on your phone.
  A partially downloaded album shows how many tracks are ready. When you
  open it through this filter, the queue includes only those tracks, even
  while online. Autoplay stays off for this queue.
- Saved albums, artists, playlists, and folders keep their structure after a
  restart. The app keeps metadata from pages opened online, separately for each
  server and account. Open an older playlist online once to retain its track
  list and order.
- Tracks without a completed offline copy are dimmed. When you start a collection
  offline, the queue contains its downloaded tracks in the same order.
- A track download includes enough metadata to browse its album and credited
  artists. Other pages need a connection the first time you open them.
- **Library → Downloads** includes audio from full library synchronization in
  the storage total. Turning sync off leaves completed copies playable and
  removable from Downloads.
- The player, offline catalog and media browser use one completed copy per track.
  A completed synchronized original takes priority. A queued or failed manual
  download leaves a completed automatic copy playable.

With a saved account, the app opens while it validates the session. If the
server is unreachable, downloaded music remains available. A rejected session
requires sign-in. A validation response that arrives after logout or expiry
cannot restore the old session.

## Artwork and lyrics

Artwork for albums and credited artists is stored alongside download metadata,
separate from the evictable image cache. Missing images are retried on app
startup, resume, and reconnection. Image failures leave audio downloads usable.
Existing images are periodically revalidated, and editing artwork requests an
immediate refresh. If the server is unavailable, the app keeps the last copy.
The app can import images from the older flat cache on first access.

The app fetches lyrics automatically and keeps text, line and word timing,
and provider credits. It checks incomplete results every 15 seconds, up to
five times per refresh, and upgrades older downloads on startup, resume, or
reconnection without downloading the audio again. Failed requests keep the
saved text, and manual lyrics are preserved. When a source has only line
timing, the app highlights lines. See [how Caimack finds lyrics](lyrics.md).

## Sync your listening activity

The app queues listening, skips, likes, unlikes, and new recommendation rules
for the signed-in account, including actions from downloaded playlists. The
queue survives restarts. When the app reaches an updated server, it sends these
actions with the same receipts used by full library sync. The server then
updates the recommendation profile. The lightweight identity endpoint requires
an updated server.

Editing the catalog and personal folders in individual-download mode requires
the server. Audio, metadata, and artwork stay in the app's private storage.
Use the [desktop client](desktop.md#library-synchronization) to export a
synchronized music library to a regular folder.
