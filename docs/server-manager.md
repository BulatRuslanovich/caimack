# Server manager

Run `./caimack.sh` in your deployment directory to install Caimack or open the
server console. For your first installation, follow [the quick start](README.md).
Use this guide to pin a version, manage Compose yourself or recover access.

## Requirements

The release workflow targets the default Linux x86-64 runner and publishes
images without a multi-platform matrix. The backend Dockerfile has an ARM64
build path, but there is no end-to-end ARM64 release build in CI. Use Docker
Compose with support for `!reset` and BuildKit additional contexts for source
builds. Bash, standard Unix tools and Docker daemon access are required. The
standalone manager also needs curl and access to GitHub and GHCR.

The baseline container memory limits total 2.5 GiB for PostgreSQL, API and web.
Budget additional memory for Docker, Caddy and the host. There is no measured
minimum RAM or CPU specification. Allow disk space for the source audio,
uploads, database, Docker images and generated stream cache. The default stack
runs without MERT or GPU drivers.

## Getting started

Point a DNS hostname at the server and allow inbound TCP 80 and 443, including
router forwarding if applicable. UDP 443 is used for HTTP/3. Have the absolute
path to your music folder ready. From a repository checkout, start the installer.

```bash
./caimack.sh
```

For a standalone install, download the manager into an empty deployment
directory. Replace `vX.Y.Z` with the release tag you want.

```bash
mkdir caimack && cd caimack
curl -fL https://raw.githubusercontent.com/BulatRuslanovich/caimack/vX.Y.Z/caimack.sh -o caimack.sh
chmod +x caimack.sh
./caimack.sh install --version vX.Y.Z
```

The manager downloads missing deployment files from the matching tag. It
creates `.env`, generates database and JWT secrets, then pulls the images and
waits for the deployment to become healthy. Recommendations start disabled.
The interactive installer displays the initial owner credentials. In automation,
`--yes` generates and stores them in `.env` without printing them to the log.

### Install without prompts

```bash
./caimack.sh install --domain music.example.com --library /srv/music --owner admin --yes
```

Open the configured HTTPS address and sign in as the owner. Use **Upload**
to add audio or start a scan and **Users** to create invitations. The music
mount is read-only by default. [File naming and metadata export](library-files.md)
require explicit write access. An existing `.env` is never replaced by a second
installation. Relative paths are resolved from the manager's directory.

### Configure Compose by hand

From a checkout of the intended release, create `.env` from
[`.env.example`](../.env.example). If setting up a new deployment, use
`umask 077` before copying the example.

Set `PUBLIC_DOMAIN`, `POSTGRES_PASSWORD`, `JWT_SIGNING_KEY` and
`OWNER_PASSWORD`. Generate independent secrets with `openssl rand -hex 32`
for PostgreSQL and `openssl rand -base64 48` for JWT. Set `MUSIC_LIBRARY_PATH`
to your music directory. See the [configuration reference](configuration.md)
for defaults and constraints.

The override uses `ghcr.io/bulatruslanovich/caimack-backend` for `backend`
and `migrate`, and `ghcr.io/bulatruslanovich/caimack-frontend` for `frontend`.
Start the deployment.

```bash
docker compose -f docker-compose.yml -f docker-compose.images.yml up -d
```

To update a manual image deployment, run `docker compose pull` and
`docker compose up -d` with the same files and overrides. For a source build,
omit the image override and use `docker compose up -d --build`. The manager
offers the same source-build option through `./caimack.sh install --build`.
Update the full checkout before rebuilding. Source builds use `backend/`,
`frontend/` and `db/migrations/`. Enabling recommendations from source also
requires the new `mert/` directory. Image deployments need no source directories.

When switching from manual commands to the manager, save the files you
used in the root `.env`. For a source build, set `COMPOSE_FILE=docker-compose.yml`
and append any overrides separated by colons. Without this setting the
manager selects the base and image files and pulls the published images.
Plain `docker compose` without `-f` or `COMPOSE_FILE` uses the base file alone.

### Library scans

Caimack scans the music folder every hour by default. Set
`LIBRARY_SCAN_INTERVAL_MINUTES=0` to turn off the recurring scan and use
**Upload** to start a scan manually. A missing file is retained in the
catalog for 30 days. Moving the same file preserves its track, likes, and
listening history.

## Server console

Run `./caimack.sh` again to see container health and manage the installation.
Use the arrow keys and Enter to select an action, `g` to refresh and `q` to quit.
A non-interactive run without arguments prints status. Use
`./caimack.sh --help` for scriptable commands.

## Updates and lifecycle

Take a [database and filesystem backup](operations.md#back-up-before-updating)
and read the target [release notes](releases.md#release-notes) first.

Choose the command for the action you want. Replace the example version
with the tag you intend to run.

| Action | Command |
| --- | --- |
| Update within the configured version | `./caimack.sh update` |
| Pin a release | `./caimack.sh update --version v1.2.3` |
| Follow the latest images | `./caimack.sh update --version latest` |
| Start, stop or restart | `./caimack.sh start`, `./caimack.sh stop` or `./caimack.sh restart` |
| Check container health | `./caimack.sh status` |
| Follow API logs | `./caimack.sh logs backend -f` |
| Check Docker, Compose and GPU access | `./caimack.sh doctor` |

See [diagnostics](operations.md#logs-and-request-ids) for log filters.

`update` pulls new images and recreates changed containers. A pinned version stays
pinned unless another version is supplied. In a standalone, utility-managed
installation it also refreshes deployment files from the matching release. In a
Git checkout, runtime files remain managed by Git until `self-update` is explicitly
requested. Existing secrets, custom environment keys and music are retained.
Source-based installs use `install --build`, require a full checkout and continue
to build their local sources when updating. Pull source changes with Git first.

`self-update` downloads the manager and deployment files into a private staging
directory and checks Bash syntax. For an existing deployment it also validates
the NVIDIA, AMD and [LAN HTTP](android-local-http.md) Compose configurations.
It then backs up `.env` and the deployment files before applying the update.
Keep local changes in a separate Compose override listed in `COMPOSE_FILE`.
The manager preserves that list when toggling recommendations.

For deployment files, `latest` resolves to the highest stable `vX.Y.Z` in
the first page of the repository's tag listing. For images it uses the GHCR
`latest` tag. Wait for image publishing before deploying a new version.
Use an exact tag when deployment files and images need to move together.

## Owner and password recovery

To recover access to the configured owner account, run a one-time reset.
It revokes the owner's active sessions.

```bash
./caimack.sh reset once
```

| Other actions | Command |
| --- | --- |
| Show the credentials saved in `.env` | `./caimack.sh credentials` |
| Assign a new owner and set a password | `./caimack.sh owner --owner new_owner` |
| Disable persistent password reset | `./caimack.sh reset off` |
| Reset the password and revoke sessions on every startup | `./caimack.sh reset on` |

`owner` selects the configured owner account and sets a new password. An existing
account is promoted to administrator. A missing account is created. The previous
account keeps its original name and permissions.
Adjust its permissions in the application's Users page if needed.

Passwords are entered with hidden input and confirmation. Enter generates a
password. `--yes` generates one automatically. Passwords cannot be supplied as
command-line arguments. `.env` and configuration backups use private permissions.
The value shown by `credentials` may be outdated if the password changed in the app.

`reset once` and `owner` recreate the backend to apply the reset and revoke
sessions, then recreate it again with reset disabled. If the action fails,
the manager attempts to disarm reset and recreate the backend before exiting.
If Docker remains unavailable, run `reset off` when it recovers.

`reset on` deliberately leaves `OWNER_RESET_PASSWORD=true`. **Every backend
startup restores the configured password and revokes the owner's sessions**.
The dashboard marks this state as `ARMED`. Use `reset off` to disarm it.

## HTTPS and reverse proxies

The bundled [Caddyfile](../deploy/Caddyfile) sends `/api/*` and `/health`
to the API and other paths to Next.js. The backend's host port binds to
loopback and PostgreSQL has no published host port. Use the same HTTPS origin
for the UI and API. For a custom proxy, preserve the public Host and scheme,
forward byte ranges and avoid buffering the playback event streams. Set its
upload limit to accommodate the intended uploads and configure trusted proxy
addresses if overriding the bundled topology. See [API conventions](api.md)
and [configuration](configuration.md).

Changing published ports does not change the default public ACME challenge
ports. If another proxy owns them, terminate HTTPS there or forward traffic
appropriately using your own deployment override. For an optional extra LAN
listener, follow the [local HTTP setup](android-local-http.md#enable-the-lan-endpoint-on-the-server).

See [backup, recovery and diagnostics](operations.md) before upgrading or
removing a deployment.
