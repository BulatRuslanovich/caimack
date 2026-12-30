# Local sync tests

Use Node 24, the installed Desktop dependencies, Docker Compose and a disposable
Android emulator. Run these commands from the repository root in a fresh
PowerShell session. The fixture has no authentication. Keep its ports on
loopback and run one client at a time.

## Start the fixture

```powershell
$env:FIXTURE_HTTP = '28481'
$env:FIXTURE_HTTPS = '58444'
$compose = @('compose', '-p', 'offline-tests', '-f', 'scripts/offline/compose.yaml')
docker @compose up -d
```

Once Caddy has created its local CA, copy its public certificate for the test
clients. The system trust store stays unchanged.

```powershell
$ca = Join-Path ([System.IO.Path]::GetTempPath()) "offline-$([guid]::NewGuid()).crt"
docker @compose cp caddy:/data/caddy/pki/authorities/local/root.crt $ca
```

## Desktop

```powershell
$env:NODE_EXTRA_CA_CERTS = $ca
$env:FIXTURE_URL = 'https://localhost:58444'
node scripts/offline/transport.mjs
node scripts/offline/desktop.mjs
$env:FIXTURE_URL = 'http://127.0.0.1:28481'
node scripts/offline/desktop.mjs
```

## Android

Point `ANDROID_SERIAL` at the emulator. Enable unmetered Wi-Fi and disable VPN.
The HTTPS test preserves the isolated library for the playback check in a new
process. Run the latter with airplane mode on and Wi-Fi off.

```powershell
$root = [Convert]::ToBase64String([IO.File]::ReadAllBytes($ca))
adb reverse tcp:58444 tcp:58444
Push-Location android
.\gradlew.bat installDebug installDebugAndroidTest -PcaimackIsolatedUiTests=true
Pop-Location
$runner = 'app.caimack.uitest.test/androidx.test.runner.AndroidJUnitRunner'
$test = 'app.caimack.sync.OfflineTrafficDeviceTest#measuresLibraryTransfers'
adb shell am instrument -w -e class $test -e offlineTraffic plain -e idlePasses 96 $runner
adb shell am instrument -w -e class $test -e offlineTraffic https -e offlineFixtureCa $root -e idlePasses 96 -e offlinePlayback true $runner
adb shell am force-stop app.caimack.uitest
$reopen = 'app.caimack.sync.OfflineTrafficDeviceTest#playsAfterProcessRestartInAirplaneMode'
try {
    adb shell 'cmd connectivity airplane-mode enable; svc wifi disable'
    adb shell am instrument -w -e class $reopen -e restoreOffline true $runner
} finally {
    adb shell 'cmd connectivity airplane-mode disable; svc wifi enable'
}
adb reverse --remove tcp:58444
```

For the optional metered Wi-Fi check, deny LAN access to the isolated package
on API 37, mark Wi-Fi as metered and run
`OfflineTrafficDeviceTest#meteredHttpsOnlySendsPendingActionsWithoutLocalPermission`
with `-e meteredFixture true -e offlineFixtureCa $root`. Restore both settings
afterwards.

## Stop the fixture

```powershell
docker @compose down -v
Remove-Item -LiteralPath $ca
```
