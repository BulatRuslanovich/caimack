[Documentation](README.md#develop-and-release)

# Development

Run these commands from the repository root unless a command changes
directories. Run `make` or `make help` to list the available targets. Use a
Bash-compatible shell to run the development, check, and build targets.

## Requirements

| Tool | Used for |
| --- | --- |
| Rust 1.94 or later, rustfmt, Clippy, and `sqlx-cli` with PostgreSQL support | Backend, migrations, and Rust checks |
| ffmpeg on `PATH` | Local audio processing and Rust tests that use fixtures |
| Node.js 24 and npm | Web and desktop tools, matching CI |
| Docker with Compose v2 and GNU Make | Local PostgreSQL, development services, and shortcut targets |
| JDK 25, Android SDK 37, and the Gradle wrapper | Android builds and device tests |

The [Android release workflow](../.github/workflows/android-release.yml) records
the Java and Android SDK setup used by CI.

## Run the web app and API

Create the backend environment and set `JWT_SIGNING_KEY` and `OWNER_PASSWORD`
in `backend/.env`.

```bash
cp backend/.env.example backend/.env
```

Use a signing key of at least 32 bytes and a new owner password. Install
`sqlx-cli` with PostgreSQL support before running Make targets that migrate.
These commands use checked-in SQL metadata for compilation.

Then start the API.

```bash
SQLX_OFFLINE=true make backend
```

`make backend` starts local PostgreSQL, waits for TCP readiness, applies
migrations and runs the API at `http://127.0.0.1:5199`. In another terminal, start the web app.

```bash
npm ci --prefix frontend
make frontend
```

Open `http://localhost:3000`. To use MERT locally, set
`RECOMMENDATIONS_ENABLED=true` and `MERT_URL=http://127.0.0.1:8090` in
`backend/.env`, run `make mert`, and restart the API. The development MERT
service uses NVIDIA, builds the image on first use, and caches weights in
`storage/models/mert`. To rebuild its dependencies, run
`docker compose -f docker-compose.dev.yml build mert`. In Git Bash on Windows,
use `make SHELL=sh mert` and `make SHELL=sh backend`. See [MERT](mert.md) for the
download and idle worker lifecycle.

### Use an existing backend

Point the development proxy at a Caimack server to work on the web app with its
catalog and an existing account.

```bash
cd frontend
npm ci
BACKEND_INTERNAL_URL=https://music.example.com npm run dev
```

In PowerShell:

```powershell
cd frontend
npm ci
$env:BACKEND_INTERNAL_URL = "https://music.example.com"
npm run dev
```

Open `http://localhost:3000` and sign in with an account on that server.
Development requests to `/api/*` go to the configured backend. Library edits
and playback history are saved to that account.

## Run checks

Install the web dependencies before running Make checks. Run web tests from a
full checkout because palette tests also read Android source files. For SQLx queries
covered by checked-in metadata, export `SQLX_OFFLINE=true` when running checks
without a compile-time database. For `make sqlx`, use the migrated database and
unset that flag. If `make db` times out, inspect
`docker logs caimack-rust-dev-db` and rerun the command after resolving the
startup error.


| Command | Checks |
| --- | --- |
| `make check` | Rust and web formatting, lint, and tests |
| `npm run typecheck --prefix frontend` | Next.js route types and TypeScript |
| `make test-db` | Rust workspace tests with all features and local PostgreSQL |
| `make sqlx` | Refresh checked SQL metadata after adding or changing a query |

Initialize the local services and install dependencies before running checks
that use them. The [backend CI workflow](../.github/workflows/backend-ci.yml)
uses disposable PostgreSQL and `SQLX_OFFLINE=true` for compilation. That flag
uses checked-in SQL metadata and still allows database-backed tests to connect.
The Deezer and LRCLIB live tests are opt-in.
[Database migration and test procedures](../db/README.md)

## Preview the project website

Build the landing page and documentation with Python 3.14, then open the local
preview on port 8000.

```sh
python -m pip install -r scripts/pages-requirements.txt
python scripts/build_pages.py
python -m http.server --directory out/pages 8000
```

The [GitHub Pages workflow](../.github/workflows/pages.yml) checks the build on
pull requests and deploys website changes from `master`. The repository uses
**Settings → Pages → Source → GitHub Actions** for publishing.

## Music integration modules

Each music source lives in its own Rust module under
[`music/providers/`](../backend/crates/app/src/integrations/music/providers).
To add a source, add a Rust file there, implement
[`MusicProvider`](../backend/crates/app/src/integrations/music/providers.rs)
and expose the module factory:

```rust
pub(super) fn register(context: &ProviderContext) -> Arc<dyn MusicProvider> {
    Arc::new(MyProvider::new(context.transport.clone()))
}
```

Return the provider ID, display name and capabilities from the trait. Implement
the operations the provider supports. For a source with different connection
requirements for search and audio, return separate statuses. Cargo discovers
each provider file when it builds the app. Search and settings use the server
catalog. The browser and token adapters still supply credentials when needed.
Shared HTTP, extraction, and HTML parsing code lives under `music/transport/`.

## Build and test the clients

- **Android.** Configure [local signing](android-release.md#sign-a-local-build),
  then run `make apk` for
  `android/app/build/outputs/apk/release/app-release.apk`.
- **Desktop.** See [build and test](desktop.md#build-and-test) for the Electron
  commands and platform packages.

Run connected Android tests in the separate `app.caimack.uitest` app so test
cleanup leaves the installed application, account, and downloads intact.

```bash
cd android
./gradlew connectedDebugAndroidTest -PcaimackIsolatedUiTests=true
```

Gradle rejects connected UI tests without the isolation flag. Build the normal
APK without the flag. The
[synchronization guide](android-library-sync.md#protocol-and-verification)
lists focused device tests for the offline pipeline.

## Production builds and shared contracts

Build the web standalone output with `npm run build --prefix frontend`. It
expects a same-origin API proxy in production. Build the Rust binary with
`(cd backend && SQLX_OFFLINE=true cargo build --release --locked --bin caimack)`.
The server's [Compose source build](server-manager.md#configure-compose-by-hand)
packages both components and the runtime media tools.

Add a new numbered migration instead of editing a deployed migration. Refresh
the checked SQL metadata for changed compile-time queries. Read the
[database guide](../db/README.md) for the application migrator and legacy schema
checks. For API changes, check the [client contracts](api.md) and update all
affected clients in the same change.

See [architecture](architecture.md) for the component boundaries and the
content lifecycle.
