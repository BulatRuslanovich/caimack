# Releases

A version tag starts the [Release workflow](../.github/workflows/android-release.yml).
Stable tags of the form `vX.Y.Z` release apps and images. Prerelease tags
such as `v1.2.3-rc.1` run the checks and publish images only.
Run the release script from the repository root with Node.js and Git and a clean
checkout. Commit the application changes before creating the release.

## Prepare and push a tag

Replace `X.Y.Z` with the next version. Preview the changes before creating the
version commit and tag.

```bash
node scripts/release/release.mjs X.Y.Z --check
```

Once you have reviewed the changes, create the version commit and tag.

```bash
node scripts/release/release.mjs X.Y.Z
```

The script synchronizes the frontend and desktop packages and their lockfiles
with the Rust workspace and Cargo lockfile. Android reads the version from the
frontend package. Each number in `X.Y.Z` must be between 0 and 99. Android's
numeric version code includes an offset so `1.0.0` can update installs from the
earlier `2.4.0` builds.

If the version is already set and the tag is absent, the script tags the current
commit. It leaves existing tags in place. To publish, push the commit and tag
explicitly.

```bash
git push origin HEAD
git push origin vX.Y.Z
```

To check a prepared checkout, including a detached tag, run the following
read-only command from the project root. Both tag pushes and manual retries
check the six Web, Desktop and Rust manifests and lockfiles in the tagged
commit. Android takes its version from `frontend/package.json`.
For a prerelease such as `v1.2.3-rc.1`, the manifests and lockfiles must
contain the numeric version `1.2.3`.

```bash
node scripts/release/release.mjs X.Y.Z --verify
```

## Release checks

The workflow resolves the tag to a commit and runs the full
[component checks](../.github/workflows/checks.yml) on that commit. This
works even if the branch CI is still running or checked only a subset.
The release requires a successful **CI Complete** for the same SHA.
The website is built without deployment.

When Desktop packages are requested, Desktop CI builds the renderer once.
Windows and Linux download the same artifact for the verified commit. It
expires after seven days. Rerun the whole workflow if it has expired.
Packaging checks the versioned filenames of two Windows and four Linux
packages and keeps them as Actions artifacts for 30 days.

For stable tags, Desktop packaging runs alongside Android Media3 tests.
The signed APK build waits for Media3. Both app builds must succeed before
image publication starts. The GitHub Release and Telegram delivery wait
for all images. The workflow rechecks the tag before publishing.

If a check fails, inspect the failed job first. Retry transient errors
from the original run. If the source needs fixing, release a new version.
The [manual app retry](android-release.md#retry-a-release-after-a-ci-fix)
verifies the existing tag again and leaves registry images untouched.

## Where artifacts appear

| Workflow | Artifacts |
| --- | --- |
| [Images](../.github/workflows/images.yml) | API, web, MERT CUDA, and MERT ROCm images in GHCR. Branch pushes do not publish images. |
| [Release](../.github/workflows/android-release.yml) | Signed ARM64 APK and staged [desktop packages](desktop.md#releases) attached to the GitHub Release. APK delivery also uses the configured Telegram group. |

For example, a stable image tag `v1.2.3` publishes `1.2.3`, `1.2`, `latest`, and
a commit SHA tag. Prerelease tags do not update `latest`. Set
`CAIMACK_VERSION=1.2.3` to pin an installation to that image release. Wait for
the workflow to finish before deploying the tag.

## Release notes

[GitHub Releases](https://github.com/BulatRuslanovich/caimack/releases) holds
the published release history. Use the preview command below for changes after the last stable tag. Review
breaking changes, configuration changes and required upgrade steps before
publishing or deploying a version.

GitHub release descriptions are generated from the commits since the highest
earlier stable tag in the release's history. Use Conventional Commit subjects
such as `feat(search): add genre filters` and `fix(android): restore playback`
to put entries under **New features** and **Bug fixes**. The notes also group
breaking changes (`!` or a `BREAKING CHANGE:` footer), performance, refactoring,
documentation, maintenance and other changes. Counts reflect listed changes
after filtering. Each short SHA links to the full commit on GitHub. A summarized
pull request links to its merge commit. Refactoring, maintenance and other
changes are collapsible, with the first section always visible.
A comparison link opens the full
changelog. Descriptions already saved in GitHub are kept on retry, including
notes written in a draft.

Preview the notes from a checkout with full history and tags. Pass `HEAD` for
the upcoming release or an existing tag such as `v1.2.3`.

```bash
python scripts/release/release_notes.py HEAD --repository BulatRuslanovich/caimack
```

## When images rebuild

The [image planner](../scripts/release/image-plan.mjs) compares inputs with the previous
stable release reachable from the tag. Backend inputs include migrations.
The API and Web embed the version at build time, so a version bump rebuilds
both images. CUDA and ROCm share the MERT runtime inputs (Dockerfile,
`.dockerignore`, model and service). Benchmark and test changes alone leave
the runtime images unchanged.

When the inputs match and the previous image is available in the registry, the
workflow applies the new release tags to that digest, retaining its build
version and source link. It builds fresh images on the first release, after image
workflow changes, or when a previous image is unavailable.

## Script locations

When updating local automation, use `scripts/release/` for `release.mjs`,
`image-plan.mjs` and the Python release helpers. The Pages builder and
requirements are under `scripts/pages/`. Run commands from the repository
root. The Node and Python tests share `tests/`.

## Validate release tooling

```bash
node --test tests/*.test.mjs
python -m unittest discover -s tests
```

See [Android release automation](android-release.md) for signing and update
configuration, publication tests, and how to retry an existing tag.
