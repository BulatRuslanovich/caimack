[Documentation](../docs/README.md#run-a-server)

# Database migrations

Caimack's PostgreSQL schema lives in [numbered migrations](migrations/).
The `caimack` binary embeds those files. Run `caimack migrate` before starting
the corresponding API version. On startup, the API checks that the database
schema matches its build and reports a mismatch without changing the schema.

## Apply migrations

The bundled Docker Compose configuration runs the one-shot `migrate` service
before starting the backend. It exits once the database is up to date. Use
the [server manager](../docs/server-manager.md) to update an existing
deployment.

Migration `0032` removes the recommendation report. It drops the report
index and nine columns from `recommendation_impressions` while keeping
the data used for personalization. It also deletes radio queue
receipts (event type 16). Back up the database before upgrading if you need
those measurements. Update clients together with the server.

Migration `0033` rewrites `sync_receipts` under an exclusive lock. Back up
the database, stop application writers and allow space for the rewritten
table, its index and WAL. The action IDs, request digests and rejection
messages survive the upgrade. A reply with an unknown shape aborts the
migration. The old server cannot read the new receipt format.

It also drops unused scan and duplicate-dismissal timestamps, the stored
key confidence and four trigram indexes superseded by `0030`. The detected
key and dismissed track pairs are preserved. A partial index on import
items speeds up the foreign key lookup when a recording is removed.

For a native deployment, point `DATABASE_URL` at the target database and run
the migration command with the new binary.

```bash
DATABASE_URL=postgres://music:password@127.0.0.1:5432/music caimack migrate
```

For local development, `make migrate` runs the application's migrator with
the checked-in SQL metadata, just like CI. `make backend` includes this step.
When developing new SQL queries that cannot compile yet, prepare a current
development database with `(cd backend && cargo sqlx migrate run --source ../db/migrations)`
and then run `make sqlx`. This target sets `SQLX_OFFLINE=false` to override
the Cargo default for compilation. Refreshing or checking the metadata
requires `sqlx-cli` with PostgreSQL support.

The migrator requires the numbered migrations and checksums from this
repository. It rejects conflicting histories without renumbering entries.

## Develop and test schema changes

Add a new numbered migration for each schema change. Keep deployed migration
files and their checksums intact. When a change affects a compile-time checked
query, run `make sqlx` and include the updated metadata.

[Backend CI](../.github/workflows/backend-ci.yml) runs the application migrator
twice on a fresh PostgreSQL database. It also creates a second database from
the latest stable release tag in the current branch's history, excluding tags
on the commit under test, and upgrades it with the current binary. Keep SQL
files in LF format because line endings affect migration checksums.

To check the committed query metadata without rewriting it, set `DATABASE_URL`
to a migrated development database and run this from the repository root.

```bash
(cd backend && SQLX_OFFLINE=false cargo sqlx prepare --check --workspace -- --all-features --all-targets --locked)
```

CI also rejects leftover metadata files for deleted queries. Run the full
database tests with the following command.

```bash
make test-db
```

To run focused tests, use disposable local PostgreSQL and a role that can
create test databases. From the repository root, `make db` starts the local
instance used below.

```bash
cd backend
export DATABASE_URL=postgres://music:dev@127.0.0.1:55433/postgres
cargo test -p app --features integration-tests --test schema_upgrade
cargo test -p app --features integration-tests --test saved_library --test library_folders
cargo test -p app --lib --features integration-tests recommendations::map
```

Other targeted filters include `file_names` and `metadata_export`. Add
`-- --include-ignored` to the filter `integrations::enrichment_jobs::tests`
to exercise enrichment jobs against PostgreSQL. See the
[development guide](../docs/development.md#run-checks) for the full checks.

## Storage and retention

[Periodic maintenance](../backend/crates/app/src/recommendations/maintenance.rs)
starts after one minute and runs every six hours. The file scanner and
music importer have [separate schedules](../docs/architecture.md#server-background-jobs).

| Data | Lifetime and purpose |
| --- | --- |
| Accounts, settings, server experiments, collections, folders, playlists, favourites, listening history, audiobook edits and checkpoints | Per-account listening history is trimmed to the newest 1,000 entries when it exceeds 1,100. Removing playback events leaves this history and book progress intact. |
| Invitations, sign-ins and sessions | Remove unused invitations at expiry, used invitations after 30 days and expired refresh tokens after one day. Token rotation also prunes old revoked tokens for that account. Keep sign-in events for 180 days. |
| Playback events and recommendation impressions | Retain 180 days for listening statistics, attribution and ranking. Generating a daily mix clears earlier dates for that account. Listing taste rules clears expired rules. Track aggregates and trained models are updated in place. |
| Catalog, credits, lyrics, cues, fingerprints, embeddings and duplicate dismissals | Tied to recordings. Tag exports preserve audio identity. A replacement invalidates derived audio data. |
| Library scanner, pending file changes and export journals | Keep pending work for recovery. Completed journals associate old paths and numbered backups with their source files. Keep them with the [storage backup](../docs/library-files.md). |
| Enrichment and music import | Enrichment keeps retry state per entity and job type. Hourly cleanup removes at most 40 cancelled or fully resolved imports older than 30 days. Keep incomplete work and pending upgrades. |
| Recommendation cache | Maintenance retains only the current 2D and 3D map keys for the configured model and strategy. |
| Offline synchronization | Revision counters publish committed changes. Audio and image fingerprints identify unchanged assets. Preserve server identity, action receipts and playlist creation IDs across restarts, including after a playlist is deleted. A device can replay an action after any length of time. |

## Schema landmarks

| Migration | What it adds |
| --- | --- |
| `0002–0003` | Durable enrichment jobs and the upstream rich-lyrics schema. |
| `0004–0006` | Filename provenance, journals for renames and metadata exports, and stable audio identity for tag-only changes. |
| `0009–0010` | Saved albums, artists, and playlists, plus account-scoped folders. |
| `0011` | Keeps rich lyrics and provider backoff across tag-only exports. Recording or metadata changes still invalidate matches. |
| `0013` | Saved audiobooks and the latest listening checkpoint per account and book. |
| `0017` | Shared [library map](../docs/library-map.md) cache keyed by layout version, audio model, and window strategy. |
| `0031` | Batches offline catalog revision updates for tracks, credits, albums, artists, and genres. Clients compare revision tokens for equality. The size of a revision change does not indicate how many rows changed. |

Saved library writes use `PUT` or `DELETE /api/me/library/{kind}/{id}` and
are idempotent. Saving again preserves the original save time. Private
playlists remain visible to their owner. `GET /api/me/library` lists items
newest first. Folder edits are serialized per account and checked for cycles.
Deleting a folder moves its contents to its parent.
