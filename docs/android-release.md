# Android releases and in-app updates

To update your phone, open **Settings → Updates → Check for updates**.
See [how the app checks for updates](#android-update-checks) if a new
version is missing.

To publish a build, follow the [release guide](releases.md) to create and push a version tag.
The [Android release workflow](../.github/workflows/android-release.yml)
checks the tag against the app and server versions, runs unit tests, and builds
a signed APK. It verifies the signature, package ID, version name, numeric
version code and ARM64 ABI. It keeps the APK as a workflow artifact for 30 days, publishes the APK and [desktop packages](desktop.md#releases) to
GitHub Releases, then sends the APK to the configured Telegram group.
Manual runs can include desktop packages with `include_desktop`.

## Check playback before tagging

Run **Actions → Android Media3 → Run workflow** on the branch you plan to release.
This only runs tests. It uses a GitHub-hosted Ubuntu runner with an API 37
AOSP emulator and the isolated `app.caimack.uitest` package. Only isolated
builds include x86_64 libraries alongside ARM64. For older ARM64-only tags,
the workflow uses an API 36 Google APIs emulator with ARM translation. The release workflow
runs these tests on the two debug APKs from the Android checks for the same
commit. The test APKs expire after seven days. If they have expired, rerun
the full workflow. A standalone Media3 run builds its own test APKs.

The [test driver](../scripts/release/check_media3.py) runs the queue, Android
Auto and streaming suites through AndroidJUnitRunner. A missing suite, skipped
test, failure or incomplete run blocks the release. To repeat the check on a
local ARM64 device or x86_64 emulator, set `ANDROID_SERIAL` to its adb
serial. Open a Bash shell in the repository root and run the test driver.

```bash
(cd android && ./gradlew -PcaimackIsolatedUiTests=true :app:assembleDebug :app:assembleDebugAndroidTest)
adb install -r -t android/app/build/outputs/apk/debug/app-debug.apk
adb install -r -t android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
python3 scripts/release/check_media3.py
```

## GitHub Releases

The workflow uses the built-in GitHub token with `contents: write`. No additional
release token is needed. The repository must be public for unauthenticated in-app
update checks and downloads.

If the tag has no release, the workflow creates a draft with [release notes from
Git history](releases.md#release-notes), uploads `caimack-vX.Y.Z-arm64.apk`, and
checks the name, upload state, size and SHA-256 digest returned by GitHub.
When Desktop is included, all six packages must also be present, uploaded
and nonempty before publication. You can prepare your own notes
in a draft before pushing the tag. Rebuilding an existing release replaces
its APK attachment when its content differs, uploading the replacement before
removing the old file. Identical uploaded files are reused. If immutable releases
are enabled for your repository, publish a new version to distribute a different APK.
Rebuilding an older tag does not mark it as the latest release ahead of a newer one.

A failed Telegram delivery does not remove the GitHub Release or its APK. A failed
initial APK upload leaves the new release as a draft for a later retry.

## Android update checks

The app checks the latest public GitHub Release when the activity resumes, at most
once every six hours after a successful check. Failed attempts back off for fifteen
minutes. **Settings → Updates → Check for updates** bypasses that interval.
The check uses a separate HTTPS client without music server cookies or credentials.
Only stable numeric versions newer than the installed version and a completed,
nonempty ARM64 APK attachment for that exact tag and repository are offered.

An available update appears in a dismissible banner and remains accessible in
Settings. Dismissal applies to that version only and survives restarts. Cached
updates remain available offline. If the release has no ready APK, the app
marks the check unsuccessful and tries again later.
Drafts and prereleases are not offered.

The release notes dialog opens the APK download in the user's browser. Android
handles installation after download and may ask the user to allow installation
from that browser. The app does not request package installation permission.
Use the original release signing key to allow updates without uninstalling.
Users must install the first APK containing this feature manually. Older APKs
cannot gain an updater until they have been updated once.

By default, builds derive the update repository from the GitHub `CAIMACK_SOURCE_URL`
(or its `caimackSourceUrl` Gradle property). CI explicitly sets
`CAIMACK_UPDATE_REPOSITORY` to the repository running the release workflow so forks
check their own releases. You can choose a different repository in a local build
from the `android/` directory.

```bash
./gradlew :app:assembleDebug -PcaimackUpdateRepository=owner/repository
```

Set `CAIMACK_UPDATE_REPOSITORY` or `-PcaimackUpdateRepository=` to an empty value
to disable checks in a custom build. A non-GitHub source URL disables checks unless
an update repository is explicitly configured. Do not embed GitHub access tokens
in the APK for private repositories.

## Retry a release after a CI fix

Commit the corrected workflow to the default branch (`master`). In GitHub, open
**Actions → Release → Run workflow**, select **master** as the workflow
branch, and enter the existing release tag in **release_tag**, for example
`v1.2.3`. No new tag or version bump is required.

The workflow definition comes from the selected branch. The workflow resolves
`refs/tags/<release_tag>` once and runs all component checks on that commit.
Manual runs skip Docker image publication. Version validation, artifact names,
the APK source URL and the Telegram caption use the selected tag and its actual
commit. The normal test, signing, artifact, GitHub Release and Telegram delivery
steps still run. The release tools come from the workflow's own commit and
check the version in all six manifests and lockfiles of the existing tag.

You can start the same workflow with the GitHub CLI.

```bash
gh workflow run android-release.yml --ref master -f release_tag=v1.2.3
```

This creates a new manual run using the corrected workflow. Re-running the old
failed run keeps its original workflow commit. If a previous attempt already
delivered its APK, another successful run sends another copy to the same group.

## Repository secrets

Store the signing and delivery credentials under **Settings → Secrets and variables → Actions → Repository secrets**.

| Secret                      | Value                                                    |
| --------------------------- | -------------------------------------------------------- |
| `CAIMACK_KEYSTORE_BASE64`   | Base64 of the existing release `.jks` / keystore file    |
| `CAIMACK_KEYSTORE_PASSWORD` | Keystore password                                        |
| `CAIMACK_KEY_ALIAS`         | Alias of the signing key                                 |
| `CAIMACK_KEY_PASSWORD`      | Signing key password                                     |
| `TELEGRAM_BOT_TOKEN`        | Token of your bot from `@BotFather`                      |
| `TELEGRAM_CHAT_ID`          | Numeric ID of the target group, such as `-1001234567890` |

Use the same release signing key as existing installations. A different key cannot
update an already installed APK. The keystore is decoded only into the runner's
private temporary directory, never committed or uploaded, and removed at the end.
The release build disables Gradle's configuration cache to keep signing credentials
out of it.

On Linux, use a private temporary file for the encoded keystore. Keep
it outside the repository.

```bash
umask 077
key_file=$(mktemp)
base64 -w 0 /path/to/caimack-release.jks > "$key_file"
printf '%s\n' "$key_file"
```

Paste the contents of the printed file into `CAIMACK_KEYSTORE_BASE64`.
Then remove it with `rm -- "$key_file"` in the same terminal.

In PowerShell, copy the encoded file to the clipboard.

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes('C:\path\caimack-release.jks')) | Set-Clipboard
```

## Sign a local build

Use the original signing key when building an update for an installed APK.
For a new signing identity, generate a key once and keep it private.

```bash
keytool -genkeypair -v -keystore ~/caimack-release.jks -alias caimack \
  -keyalg RSA -keysize 4096 -validity 10000
```

Set the location and credentials in the Git-ignored
`android/keystore.properties` file.

```properties
storeFile=/home/me/caimack-release.jks
storePassword=...
keyAlias=caimack
keyPassword=...
```

Run `make apk` from the repository root to build the signed APK under
`android/app/build/outputs/apk/release/`.

## Telegram group

Create a bot using `@BotFather`, add it to the target group and allow it to send
documents. The bot need not be an administrator if the group's permissions already
allow sending files. Obtain the group's numeric chat ID from the Bot API `getUpdates`
response after sending a command addressed to the bot in the group, or from your
existing bot administration tooling. Keep the token in GitHub Secrets. It is not
part of the repository or the APK.

The sender calls `getChat` to check that the fixed ID is a group or supergroup
before uploading. It never selects another recipient as a fallback. A group
migration to a supergroup may require updating `TELEGRAM_CHAT_ID`.

Messages contain `caimack-v1.2.3-arm64.apk`, the release version, Android/architecture
requirements, commit and source link. The build currently targets ARM64 and Android
13 or newer, matching the Android project's configuration.

Telegram's hosted Bot API accepts documents up to 50 MB. Oversized APKs fail delivery
with an actionable error. The Actions artifact remains available. Network failures
are not retried automatically because an upload may already have succeeded.
Manually rerunning a workflow may send another copy to the same group.

## Validation

The publishing and sender tests use simulated responses from external APIs.
You can run them without publishing a release or sending a message.

```bash
python -m unittest discover -s tests -p 'test_telegram_apk.py'
python -m unittest discover -s tests -p 'test_publish_android_release.py'
```

After configuring secrets, push the next version tag through the existing release
process. Inspect the **Android release** workflow, the APK attachment in GitHub
Releases, and the configured group.
