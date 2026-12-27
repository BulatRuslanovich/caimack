# Configuration

Find the file used by your deployment, then check the default and constraints
below. Press `/` to look up a setting by name, such as `MUSIC_LIBRARY_PATH`.
For preferences in the player, see [app settings](settings.md).

## Which settings apply?

| How you start Caimack | Configuration and precedence |
| --- | --- |
| `make backend` or `cd backend && cargo run` | Process variables win over `backend/.env`. The API reads only `.env` in the working directory. Missing values use native defaults. |
| `docker compose` in the project root | The shell overrides the root `.env` for interpolation. Use `--env-file PATH` to select another file. Only keys mapped by the Compose files reach each service. |
| `./caimack.sh` | The manager reads the root `.env` for its own choices, including `COMPOSE_FILE`, and passes that file to Compose. Unset conflicting exported variables before deployment. |
| Backend CI | The workflow supplies `DATABASE_URL` for disposable PostgreSQL. Cargo uses checked-in SQL metadata. Neither local file is required. |

For a deployment, use [the root template](../.env.example) or run the
[installer](server-manager.md). For native development, copy only the
[backend template](../backend/.env.example). Keep the two sets of credentials
independent. Compose constructs `DATABASE_URL` from `POSTGRES_*` and sets
`LISTEN_ADDR` and `STORAGE_ROOT` inside the container. A native process takes
these values directly. Relative paths in native settings start at the working
directory.

## Upgrade notes

- Caimack no longer queries the Better Lyrics API for TTML or QQ lyrics.
  Old `BETTER_LYRICS_API_KEY` settings are ignored and can be removed.
  Existing lyrics and timing data remain readable.
- HLS now runs on demand for all installations. Existing AAC variants and
  original files remain available. Remove `HLS_WARMUP` from local settings
  and custom Compose overrides when convenient. Old values are ignored.
  If you enabled it, a first play can now wait for encoding or use the
  original while the requested quality is prepared.
- Keep existing files, JWT secrets, PostgreSQL volumes and storage paths.
  If a native command previously found a parent `.env`, run it from the
  directory containing its intended configuration or copy its native settings
  to `backend/.env`. A malformed local file now stops startup.
- New development setups store media under `backend/storage`. Existing
  `STORAGE_ROOT=../storage` still works. Avoid pointing two databases at the
  same writable storage.
- The optional Spotify browser was removed. `MUSIC_SPOTIFY_BROWSER_ENABLED`
  and `MUSIC_CHROMIUM` are ignored and can be deleted. Public embeds still
  work. Large playlists can be partial even if the old browser could complete
  them. Existing imports are unchanged.
- Production Compose filenames and saved `COMPOSE_FILE` lists stay valid.
  If adopting the manager for a manual source build, set
  `COMPOSE_FILE=docker-compose.yml` and keep any custom overrides.
  See [development](development.md) for the relocated MERT helpers.
- Docker builds exclude local `.env*` files in both application directories.
  If a custom frontend build relied on one, pass its build settings explicitly.
  Compose provides `CAIMACK_SOURCE_URL` at build time and `BACKEND_INTERNAL_URL`
  at runtime.

To pass an unmapped native setting to a container, add it to
`services.backend.environment` in an override. Apply changes with
`./caimack.sh start` or `up -d` using the same Compose files. Keep environment
files and backups private.

## Compose and manager

Only the entries marked required need values for a base deployment. Boolean
settings use `true` or `false`. Relative mount paths are based on the deployment
directory.

### Hostname, ports and images

| Variable | Default | Meaning and constraints |
| --- | --- | --- |
| `PUBLIC_DOMAIN` | Required | Hostname for Caddy. Replace the example hostname. |
| `HTTP_PORT`, `HTTPS_PORT` | `80`, `443` | Published Caddy ports. HTTPS also publishes UDP. |
| `BACKEND_PORT` | `8080` | Host loopback port. The container always listens on 8080 in the base stack. |
| `CAIMACK_VERSION` | `latest` | GHCR image tag for image deployments, e.g. `1.3.0`. Use a matching release checkout to keep deployment files in sync. |
| `COMPOSE_PROJECT_NAME` | `music-streaming` | Compose project for the deployment. Changing it selects different containers and named volumes. |
| `COMPOSE_FILE` | Manager uses base + image override | Colon-separated file list for the manager. It saves the selected build and MERT overrides here. |
| `CAIMACK_SOURCE_URL` | Upstream repository | HTTP(S) source URL embedded in a locally built web image. |

### Database and sign-in

| Variable | Default | Meaning and constraints |
| --- | --- | --- |
| `POSTGRES_USER`, `POSTGRES_DB` | `music`, `music` | Initial database role and database. |
| `POSTGRES_PASSWORD` | Required | Initial database password. Use a URL-safe secret such as hex because Compose interpolates it into `DATABASE_URL`. |
| `OWNER_USERNAME` | `admin` | Bootstrap owner. The manager accepts 5–20 lowercase letters, digits, dots, underscores or hyphens, starting with a letter or digit. |
| `OWNER_PASSWORD` | Required in Compose | Initial owner password. A native backend can omit it once the owner exists and reset is off. |
| `OWNER_RESET_PASSWORD` | `false` | Set the configured owner's password and revoke sessions at startup. See [password recovery](server-manager.md#owner-and-password-recovery). |
| `JWT_SIGNING_KEY` | Required | Secret of at least 32 bytes. Keep it stable to preserve access token validation across restarts. |
| `JWT_ACCESS_TOKEN_MINUTES`, `JWT_REFRESH_TOKEN_DAYS` | `10`, `30` | Positive integer token lifetimes. |

PostgreSQL initialization values apply to an empty volume. Editing them in
`.env` does not change existing roles, passwords or database names.

### Music and storage

| Variable | Default | Meaning and constraints |
| --- | --- | --- |
| `MUSIC_LIBRARY_PATH` | `./library` | Existing music mounted at `/storage/library`. |
| `MUSIC_LIBRARY_ACCESS` | `ro` | Use `rw` for mutating source files. |
| `MUSIC_STORAGE_PATH` | `./storage` | Writable application storage mounted at `/storage`. |
| `AUDIOBOOKS_PATH` | `./audiobooks` | Host audiobook directory mounted at `/storage/audiobooks`. |
| `PUID`, `PGID` | `1000`, `1000` | Numeric UID and GID for the API and MERT. Grant directory traversal and file read access on the music mount, plus write access where needed. |
| `LIBRARY_SCAN_INTERVAL_MINUTES` | `60` | Nonnegative integer. `0` keeps startup and manual scans and disables recurring scans. |
| `RENAME_MUSIC_FILES`, `EXPORT_MUSIC_METADATA` | `false` | Independently enable [changes to music files](library-files.md). |
| `MAX_UPLOAD_BODY_BYTES` | `268435456` | Caddy request size limit in bytes. Audiobook upload routes use a separate fixed 2 GiB proxy limit. |

### Processing and logs

| Variable | Default | Meaning and constraints |
| --- | --- | --- |
| `DATABASE_MAX_CONNECTIONS` | `40` | Positive integer limit for the API's SQLx pool. |
| `HLS_MIN_FREE_MIB` | `1024` | Free space to preserve on the filesystem containing `STORAGE_ROOT/hls`. Use a nonnegative integer in MiB. |
| `BACKGROUND_HEAVY_JOBS` | Half available CPU threads, bounded to 1–4 | Shared analysis/FFmpeg concurrency. Explicit integers are clamped to 1–16. |
| `RUST_LOG` | `info` | Level or tracing filter directives. |
| `LOG_FORMAT` | `text` | `text` or `json`, passed to API, migrator and MERT. |

One HLS worker creates variants on playback requests and checks available
space before each encode. The reserve is a threshold, so the cache can grow while
there is room. Space checks during encoding run once a second. For a strict
size limit, mount a separate volume at `/storage/hls` and set a reserve smaller
than that volume.

When space runs low, playback requests can reclaim
space from old completed variants, starting with the least recently used.
Cleanup skips open files, temporary directories and variants used in the last
15 minutes. A sweep considers up to 128 candidates at most once every 30
seconds. If space is still insufficient, HLS creation waits for a new request.
Original streams and existing renditions remain available.

### Memory and PostgreSQL limits

| Variable | Default | Meaning |
| --- | --- | --- |
| `POSTGRES_MEMORY_LIMIT`, `BACKEND_MEMORY_LIMIT`, `FRONTEND_MEMORY_LIMIT` | `1g`, `1g`, `512m` | Compose memory limits. |
| `POSTGRES_SHARED_BUFFERS`, `POSTGRES_EFFECTIVE_CACHE_SIZE` | `256MB`, `1536MB` | PostgreSQL cache allocation and planner cache estimate. |
| `POSTGRES_WORK_MEM`, `POSTGRES_MAINTENANCE_WORK_MEM` | `32MB`, `256MB` | Per-operation and maintenance memory settings. |
| `POSTGRES_TEMP_FILE_LIMIT`, `POSTGRES_MAX_WAL_SIZE` | `4GB`, `2GB` | Temporary file limit and WAL checkpoint threshold. |

## Optional LAN HTTP

| Variable | Default | Meaning |
| --- | --- | --- |
| `LAN_HTTP_HOST` | Required by `compose.lan.yml` | Private, loopback or link-local IPv4 address for the HTTP site and its cookie policy. |
| `LAN_HTTP_CIDR` | Required by `compose.lan.yml` | Allowed client subnet in CIDR notation. |
| `LAN_HTTP_PORT` | `8082` | Published port for the LAN endpoint. |

See [local HTTP setup](android-local-http.md#enable-the-lan-endpoint-on-the-server).

## Optional MERT

| Variable | Default | Meaning and constraints |
| --- | --- | --- |
| `MERT_GPU_BACKEND` | `auto` | Manager selection. Also accepts `nvidia` and `amd`. |
| `MERT_KFD_GID`, `MERT_RENDER_GID` | Required for AMD | Numeric host device group IDs. The manager can discover them locally. |
| `MERT_CACHE_PATH` | `./storage/models/mert` | Writable cache for downloaded weights. |
| `MERT_MEMORY_LIMIT` | `4g` | Container system RAM limit. GPU memory is managed by the worker process. |
| `MERT_IDLE_TIMEOUT_SECONDS` | `300` | Idle time before worker exit. `0` keeps the loaded worker resident. |
| `MERT_LOAD_TIMEOUT_SECONDS` | `1800` | Startup limit including the initial download. |
| `MERT_INFERENCE_TIMEOUT_SECONDS` | `90` | Per-request worker limit. Keep below the API's 120-second HTTP timeout. |
| `MERT_LOG_LEVEL` | `INFO` | `DEBUG`, `INFO`, `WARNING`, `ERROR` or `CRITICAL`. |

Use positive load and inference timeouts. Keep a nonzero idle timeout above
the backend's normal 30-second retry interval. See [MERT](mert.md) for enabling
the Compose overlay, GPU requirements and the worker lifecycle.

## Native backend and web development

The Rust [configuration loader](../backend/crates/app/src/config.rs) defines
the native defaults below. Shared settings such as the JWT key, owner and scan
parameters keep the meanings above.

| Variable | Native default | Meaning and constraints |
| --- | --- | --- |
| `APP_ENV` | `production` | `production` or `development`. The latter permits non-secure session cookies. |
| `LISTEN_ADDR` | `0.0.0.0:8080` | Socket address. The development example uses `127.0.0.1:5199`. |
| `DATABASE_URL` | Required | PostgreSQL connection URL, also required by `caimack migrate`. |
| `STORAGE_ROOT` | `/storage` | Writable root with `music`, `covers`, `library` and `audiobooks` subdirectories. |
| `TRUSTED_PROXIES` | Loopback and RFC 1918 IPv4 ranges | Comma-separated CIDR networks whose forwarding headers the API can trust. Restrict to actual proxy networks when exposing a custom topology. |
| `RECOMMENDATIONS_ENABLED` | `false` | Enables recommendation routes and the embedding pipeline. Compose controls it through the recommendation overlay. |
| `MERT_URL` | `http://127.0.0.1:8090` | HTTP(S) URL for an enabled native API. Compose sets `http://mert:8090`. |
| `LRCLIB_BASE_URL`, `DEEZER_BASE_URL` | `https://lrclib.net`, `https://api.deezer.com` | Optional nonempty provider URL overrides. |
| `YANDEX_MUSIC_BASE_URL`, `YANDEX_MUSIC_CLIENT`, `YANDEX_MUSIC_SIGN_KEY` | Built-in Yandex endpoint, client identifier and protocol signing value | Optional nonempty provider overrides. Normal setup uses the provider defaults and connects a user token in the app. |
| `MUSIC_EXTRACTOR` | `yt-dlp` | Executable path for provider imports. |
| `NO_COLOR` | Unset | If present, disables colour in backend text logs. |
| `BACKEND_INTERNAL_URL` | `http://127.0.0.1:5199` | Backend target for the Next.js development proxy. The base Compose frontend container sets its internal backend address. |
| `NEXT_DISABLE_API_PROXY` | Unset | Set to `1` to disable Next.js development rewrites to the backend. |
