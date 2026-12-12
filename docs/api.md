# Client API conventions

The [Axum router](../backend/crates/api/src/routes/mod.rs) and its request
and response types define the API. The repository has no generated OpenAPI
specification. Use the handler and existing client code when changing a contract.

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

## Audio and uploads

`GET /api/tracks/{id}/stream` serves original audio with byte ranges and ETags.
For adaptive playback, use `/api/tracks/{id}/hls/master.m3u8` and follow the
authenticated playlist and segment URLs. Preserve range and cache headers
when proxying. Initial HLS requests can wait for FFmpeg to prepare a rendition.

Music upload is an admin action. `POST /api/tracks/upload` takes one raw file
body and a percent-encoded filename in `X-File-Name`. The separate
`/api/tracks/upload/check` route can probe files before uploading. The server
accepts MP3 and FLAC for music. Audiobook uploads use separate handlers and
limits. See [upload routes](../backend/crates/api/src/routes/media/upload.rs)
and [request size settings](configuration.md).

## Synchronization and compatibility

Playback sessions and device Connect use server-sent events. Keep
`/api/playback/session` and `/api/playback/connect/events` open through the
proxy. The Connect router also handles state reporting, heartbeat, commands
and acknowledgements. Devices must be signed in to the same account.

Offline sync has a private catalog snapshot, optional vector exports and a
versioned file manifest. Clients fetch original bytes and tags using the
manifest version. A version mismatch on audio returns `412` and requires
refreshing the manifest. `/api/sync/identity` supplies identity for
individual-download activity without a full snapshot. Offline mutations carry
stable action UUIDs
and server/account identity. Submit up to 100 per batch and use the
per-action receipts to decide which changes can be cleared or retried.

Each server process builds one snapshot or vector export at a time. It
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
