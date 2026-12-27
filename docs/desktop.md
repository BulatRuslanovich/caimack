# Caimack Desktop

Play music from the tray on Windows or Linux. Save a few albums inside
the app with [Downloads](#downloads), or keep your whole collection in
a [folder you can open in another player](#library-synchronization).

## Install and connect

1. Get the installer or portable executable for Windows, or the AppImage,
   Debian package or tarball for Linux, from [GitHub Releases](https://github.com/BulatRuslanovich/caimack/releases).
2. Enter the full server address, including the scheme and any custom port.
   For an HTTP endpoint at home, turn on **Allow HTTP on the local network**
   on the connection screen.
3. Sign in with your existing account. Open an album and play a track to
   check the connection.

The portable Windows executable keeps its profile and individual downloads in
`Caimack Data` beside the executable. Synchronized libraries stay in their
selected folder. Windows may require you to sign in after you move the portable
profile to another machine.

## Downloads

Open a track's menu and choose **Download**. Albums, playlists and artists have
a download button next to the playback controls. Go to **Library → Downloads**
to play local copies, see progress, cancel, retry or remove downloads. The
application keeps metadata, artwork, lyrics and waveforms in the current profile
so downloaded audio remains playable after a restart without the server.
Automatic downloading can retain the daily mix and recent favourites.

## Library synchronization

Choose a folder in **Downloads → Library synchronization**. Enable **Keep a
full offline library**. The default **Local network only** accepts private,
link-local and loopback addresses. **Local network and internet (HTTPS)**
keeps the same address and account and uses the computer’s current connection,
including mobile hotspots. Choose **Manually only** to prevent scheduled
checks, reconnects and new pending actions from starting transfers, even at
home. **Pause** survives a restart. **Sync now** resumes a paused transfer.

For internet sync, update the server and migrate its database first. Use the
final HTTPS origin with a trusted certificate matching its hostname. Redirects
are rejected. Preserve Range, ETag, revision headers and gzip at the proxy.
The bundled Caddy configuration supports this.

Confirm the estimated missing audio and check free space before the first
internet download. Cancel to pause and retain the previous library. Artwork,
temporary files, lyrics and vectors need extra space. The mirror contains
original audio, relative M3U8 playlists, lyrics, artwork and optional tag-only
updates. While running, the app checks roughly every 15 minutes. A check
normally fetches only versions. Personal changes replace the state and update
playlists without downloading the catalog. Interrupted transfers resume from
verified versions. **Check and repair** refreshes metadata and verifies the
audio hashes. Unrelated or manually edited files are preserved.

Each server and account gets its own managed subfolder in the selected folder.
Disabling synchronization keeps the exported originals playable while that
folder is selected. Individual and automatic downloads skip matching exports.
If a file disappears or fails verification, the next access drops it from the
available tracks and the player can use a separate download. Use **Check and
repair** to restore the export.

When you enable sync, an existing individual original can supply the export
without another audio transfer. Caimack checks the file against the server's
SHA-256 digest. The export and private download remain independent so editing
or deleting one leaves the other intact. Allow disk space for both copies.
Compressed HLS downloads cannot supply an original.

The client retains offline actions until the server confirms them and the next
catalog is accepted.
Rejected changes appear in the synchronization settings. Pressing **Pause**
leaves pending changes available for the next run.

## Keep playback and downloads running

Synchronization and downloads run with the window minimized. Enable **Keep
Caimack running in the tray** to continue after closing the window. Use the tray
menu or launch Caimack again to show the window, or choose **Quit** to exit.

## Build and test

Run these commands from the repository root with Node.js 24 or later and npm.

```sh
npm ci --prefix frontend
npm ci --prefix desktop
npm run build --prefix desktop
npm start --prefix desktop
npm test --prefix desktop
npm run test:smoke --prefix desktop
```

`make desktop` installs the project dependencies and builds packages for the
host. On Windows, `make desktop-windows` builds the x64 NSIS installer and
portable executable. On Linux, `make desktop-linux` builds the x86-64 AppImage,
Debian package and tarball. The output directory is `desktop/release`.

On Arch Linux, `make desktop-arch` also builds the native `.pkg.tar.zst` with
`makepkg`. Find it under `desktop/release/arch` and install it with
`sudo pacman -U ./caimack-desktop-VERSION-1-x86_64.pkg.tar.zst` from that directory.
The AppImage supports `--appimage-extract-and-run` if FUSE is unavailable.

## Releases

Pushing a version tag such as `v1.2.3` starts the
[release workflow](../.github/workflows/android-release.yml). It calls the
[desktop build](../.github/workflows/desktop-release.yml), checks both npm
package versions against the tag, and stages the Windows and Linux packages
before publishing the same GitHub Release as the APK. The desktop packages are
also available as workflow artifacts. For a manual rebuild, select **Also build
the desktop packages for this tag** when starting the Android release workflow.
Windows release executables are unsigned.
