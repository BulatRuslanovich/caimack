# Optional local HTTP

For a server with HTTPS, enter its usual address. To connect to a separate
HTTP endpoint on a trusted home network, first [configure the server](#enable-the-lan-endpoint-on-the-server),
then allow that connection on the phone.

## Connect to a local HTTP endpoint

1. Open the connection settings on the sign-in screen or in **Settings → Account**.
2. Turn on **Allow HTTP on the local network**. The setting is off by default
   and is saved on this device.
3. Enter the full server address, including `http://`, the local IP, and the
   listening port. For the setup below, use `http://192.168.10.5:8082`.

If you leave out the scheme, the app uses HTTPS. On Android 17 and later,
also grant local network permission in Android's app settings.

## Enable the LAN endpoint on the server

Use the [Compose overlay](../compose.lan.yml) supplied with the deployment.
Set `LAN_HTTP_HOST` to a private, loopback or link-local IPv4
address assigned to the Docker host. Set `LAN_HTTP_CIDR` to the client
subnet. Add the following values to the deployment `.env` and replace them
with your network settings.

```dotenv
LAN_HTTP_HOST=192.168.10.5
LAN_HTTP_CIDR=192.168.10.0/24
LAN_HTTP_PORT=8082
```

Append `compose.lan.yml` to your Compose file list. For a deployment with
published images, the following command is the basic example. Keep any
recommendation or other deployment overrides in the list.

```bash
docker compose -f docker-compose.yml -f docker-compose.images.yml -f compose.lan.yml up -d
```

For a source deployment, omit `docker-compose.images.yml` and add `--build`.
For a manager deployment, append `:compose.lan.yml` to the existing
`COMPOSE_FILE` in `.env` and run `./caimack.sh start`. The standalone manager
downloads both
`compose.lan.yml` and `deploy/Caddyfile.lan`. If an older installation lacks
them, copy both files from its release tag.

Use a frontend built after the [local HTTP compatibility fix](https://github.com/BulatRuslanovich/caimack/commit/0eca0fd499141fcba12bcc1063cf6174a99cadae)
for browser playback and session features. With `v1.3.0` images, use the
source-build workflow to include that fix.

The example endpoint is `http://192.168.10.5:8082`. Compose publishes the
port only on the configured host address. Caddy checks the connecting
IP against the configured subnet. Keep that port on your trusted LAN.
The backend stays in production mode. Only HTTP requests forwarded by a
trusted proxy for the configured LAN address receive cookies without
`Secure`. The regular HTTPS endpoint keeps secure session cookies. Use a
backend built with LAN host support together with this overlay.
If you used the old LAN overlay on port 80, update the saved server address
to include the new LAN port. A different address creates its own offline binding.
To disable LAN HTTP, remove the overlay from the file list and run the
same start or `up -d` command with the remaining files.

## Connection checks

When enabled, HTTP is allowed only to the selected server, whose host must be a
private, loopback or link-local IP literal, or `localhost`. Public IP addresses
and public DNS names are rejected before connection. The actual connected IP is
checked again before HTTP bytes are sent, including after redirects.

TLS certificate and hostname verification are unchanged. HTTPS does not silently
fall back to HTTP, including through redirects. The separate update client always
requires HTTPS and does not receive the music server cookies.

Android allows the underlying cleartext capability so the setting can take effect
without reinstalling the app. Application and network interceptors enforce the
opt-in and local destination restriction for music API calls, audio, downloads
and images. Turning the setting off cancels active music-server requests when that
server uses HTTP. Previously downloaded music remains available.

No build parameter or HTTP allowlist is required. Use HTTPS for public servers.

On Android 17 and later, reaching a local server also requires Android's local
network permission. The app requests it at startup when it has not already
been granted. Review the permission in Android's app settings. The Caimack
switch controls HTTP separately and blocks it immediately when turned off.
