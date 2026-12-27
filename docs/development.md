# Development

Use [the website preview](#preview-the-project-website) to work on the
landing page or guides with Python alone. To run the music app, launch
the Rust API and the Next.js client in separate terminals.

Start in the repository root in a Bash-compatible shell. Run `make` or
`make help` to list the available targets.

## Requirements

| Tool | Used for |
| --- | --- |
| Rust 1.94 or later, rustfmt and Clippy | Backend, migrations, and Rust checks |
| ffmpeg on `PATH` | Local audio processing and Rust tests that use fixtures |
| Node.js 24 and npm | Web and desktop tools, matching CI |
| Docker with Compose v2 and GNU Make | Local PostgreSQL, development services, and shortcut targets |
| Python 3.14 and the pinned MkDocs package | Landing page, guides and search index |
| JDK 25, Android SDK 37, and the Gradle wrapper | Android builds and device tests |

The [Android release workflow](../.github/workflows/android-release.yml) records
the Java and Android SDK setup used by CI.

## Run the web app and API

On a fresh checkout, create only `backend/.env` for local development.
The [root file](configuration.md#which-settings-apply) belongs to Compose.
Keep an existing `backend/.env` when updating.

```bash
cp backend/.env.example backend/.env
```

Set `JWT_SIGNING_KEY` to an independent signing key of at least 32 bytes
and set `OWNER_PASSWORD` for the first start. Place test MP3 or FLAC files
in `backend/storage/library/` with the new template, or in the `library`
subdirectory of your existing `STORAGE_ROOT`.

```bash
make backend
```

`make backend` starts local PostgreSQL, waits for TCP readiness, applies
migrations and runs the API at `http://127.0.0.1:5199`. In another terminal, start the web app.

```bash
npm ci --prefix frontend
make frontend
```

Open `http://localhost:3000`. For native MERT development, run `make mert`
and set `RECOMMENDATIONS_ENABLED=true` in `backend/.env`. Restart the API.
The default `MERT_URL` is `http://127.0.0.1:8090`. The development service
uses NVIDIA and caches weights in `backend/storage/models/mert`. `make model`
preloads them using the same Compose file. In Git Bash on Windows, use
`make SHELL=sh mert` and `make SHELL=sh backend`.

The Python service, benchmark and tests moved from `backend/scripts/` to
[mert/](../mert/). The standalone development and benchmark files moved
from `docker-compose.dev.yml` and `docker-compose.mert.yml` into `deploy/`.
Use the repository root as the project directory to keep paths relative
to it. Development and benchmarking use separate Compose projects
(`caimack-dev` and `caimack-benchmark`). The benchmark reads media through
read-only mounts and writes to `backend/storage/experiments/mert` by default.
Set `MERT_EXPERIMENT_PATH` to reuse an existing output directory. Earlier
model caches and experiment results under `storage/` stay in place.
Stop the old development container `caimack-rust-dev-mert` if it still uses
port 8090. Leave `COMPOSE_PROJECT_NAME` unset for the default project names.

The MERT `runtime` target receives decoded PCM from the API. Only the
`benchmark` target includes FFmpeg and ffprobe for reading media files.
Rebuild both targets after switching from the combined image.

```bash
docker compose --project-directory . -f deploy/compose.dev.yml build mert
docker compose --project-directory . -f deploy/compose.benchmark.yml run --build --rm mert-check
python -m unittest discover -s mert
```

See [MERT](mert.md) for the download and idle worker lifecycle.

### Use an existing backend

Point the development proxy at a Caimack server to work on the web app with its
catalog and an existing account.

```bash
cd frontend
npm ci
BACKEND_INTERNAL_URL=https://music.example.com npm run dev
```

In PowerShell, set the backend address before starting npm.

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

Focus automated tests on application behavior. Check what actions do, what
data survives a restart, and which actions and states are accessible. Review
appearance manually. Keep CSS classes, exact geometry, colors, screenshots
and animation frames out of test assertions.

Install the web dependencies before running Make checks.
Run Cargo from `backend/` so it uses [the workspace defaults](../backend/.cargo/config.toml).
Builds use the checked-in query metadata even when the database is offline.
`make sqlx` overrides this setting to refresh the metadata. It requires a
migrated development database and `sqlx-cli` with PostgreSQL support.
If `make db` times out, inspect `docker logs caimack-rust-dev-db` and retry
after resolving the startup error.

| Command | Checks |
| --- | --- |
| `make check` | Rust and web formatting, lint, and tests |
| `npm run typecheck --prefix frontend` | Next.js route types and TypeScript |
| `make test-db` | Rust workspace tests with all features and local PostgreSQL |
| `make sqlx` | Refresh checked SQL metadata after adding or changing a query |

Initialize the local services and install dependencies before running checks
that use them. The [backend CI workflow](../.github/workflows/backend-ci.yml)
uses the same Cargo configuration with disposable PostgreSQL for runtime tests.
The Deezer and LRCLIB live tests are opt-in.
[Database migration and test procedures](../db/README.md)

## Continuous integration

The [CI workflow](../.github/workflows/ci.yml) runs on pushes to `master`
and on pull requests. The [component checks](../.github/workflows/checks.yml)
use the [path rules](../scripts/ci/checks.py) to select Rust, Web, Desktop,
Android, server tools and the website. A move across components checks both
sides. An unavailable Git base triggers a full run.

[Web](../.github/workflows/frontend-ci.yml) and [Desktop](../.github/workflows/desktop-ci.yml)
run independently. The shared renderer, assets and npm dependencies trigger
both checks. Next.js configuration and Web unit tests skip Desktop. Changes to
API routes, shared request and response types, JSON serialization or error
codes also select Android, Web and Desktop. Keep `API_CONTRACT` in the path
rules up to date when moving or adding API types.
Migrations select Rust, including the upgrade test. Package manifests and
lockfiles also trigger the server tools check, which compares all six
version files against the Web manifest on branches and the version tag
on releases.

A new push can replace an older check for the same component. Unrelated
checks continue. A new pull request revision replaces the entire previous
run because the comparison covers the full pull request.

**CI Complete** verifies that every selected component passed. A failed
plan, cancellation or unexpected skip fails the check. For a full run,
choose **Actions → CI → Run workflow** or run
`gh workflow run ci.yml --ref master`. This does not publish a release.
Tags trigger a separate [full verification](releases.md) of the tagged commit.

## Preview the project website

Edit the English Markdown under `docs/` and its Russian counterpart under
`docs/ru/`. The two `README.md` files become the documentation home pages.
Use the same filename for both translations. Register new pages under the
matching groups in [mkdocs.yml](../mkdocs.yml). The first group in each
language also supplies the quick links.

Link to the Markdown source, for example `[Listen offline](offline.md)`.
MkDocs builds the HTML, section links and local search index. The
[theme](../scripts/pages/theme) and [reading styles](styles/reading.css)
control layout. The [landing page](../landing/) and both guides share
the font, icons, theme switch and clipboard code.

Build both parts with Python 3.14 in a virtual environment.

```sh
python -m pip install -r scripts/pages/requirements.txt
python scripts/pages/build.py
python -m http.server 8000 --bind 127.0.0.1 --directory out/pages
```

Open [the English site](http://127.0.0.1:8000/en/) or
[the Russian site](http://127.0.0.1:8000/). The guides live at
`/docs/` and `/docs/ru/`. Rerun the builder after edits. For live
reload while writing guides, use `python -m mkdocs serve` on its own.
The combined build also checks links between the site and the guides.

CI calls the [Pages build](../.github/workflows/pages.yml) for website changes
and deploys the artifact after CI succeeds on `master`. For a manual deployment,
run CI on `master` with `publish_pages` enabled. The repository uses
**Settings → Pages → Source → GitHub Actions** for publishing.

## Music integration modules

Each music source lives in its own Rust module under
[`music/providers/`](../backend/crates/app/src/integrations/music/providers).
To add a source, add a Rust file there, implement
[`MusicProvider`](../backend/crates/app/src/integrations/music/providers.rs)
and expose the module factory.

```rust
pub(super) fn register(context: &ProviderContext) -> Arc<dyn MusicProvider> {
    Arc::new(MyProvider::new(context.transport.clone()))
}
```

Return the provider ID, display name and capabilities from the trait. Implement
the operations the provider supports. For a source with different connection
requirements for search and audio, return separate statuses. Declare
the module and add its factory to `registry` in `providers.rs`.
Search and settings use the server catalog. Register any client-side settings
or runtime in [the web registry](../frontend/src/integrations/registry.tsx),
shared with desktop. Array order controls the settings order.
The browser and token adapters still supply credentials when needed.
Shared HTTP, extraction, and HTML parsing code lives under `music/transport/`.

Both external search and automatic import matching use `Music::search`.
Each provider has a 48-second timeout and returns its own result or error.
Local catalog search and playback run independently of provider availability.
Implement `MusicProvider::uses_browser` for providers that need the browser
to service queued requests. The web client polls the bridge while sources
are in use or an active import requires it.

## Build and test the clients

- **Android.** Configure [local signing](android-release.md#sign-a-local-build),
  then run `make apk` for
  `android/app/build/outputs/apk/release/app-release.apk`.
- **Desktop.** See [build and test](desktop.md#build-and-test) for the Electron
  commands and platform packages. Desktop CI runs the Node tests with only
  production dependencies (`npm ci --omit=dev --ignore-scripts` in a clean
  `desktop/` checkout), then installs web dependencies to build the renderer.
  Install all desktop dependencies before running Electron locally.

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

### Measure Android UI work with a large library

Run the following commands from `android/` with one connected test device.
The test uses synthetic data and requires no music server.

```bash
./gradlew connectedDebugAndroidTest -PcaimackIsolatedUiTests=true -Pandroid.testInstrumentationRunnerArguments.class=app.caimack.ui.LargeLibraryPerformanceTest
adb logcat -d -s CaimackPerf:I
```

Each run reports median main-thread CPU time in microseconds across 15 samples
after five warm-ups. The queue tests update one title and reverse the order of
10,000 tracks. The other timings cover a play/pause button update and a 20-folder
scroll jump in a library of 10,000 albums across 500 folders. These UI samples
include Compose test synchronization.

When ART exposes its allocation counter, the queue tests also report mean
managed bytes allocated per update over 20 updates. The counter includes all
threads in the process and test overhead. It does not measure retained heap size.

Compare several runs on the same device with the same build type and screen
settings. The timings are diagnostic. Use frame traces on a physical device
to assess smoothness during continuous gestures.

## Production builds and shared contracts

Build the web standalone output with `npm run build --prefix frontend`. It
expects a same-origin API proxy in production. Build the Rust binary with
`(cd backend && cargo build --release --locked --bin caimack)`.
The server's [Compose source build](server-manager.md#configure-compose-by-hand)
packages both components and the runtime media tools.

Add a new numbered migration instead of editing a deployed migration. Refresh
the checked SQL metadata for changed compile-time queries. Read the
[database guide](../db/README.md) for the application migrator and legacy schema
checks. For API changes, check the [client contracts](api.md) and update all
affected clients in the same change.

See [architecture](architecture.md) for the component boundaries and the
content lifecycle.
