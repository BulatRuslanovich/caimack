# Client API conventions

To play a track in a client, [sign in](#authentication-and-errors),
[search the catalog](#catalog-search) and [request the stream](#audio-and-uploads)
using the track's ID and media version.

The [Axum router](../backend/crates/api/src/routes/mod.rs) and its request and
response types define the API. The repository has no generated OpenAPI
specification. Use the handler and existing clients when changing a contract.

## Authentication and errors

`POST /api/auth/login` accepts JSON with `username`, `password`, and optional
`deviceName` and `longLived`. It returns a user object and sets the session
cookies. Send those cookies with subsequent requests. Protected routes also
accept an access token in `Authorization: Bearer …`. Refresh uses the
`ms_refresh` cookie at `POST /api/auth/refresh` and rotates the session cookies.
`GET /api/auth/me` checks the current authenticated account. Keep web
requests same-origin, including cookie-authenticated mutations. The backend
checks request origin and uses secure cookies in production.

Use HTTP status and `application/problem+json` for API errors. Problems
include `title` and `status`, with optional `detail` and field-level `errors`.
Keep the response's `X-Request-Id` when reporting failures. Raw upload results,
file responses and event streams have their own payloads.

Catalog endpoints that use [`PageRequest`](../backend/crates/app/src/paging.rs)
take `page` and `pageSize`, with defaults of 1 and 50 and a maximum page size
of 200. Follow the envelope's `items`, `total`, `page`, `pageSize` and
`totalPages`. Collection-specific endpoints may use a different contract.

## Catalog search

`GET /api/search?q=...` requires at least two characters after trimming.
The preview and the category pages under `/api/search/` prefer exact names,
then prefixes, word starts and substrings. Search treats `ё` and `е` as
equivalent and recognizes `ft.`, `feat.` and `featuring`. Brackets and dashes
separate words, so `echo remix` can match `Echo (Remix)`. A single word of
5–32 letters or digits can also match a whole field with one insertion,
deletion, substitution or adjacent swap.

Track search includes the main artist, guest credits, album and genre.
Each track ID appears once in its category. Different recordings can share
a title. The optional `top` item also belongs to its category, so clients
displaying a separate top card should omit that ID from the preview list.
Catalog filters preserve the requested sort order. Offline search uses the
local snapshot and breaks ties by name and ID where server play counts
are unavailable.

## Looking up a playback queue

`POST /api/tracks/lookup` takes `{"ids": [...]}` with at most 500 IDs per
request, counting duplicates. The response is an array of available tracks
in first-occurrence order. It omits missing IDs and returns each track once.
The Android and desktop offline catalogs follow the same contract.

Connect supports up to 10,000 queue entries. Clients can fetch unique IDs
in batches, then use the original list to reconstruct repeated plays.
The current index, shuffle order and radio metadata refer to positions in
that list. Preserve those positions when transferring playback.

## Audio and uploads

`GET /api/tracks/{id}/stream` serves original audio with byte ranges and ETags.
For adaptive playback, use `/api/tracks/{id}/hls/master.m3u8`. Include the
track's `mediaVersion` as the `v` query parameter on both entry points and in
client cache keys. These URLs always resolve to the current track and require
revalidation. A replacement can keep the same track ID.

Resolve HLS links relative to the containing playlist. A master can link to
`{version}/low/index.m3u8`, whose `media.m4s` and initialization ranges share
that versioned directory. The server can retain this rendition across tag edits.
Keep the path intact and reload the master if the rendition disappears.
Preserve range and cache headers when proxying.

A master request can return an empty, non-cacheable `202` response. Check
the `X-Caimack-HLS-Status` header before retrying.

| Value | Meaning | Client action |
| --- | --- | --- |
| `original` | Transcoding would not reduce the bitrate. | Play the original immediately. |
| `preparing` | At least one requested rendition is queued or running. | Retry after two seconds. |
| `busy` | The queue could not accept a requested rendition and none is pending. | Retry after two seconds. |

Only the two temporary states include `Retry-After: 2`. Clients retry them up
to twice, then fall back to the original for automatic playback. A fixed
quality request skips the bitrate check.

Music upload is an admin action. `POST /api/tracks/upload` takes one raw file
body and a percent-encoded filename in `X-File-Name`. The upload handler
returns `uploaded` and `failed` arrays. Each failure has a `fileName`, a
localized `reason` and a stable `code`. Read the body even on error statuses.

| HTTP | Result | Client action |
| --- | --- | --- |
| 200 | One track in `uploaded` | Show the saved track. |
| 201 | One ID in `acceptedTrackIds`, both other arrays empty | The write committed but the catalog read failed. Refresh the library without resending the file. |
| 400 | `invalidFile` | Check the file format and contents. |
| 409 | `conflict` | The file already exists. |
| 413 | `tooLarge` | Choose a file of at most 200 MiB. |
| 500 | `internal` | Processing failed before commit. Report the error. |
| 500 | `outcomeUnknown` | Check the file hash before retrying. |

A proxy or an earlier request check can return a different body. After a
lost response or an uncertain commit, send only `fileName` and `contentHash`
to `POST /api/tracks/upload/check`. Resend the file only after a `New`
verdict with `basis` set to `Hash`. If verification fails, retry the check.

The check route accepts a `files` array. Each entry
requires `fileName` and can include `contentHash` (SHA-256 in hexadecimal),
`title`, `artist` and `durationSeconds` (whole seconds).

| Verdict | Meaning |
| --- | --- |
| `Duplicate` | The file hash matches a library file. Skip this upload. |
| `PossibleMatch` | The title and an artist match. If a positive duration is supplied, the difference must be at most three seconds. A different file is saved separately. |
| `New` | The supplied information produced no match. |

The check never authorizes a replacement. Upload and library scan compute
the file hash independently. The server accepts MP3 and FLAC for music.
Audiobook uploads use separate handlers and
limits. See [upload routes](../backend/crates/api/src/routes/media/upload.rs)
and [request size settings](configuration.md).

## Merging duplicate tracks

An administrator confirms that the tracks represent the same recording by
calling `POST /api/library/duplicates/merge` with `keepId` and `removeIds`.
Check the recordings first. Similar audio or matching tags can also identify
different versions. Use `POST /api/library/duplicates/dismiss` to keep them separate.

The merge removes the other tracks and moves each listener's favorites,
playlist entries, history, playback events and recommendation impressions
to the retained track in one transaction. Each impression keeps its original
ranking inputs, score, position and outcome. Event IDs, attempt IDs and
links to impressions stay intact. Retrying the same merge returns `204`
while the retained track exists.

## Synchronization and compatibility

Playback sessions and device Connect use server-sent events. Keep
`/api/playback/session` and `/api/playback/connect/events` open through the
proxy. The Connect router also handles state reporting, heartbeat, commands
and acknowledgements. Devices must be signed in to the same account.

Opening `/api/playback/session` claims playback. The Connect event stream
assigns each device a fresh `connectionId`. Send a heartbeat about every
10 seconds to renew the 40-second lease. The output publishes its queue
and position through `PUT /api/playback/connect/state`. Accept snapshots
from the current connection in increasing or equal version order within
the same server epoch. Only a new event stream can establish a new binding.

Send `POST /api/playback/connect/commands` with a unique `id`, the target's
`deviceId` and `connectionId`, and the `command`. Removing, moving or jumping to an entry
also requires the current `queueRevision`. The output acknowledges through
`POST /api/playback/connect/commands/{id}/ack` within 10 seconds. While the
server retains a receipt, retrying the identical request returns that result
without another dispatch. A timeout can leave the outcome unknown. Refresh
the snapshot before issuing another command after a reconnect.

When the selected output disappears, Android waits 30 seconds for it to
return. After that, the phone restores the queue **paused**. If the server
is unreachable, only downloaded tracks are available. When the current
track is available, tap Play to resume from the last known position.
Selecting the phone manually can transfer active playback immediately.

Offline sync has a private catalog snapshot, optional vector exports and a
versioned file manifest. Clients fetch original bytes and tags using the
manifest version. A version mismatch on audio returns `412` and requires
refreshing the manifest. `/api/sync/identity` supplies identity for
individual-download activity without a full snapshot. Offline mutations carry
stable action UUIDs
and server/account identity. Submit up to 100 per batch and use the
per-action receipts to decide which changes can be cleared or retried.

Apply migration 0029 before updating clients. All sync routes require the
same session and return private, non-cacheable responses. Start each pass
with `GET /api/sync/status`. The response contains `statusVersion: 1`, `serverId`,
`userId`, `catalogRevision` and `stateRevision`. Compare opaque revisions only
within that binding. This indexed read uses no export slot. Check the owner
before submitting actions and read status again after acknowledgements.

Fetch `GET /api/sync/snapshot` on first use, catalog change or repair. The
protocol 1 body is unchanged. Persist the `X-Caimack-Catalog-Revision` and
`X-Caimack-State-Revision` response headers with the body. For a state-only
change use `GET /api/sync/state?catalogRevision=<accepted value>`. It returns
the status fields plus a complete replacement for user, settings, favoriteIds,
recent, savedLibrary, libraryFolders, libraryOrder, playlists, playlistTracks,
playlistTrackAddedAt, playlistAssets, recommendationsEnabled, mixes, radio and
feed. Empty collections clear old values. Playlist artwork replaces only
playlist assets. Both endpoints negotiate gzip. Preserve encoding and revision
headers at the proxy. Use identity for original audio and validate byte ranges.

A stale catalog precondition returns 412. A second concurrent change during
export returns 409. Recheck status once, then defer. All network modes require a
valid status response before downloading or uploading library changes.

Each server process builds one snapshot, state or vector export at a time. It
accepts up to two requests including ongoing downloads. Further requests
receive `429` with `Retry-After: 5`. Each export uses up to 1 GiB in the
system temporary directory and fails with `413` if it exceeds that limit.
The server releases the database connection before sending the file and
discards the file when the download finishes or the client disconnects.
Clients must validate the entire response before replacing a local catalog
or deleting files.

See the [sync router](../backend/crates/api/src/routes/sync.rs) and
[Android sync guide](android-library-sync.md#protocol-and-verification).
Folder modifications use `libraryOrganize` actions with the shape of
`POST /api/me/library/organize`. Compare the
[library router](../backend/crates/api/src/routes/library.rs) when changing it.

`POST /api/history` uses cumulative `listenedSeconds` alongside
`playbackPosition`. Seeking changes position without adding listening time.
Keep the API, web, Android and desktop builds aligned. When changing a
shared contract, inspect and update the affected clients and keep old request
fields readable where the change can be additive.
