# Android library synchronization

Keep a copy of every original recording on your phone. The Android app
stores the catalog and music in its private storage and picks up new tracks
on the next approved connection. For just a few albums, try
[individual downloads](android-downloads.md).

Check free space before you start. With the default network setting,
you can leave full sync on when you leave home. Transfers resume when
you return to a qualifying local network.

## Start or pause synchronization

1. Sign in at the address you want to keep using for playback and sync.
   Open **Settings → Downloads** and choose **Sync network**.
2. Keep **Local network only** for an unmetered home Wi-Fi or Ethernet
   connection. To use the same HTTPS address away from home, choose
   **Local network and internet (HTTPS)**.
3. Enable **Full library synchronization**. When the first internet transfer
   needs originals, review the number of missing tracks, estimated remaining
   audio bytes and free space. Allow additional room for the catalog,
   artwork and temporary files. **Download originals** starts the transfer.
   Cancelling preserves the previous library and pauses synchronization.
4. Use **Pause** in the notification or settings to stop. The pause survives
   a restart. Choose **Resume** to continue. Completed tracks remain under
   **Library → Downloads**.

Full sync controls music downloads even while paused, waiting for a network
or sending actions only. The favorites download button is hidden and automatic
download settings stay visible but disabled. Switching full sync off restores
the previous favorites limit and schedule. It keeps downloads, including
originals you subsequently pin with **Download all**. When full sync starts
again, it verifies the owner, version, length and SHA-256 of reusable originals.
A compressed HLS copy remains playable while its original downloads.

Android schedules checks about every 15 minutes, with additional attempts on
network changes and after offline activity. Charging is optional. Doze and
device battery restrictions may delay background jobs.

## Choose a network

**Local network only** is the default, including after an upgrade. It binds
requests and DNS to Wi-Fi or Ethernet and rejects public, loopback and
multicast results. All DNS answers for the host must be local. For a home
server, local DNS can map the existing hostname to its LAN address. See also
[local HTTP setup](android-local-http.md) if your server uses HTTP.

**Local network and internet (HTTPS)** uses the system route, including VPNs.
A public address works on home Wi-Fi without a router DNS override. Upgrade
the server and apply its database migrations before using this option. Use
the final HTTPS address with a trusted certificate for that hostname. The
client refuses redirects. Changing the network option keeps your account and
library binding. Changing the actual server URL requires a separate binding.
Android 17 requires local network permission for local destinations. Public
HTTPS remains available if you decline that permission.

**Mobile and metered networks** covers cellular, metered Wi-Fi and VPNs whose
underlying path cannot be classified as unmetered Wi-Fi or Ethernet.

| Choice | Behavior |
| --- | --- |
| Blocked | Wait for an allowed connection. This is the default. |
| Actions and history only | When there are queued changes, verify the owner and send them. With an empty queue the app makes no sync requests. |
| Full library synchronization | Allow all transfers, including original audio and interrupted downloads. Review the data-use warning before allowing this. |

Roaming is blocked separately by default. Allowing roaming keeps the selected
mobile transfer level. The same rules apply to manual and background runs.
If the active path becomes ineligible, the app cancels ongoing requests and
keeps partial files for the next allowed connection.

## Check progress and recover files

**Last checked** records a successful check. **Last complete update** advances
after all required files and metadata are ready. The app shows queued actions
and unfinished files separately. **Sync now** checks server revisions and
recovers missing files using the accepted manifest. **Check and repair**
also fetches a fresh snapshot and verifies audio checksums. Existing verified
audio is reused. After a temporary failure the app backs off and respects the
server’s retry interval. Sign in again if the session has expired.

An unchanged library needs just one status request. Changes to likes, listening
history, playlists or mixes can be applied separately from audio, lyrics,
waveforms and vectors. A catalog change or an upgrade from an unversioned
library requires a snapshot.

## Files and playback

Full sync downloads the original audio into the same private Media3 cache used by
individual downloads. The app retains covers, artist images, playlist artwork,
lyrics, waveforms, metadata and server-prepared mixes in private storage.
Gallery apps cannot index these files. The catalog retains the lyrics API's
word intervals and provider attribution, as well as the playlist membership and
ordering needed for offline playback.

When requested, Android stores vectors as opaque data in an atomic file using a
fixed-size buffer. Catalog JSON is read and written through streams. Lyrics and
waveforms are decoded per track when needed.

While synchronization is active, **Library → Downloads** lists each downloaded
track once and shows progress. Track and collection download
controls are available in individual-download mode.

Full sync can reuse an individual original after checking its version, size,
cache coverage and checksum. A compressed download stays playable while the
original downloads. Media3 resumes interrupted transfers and skips cached versions.
A replacement becomes the playback source after its SHA-256 checksum is verified.
The versioned audio endpoint checks the requested file version before serving bytes.
Server deletions remove copies managed by sync after the app accepts a complete
manifest. Account and server checks bind offline data and pending edits to their
owner.

Sync downloads music into private app storage. Files exported to a separate
folder by older releases remain on disk and are no longer used for playback.

## Recommendations and changes made offline

### Radio and mixes

With recommendations enabled, the server prepares daily, new, and top mixes
and a general radio station of up to 100 distinct eligible tracks. The latest
daily mix replaces the previous one. Offline general radio starts with playable
tracks from the saved station and fills remaining slots from local downloads
in random order, up to 100 tracks total. It skips duplicates and excluded
tracks, works with an empty station and stops when the queue ends.
Track-seeded radio and the library map are not part of this offline feature.

### Activity and playlist edits

The app records listening, skips, likes, taste rules, library changes, and
ordinary playlist edits before confirming them in the interface. On reconnect,
it sends them to the same server and account. The server commits each change
with its receipt so a retry does not duplicate history or recreate a playlist.
The original timestamps are preserved.

Playlist additions and removals affect only those tracks. Reordering retains
concurrent additions and does not resurrect removed tracks. Metadata updates
contain only locally edited fields. For simultaneous edits to
the same field or favorite state, the last action accepted by the server wins.
The server rejects edits to deleted playlists. The client retains them in its
local rejection journal and continues syncing valid actions.
Confirmed actions remain visible locally until a subsequent server state or snapshot
includes them, including across a crash between acknowledgement and refresh.

### Saved library and folders

Library folders and saved collections also sync. Saving an album or artist
does not download its audio. Removing a saved playlist deletes the shortcut.
Deleting a folder moves its direct contents to its parent. Folder changes
use client-generated IDs and the server rejects cross-account moves and
cycles.

## Protocol and verification

See [sync contracts](api.md#synchronization-and-compatibility) for
authentication, versioned media and offline action receipts.

The first snapshot computes encoded-audio hashes for uncached sources. Later
snapshots reuse them. The metadata exporter advances cache source hashes without
rehashing unchanged audio. Recommendation preparation does not count as a radio
impression. Uploaded events invalidate the server's cached listener profile.
An imported file whose extension does not match a supported MP3/FLAC container
is copied as opaque original bytes. Changes to such a file require a complete
download because its metadata cannot safely be separated from the audio.

Server integration tests cover concurrent retries, timestamps, account/server
binding, rejected actions, merged playlist changes and separate audio/tag
versions. Android unit tests cover offline catalog contracts and network address
restrictions.

Use the [local sync fixture](../scripts/offline/README.md) to test HTTPS,
network restrictions and interrupted downloads on Android and Desktop.

### Fixture-based device checks

`SnapshotJsonDeviceTest` generates a catalog of 2,500 tracks with 400,000 timed
lyric lines and 600,000 waveform peaks. It checks retained heap usage below
96 MiB, unchanged JSON export, offline detail reads and restoration from the
private snapshot. `SyncStreamingDeviceTest` verifies atomic private storage of
vectors larger than 100 MiB and retries interrupted transfers.
`LibrarySyncDeviceTest` exercises Media3 range requests, unchanged versions,
replacements and deletion, metadata restoration, and playback after the test
server shuts down. Run the tests on Android 13 or later with a local Wi-Fi or
Ethernet connection. Gradle installs an isolated test app.

```sh
cd android
./gradlew :app:connectedDebugAndroidTest -PcaimackIsolatedUiTests=true \
  '-Pandroid.testInstrumentationRunnerArguments.class=app.caimack.sync.SnapshotJsonDeviceTest,app.caimack.sync.SyncStreamingDeviceTest,app.caimack.sync.LibrarySyncDeviceTest'
```

### Check against a real server

`OfflineAccountDeviceTest` requires a signed-in account in the isolated test
app, active sync, and at least two synchronized tracks.
The full isolated suite skips this check when signed out. Running the class
directly requires the fixture and fails if the account is missing.
Install the isolated app from `android/` with
`./gradlew :app:installDebug -PcaimackIsolatedUiTests=true`, then sign in and
prepare the library before running the test.

The test turns off Wi-Fi and simulates battery power, browses the catalog,
plays offline radio, and creates, reorders, then deletes a temporary playlist.
After reconnecting, it verifies that queued edits reached the server. It
restores Wi-Fi, battery reporting, and player settings. Playback appears as
ordinary listening activity in the account, so use a test account.

```sh
./gradlew :app:connectedDebugAndroidTest -PcaimackIsolatedUiTests=true \
  '-Pandroid.testInstrumentationRunnerArguments.class=app.caimack.sync.OfflineAccountDeviceTest'
```
