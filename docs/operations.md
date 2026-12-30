# Backup, recovery and diagnostics

Back up the database, deployment files and media together before an update.
The [diagnostic table](#diagnose-a-deployment) is a good starting point for a failing server.

Run Compose commands from the deployment directory. The examples below use
`docker compose` with the manager's saved `COMPOSE_FILE` or the default base
file. For a manual deployment without `COMPOSE_FILE`, add the same `-f` options
you used to install the server to each command. Keep the same Compose project
name and environment across lifecycle commands.

## Back up before updating

Save the deployment version, `.env`, Compose files, `deploy/Caddyfile` and
custom overrides. Include `deploy/Caddyfile.lan` when using local HTTP.
Keep `.caimack/backups/` private if you preserve it. These files
can contain credentials. The manager's configuration backup does not include
the database or your media files.

Create a backup directory outside the media and deployment trees. Replace
`/path/to/backup` in the commands with its actual path. Pause
external writes to your library and audiobook directories. Stop the
application services while taking the database and filesystem copies so
catalog rows and files represent the same point in time.

```bash
docker compose stop caddy frontend backend
umask 077
docker compose exec -T postgres sh -ec '
  pg_dump -Fc -U "$POSTGRES_USER" -d "$POSTGRES_DB"
' > /path/to/backup/caimack.dump
```

Check the dump exit status. Inspect the archive with
`docker compose exec -T postgres pg_restore -l < /path/to/backup/caimack.dump`.
Copy
the complete host directories configured by `MUSIC_STORAGE_PATH`,
`MUSIC_LIBRARY_PATH` and `AUDIOBOOKS_PATH`, preserving directory layout
and file permissions. The storage tree includes uploads, cover images,
generated audio and metadata export backups. Also copy a custom
`MERT_CACHE_PATH` if you want to avoid downloading the weights again.
The `postgres-data` volume is represented by the logical dump.
`caddy-data` contains Caddy certificate state and `caddy-config` holds
its configuration state. Preserve these separately if needed.

Restart with `./caimack.sh start` or your normal Compose `up -d`.

## Restore to a fresh deployment

1. Use the same application release and PostgreSQL major version as the
   backup. Restore deployment files, `.env` and the three media directories.
   Preserve the original database settings and JWT key. Leave owner reset
   disabled unless recovery requires a password change.
2. Use a fresh project or a fresh database volume. The base file sets the
   project name to `music-streaming`, even in a different directory. To isolate
   a restore, set a unique `COMPOSE_PROJECT_NAME` for all commands, use copies of
   the media directories and choose unused host ports. Keep the backend stopped so
   the migrator has not created application tables in the target database.
   Start only PostgreSQL and restore the logical dump into its empty database.

        docker compose up -d --wait postgres
        docker compose exec -T postgres sh -ec '
          pg_restore --exit-on-error --single-transaction --no-owner --no-acl \
            -U "$POSTGRES_USER" -d "$POSTGRES_DB"
        ' < /path/to/backup/caimack.dump

3. Start the rest of the deployment. Confirm `migrate` exits successfully,
   `/health` responds, an existing account can sign in and a restored track
   plays. Keep the original deployment and backup until those checks pass.

After a failed upgrade, use the matching older application files and restore
a pre-upgrade backup into a fresh database. Starting an older API against a
newer schema can fail schema verification. See the
[database migration guide](../db/README.md) for version requirements.

## Check managed files after an interruption

Run `caimack storage-report` with the deployment's `DATABASE_URL` and
`STORAGE_ROOT`. The command reads the catalog and filesystem and writes JSON
to standard output. It does not initialize storage, run migrations, recover
journals, or clean up caches. The report can run while the backend serves
requests. Uploads and edits can change the result during a scan.

```bash
docker compose exec -T backend caimack storage-report > storage-report.json
```

Keep the report private because paths can contain titles and artist names.
Paths are relative to the storage root. Check the command's exit status
before using the output. A failed scan can leave an incomplete output file.

| Field | Meaning |
| --- | --- |
| `checked` | Number of managed files inspected on disk, excluding pending operations. |
| `missing`, `sizeMismatches` | A catalog path is missing or the audio length in bytes differs from the stored size. Check the mount and backups. |
| `unreferenced` | Managed audio, artwork or export staging files with no known reference, last modified at least 24 hours ago. Each entry includes its size and SHA-256. |
| `recent` | Unreferenced files too new to quarantine, including possible uploads in progress. |
| `pending` | Paths reserved by unfinished rename or metadata export journals. Allow recovery to finish and check again. |
| `audiobookRemnants` | Top-level `.upload-<UUID>` and `.delete-<UUID>` entries. Check for active operations before investigating these manually. |
| `skipped` | Symbolic links the report did not follow. |

The report covers `music`, `covers`, `artists` and `playlists`. It recognizes
optional image sizes. It excludes external music, ordinary book folders,
HLS, backup directories and quarantine. It checks the size of cataloged
tracks without rehashing them. A clean report cannot establish that all
bytes survived a power loss.

### Quarantine a reviewed file

Back up the volume and check that it belongs to the selected database.
Stop all backend instances and other writers. Leave PostgreSQL running.
Repeat the report with the backend stopped.

```bash
docker compose stop backend
docker compose run --rm --no-deps -T backend storage-report > storage-report-offline.json
```

Choose a single file that still appears in `unreferenced`. Substitute
its exact path and SHA-256 in the command. Restart the backend after reviewing the result.

```bash
docker compose run --rm --no-deps -T backend storage-quarantine '<path>' '<sha256>'
```

Use `docker compose start backend` to resume service.

The command rechecks the file age, hash, catalog and pending journals.
It refuses to proceed when the backend holds the storage lock or a
database writer holds a conflicting lock. It moves only the selected file
to `.quarantine/<operation UUID>/<original path>` and prints the destination.
There is no automatic deletion. To undo the move, stop writers and move
the file back to its original path if the path is still free. Quarantine
requires a same-filesystem rename and does not free disk space.

## Stop or remove

`./caimack.sh stop` stops the managed services. `docker compose down` with
the complete deployment file list removes containers and the project network
while retaining data volumes and host media. Adding `--volumes` deletes the
managed PostgreSQL and Caddy volumes, including accounts, playlists and
listening history. Bind-mounted music, audiobooks, uploads and local secrets
remain at their respective host paths. Back up or remove those separately
according to what you intend to retain.

## Diagnose a deployment

| Symptom | Check | Action |
| --- | --- | --- |
| Startup hangs or returns 502 | Run `docker compose ps -a` and `docker compose logs postgres migrate storage-init backend frontend caddy`. | Resolve the first failed dependency. A successful one-shot `migrate` or `storage-init` exits with status 0. |
| `/health` reports database unavailable or the API will not connect | Check PostgreSQL health and API logs. Compare connection settings with the role and database already initialized in the volume. | Restore the correct settings or change credentials inside PostgreSQL and then update `.env`. |
| Migration checksum or schema version mismatch | Check the `migrate` log, binary version and [recognized legacy histories](../db/README.md). | Deploy matching images and migration files. Restore from backup if an upgrade cannot proceed. Avoid editing a deployed migration or deleting its ledger entry. |
| Music is missing or the scan reports permission errors | Check the path on the host, Compose mounts and **Upload** scan status. Check read and directory traversal access for `PUID`/`PGID`. | Mount the intended MP3/FLAC library, fix permissions and rescan. Grant write access only for features that change source files. |
| Audio stalls or returns an HTTP error | Compare the original stream and HLS requests in the client network log. Check backend access to the source file, FFmpeg errors, free disk space and response status for a range request. | Restore missing files or writable storage, then retry. If using a proxy, preserve `Range` and the origin of HLS requests. |
| HTTPS fails or clients time out | Verify DNS A/AAAA records, port reachability, certificate hostname and Caddy logs. | Correct DNS or forwarding and use the exact server hostname. Verify backend `/health` through the proxy. |
| Sign-in loops over LAN HTTP or after adding a proxy | Inspect cookie attributes and the request's public scheme and host. | Use HTTPS or follow the [local HTTP setup](android-local-http.md) for a private endpoint. |
| Device control or offline sync stalls | Check both clients use the same server and account. Inspect the event stream for buffering and the sync settings for rejected actions or an unreachable local address. | Fix the proxy or local DNS, reconnect and retry sync. See [Android library sync](android-library-sync.md) for its network and identity rules. |
| Recommendations are missing or stale | Check the recommendation overlay, logs for `mert` and `backend`, current embedding progress and MERT health state. | Enable the module or let analysis catch up. If the worker stays in error, fix the reported device, download or timeout issue. See [MERT](mert.md). |
| MERT exits unexpectedly or logs a GPU allocation failure | Check the container's `OOMKilled` state with `docker inspect`, and the worker logs and host GPU usage for VRAM errors. | For system RAM, confirm host headroom before raising `MERT_MEMORY_LIMIT`. For VRAM, free GPU memory or use a compatible GPU with more available VRAM. Keep or return to the base deployment if the host cannot run inference. |

## Logs and request IDs

`./caimack.sh logs backend -f` follows API logs. The backend writes to stderr.
Use the response's `X-Request-Id` to correlate failures with the route template,
status and diagnostic reason. `elapsed_ms` measures time to response headers.
It does not measure download time or the duration of a playback event stream.
Background scan, analysis and enrichment progress appears between items.
When reporting a problem, share the request ID and relevant events only.
Redact account names, addresses, paths, filenames, keys and external tool
output before sharing logs.

Set `RUST_LOG=info,http=debug` for request events,
`RUST_LOG=info,app::analysis=debug,app::transcode=debug` for processing events,
or `RUST_LOG=info,app::integrations=debug` for provider lookup details.
Set `LOG_FORMAT=json` for structured output. Recreate the service to apply
[logging settings](configuration.md).

### Audio transfers and queue delays

For audio GET responses with status 200 or 206, the final HTTP event records
`outcome`, `bytes`, `expected_bytes` and `transfer_ms` under the same request ID.
Use `http=debug` to see completed and cancelled transfers. A player seeking
or disconnecting can cancel a transfer. The server cannot tell which occurred.
A read error or premature end of file produces an error-level event.
Bytes count data handed to the HTTP layer. A completed transfer does not
guarantee delivery to the player.

Administrators can use `GET /api/admin/diagnostics` for a current snapshot.

* `audioTransfers` counts `completed`, `cancelled`, `readErrors` and total
  `bytes` for ended transfers since this backend process started. Partial
  bytes from cancelled and failed transfers count toward the total.
* `oldestPendingSeconds` reports how long the oldest runnable job in each
  queue (`enrichment`, `musicImports`) has waited. Active leases and future
  retries are excluded. An empty queue reports `null`.
* `freeBytes` reports available space on the managed music volume, or
  `null` if the filesystem could not be queried.

The diagnostics endpoint requires PostgreSQL. Use `GET /health` for readiness.
It returns 503 when the database check fails or exceeds two seconds.
