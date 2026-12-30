# Architecture

Caddy serves the Next.js and TypeScript web app and routes API calls to the Rust server on the
same origin. Android talks to the same API. Electron packages the web client
and adds local storage, synchronization and tray integration. PostgreSQL owns
catalog and account state. The API reads and writes media on mounted volumes
and sends PCM windows to the optional MERT service for embeddings.

![Requests pass through Caddy to the website and API. The API and its workers share database and media access. Only the optional audio analysis path uses MERT.](diagrams/architecture.svg)

## Follow a playback request

1. Caddy sends a browser page request to Next.js and routes media requests from
   all clients to the Rust API.
2. The API checks the session and looks up the current track in PostgreSQL.
3. The player can read ranges of the original file or ask for an [HLS stream](api.md#audio-and-uploads).
   It can play while the optional audio analysis service is asleep.

## Backend boundaries

The [Rust workspace](../backend/Cargo.toml) has four crates. `api` assembles
Axum routes, authentication middleware and worker lifecycles. `app` owns the
catalog, SQLx queries, filesystem coordination, account services and jobs.
`media` holds audio and image processing primitives. `reco` implements
recommendation algorithms over in-memory data. The separate `migrate`
command manages PostgreSQL changes. Serving requests verifies the installed
schema before bootstrapping the owner.

JWT access tokens are paired with persisted sessions and rotating refresh
tokens. Admin routes handle uploads, library changes and user administration.
Client Connect maintains live device state for an account in the backend
process. Listening progress, saved items and offline action receipts live in
PostgreSQL. See [API conventions](api.md) for the corresponding client contracts.

The [background scheduler](../backend/crates/app/src/background.rs) waits
for each periodic job to finish before starting its next delay. Cancellation
interrupts the wait. The audiobook scanner also reacts to changes in the
[experiment setting](audiobooks.md) shared with the API.

Android builds one [catalog index](../android/app/src/main/kotlin/app/caimack/sync/CatalogView.kt)
per account snapshot and set of pending edits. Browsing and queue lookups
reuse it. Completing a download updates local availability independently.

## Playback ownership

The device producing audio owns live playback. A controller sends commands
to that device and displays its latest Connect report.

| State | Web and Desktop | Android |
| --- | --- | --- |
| Queue, current entry, shuffle and repeat | `useQueueState` in `PlayerContext` | `QueuePlayback` and the Media3 timeline in `PlaybackService` |
| Position, duration and buffering | `usePlaybackProgress` follows the active audio element | ExoPlayer reports through `PlayerConnection` |
| Volume and mute | Player preferences and the local audio engine | System music volume and mute |
| Source, quality and transitions | `usePlaybackEngine` selects the local file or stream and controls both audio elements | `PlaybackService` resolves downloads and streams and manages preload and normalization |
| Resume after restart | IndexedDB player snapshot | `SavedQueue` and `QueueProgress` |

Restoration starts paused. A transfer carries queue order, index, position
and play intent. The destination resolves its own sources. Remote controls
estimate position between reports only while connected, playing and free
of buffering. Android notifications, Bluetooth and Android Auto control
the selected output through the same Media3 session.

The backend keeps one in-memory playback registry per process. Each account
has a session holder, live connections and a shared Connect snapshot.
The holder takes priority when devices report concurrently. Disconnecting
the output invalidates its live queue and outstanding commands. Listening
history is recorded separately.

## Background activity

Web and Desktop refresh stale library data on return and invalidate affected
queries after edits. Recording a play also invalidates listening statistics.
Visible library and statistics screens check for changes from other devices
every two minutes. Missing waveforms and incomplete lyrics get up to three
automatic retries at 15-second intervals. Revisiting stale data can fetch it again.

Clients check the server version on return, when the Connect server epoch
changes and every two minutes in the foreground. Connect uses server-sent
events and a separate 10-second heartbeat. Desktop skips its connectivity
probe for 30 seconds after a server response. A connection failure makes
the next check eligible immediately.

Android schedules offline sync through `JobScheduler`. Music progress and
local checkpoints follow playback independently of Connect. A paused
audiobook checks for progress from other devices every eight seconds online
or 30 seconds offline. Disabling audiobooks cancels the Connect subscription
to book progress.

## Content lifecycle

1. A startup, periodic or manual scan discovers supported files under
   `STORAGE_ROOT/library`. Admin uploads instead write under
   `STORAGE_ROOT/music`. Both populate the same catalog from tags and file
   identity. Existing source audio remains in place. Audiobooks have a
   separate scan and progress model.
2. Background work extracts waveform and cue, tempo, loudness and
   fingerprint data, and enriches catalog metadata and lyrics. Original
   streams support byte ranges. FFmpeg prepares HLS assets under writable
   storage, with analysis and transcoding sharing a concurrency budget.
3. Scanning links recognized moves back to existing track IDs and gives
   missing files a 30-day grace period. Audio replacement invalidates
   derived data. App-managed renames and tag exports use filesystem journals
   and preserve identity when the encoded audio is unchanged.
4. If enabled, the [embedding pipeline](mert.md#recommendation-pipeline)
   builds a separate view of compatible analysed tracks. Offline clients
   synchronize against a versioned catalog and file manifest, with action
   receipts keeping retried mutations idempotent.

## Server background jobs

[Server shutdown](../backend/crates/api/src/lifecycle.rs) signals all workers and allows five seconds to drain.
[Analysis and HLS](../backend/crates/app/src/background.rs) share a limit of `BACKGROUND_HEAVY_JOBS` (by default half the available CPUs, bounded to 1–4). Periodic passes wait after completion, so slow jobs do not accumulate missed runs.

| Job and consumer | When it runs | Recovery and cancellation |
| --- | --- | --- |
| Music files → catalog | After 15 s, on request and every `LIBRARY_SCAN_INTERVAL_MINUTES` (default 60, zero disables periodic scans). Automatic scans skip unchanged files with consistent records. | Replay rename and tag journals before scanning. When enabled, check pending edits every 30 s. Interrupted edits resume from the journal. |
| Audiobooks → book library | While enabled, on activation, on request and at the scan interval. | Disabling cancels scanning. The next scan reconciles files. |
| Covers, artist images and lyrics → catalog and player | Notifications wake separate queues. Workers check due jobs at startup and every 30 s when idle. Discover missing work after 60 s, then daily or after 5 s for a full batch of 500. | Interrupted claims expire after 10 min. Errors back off from 1 min to 6 h plus 0–29 s. Recheck misses and instrumentals after 7 days, high-quality lyrics after 30 days, other successes after a day. |
| Audio → seek bar, transitions, normalization, duplicate detection and [MERT](mert.md#recommendation-pipeline) | After 20 s and every 30 s. After an empty pass, check the catalog revision first. Recheck all candidates after 5 min even if unchanged. | Stop decoding on cancellation. Retry unavailable MERT on the next pass and recorded analysis failures after 7 days. |
| HLS → streaming | Encode only a requested track and quality once per pending request. Under space pressure, sweep at most every 30 s, protecting variants used within 15 min. | Stop FFmpeg on cancellation or low space. Remove interrupted staging files at startup. New requests can retry. |
| Music import → tracks and playlists | Wake on enqueue or retry, otherwise wait for the next runnable job or lease expiry, up to 5 min. At startup and hourly, expire previews and prune up to 40 cancelled or fully resolved imports older than 30 days. | Retry queue errors after 5 s. Renew 45 s leases every 10 s and release on shutdown. Keep unresolved jobs. |
| Recommendation index → radio, mixes and map | When enabled, load at startup, check for changes each minute and after analysis. Explicit reloads can force a rebuild. The map is built on demand. | Keep the previous snapshot on failure and retry on the next wake-up. |
| Sound matches → duplicate detection | After 90 s and every 10 min, reuse matches while the signature is unchanged. | Retry on the next pass. |
| Playback statistics, radio training and [data retention](../db/README.md#storage-and-retention) | After 60 s, then every 6 h. Training is eligible weekly. | Each operation logs failures independently and retries on a later pass. |
