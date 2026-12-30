#!/usr/bin/env python3

# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (c) 2026 Bulat Ruslanovich

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import sys
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


class PublishError(Exception):
    pass

# INFO: Validate the tag, and convert "v1.2.3" -> (1, 2, 3)
def version(tag: str) -> tuple[int, ...] | None:
    if not re.fullmatch(r"v(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)", tag):
        return None

    return tuple(map(int, tag[1:].split(".")))


class GitHub:
    def __init__(self, repository: str, token: str):
        self.repository = repository
        self.token = token

    # INFO: Universal func for Github API
    def request(self, method: str, path: str, data=None, *, upload=False):
        host = "uploads.github.com" if upload else "api.github.com"

        body = data if upload else json.dumps(data).encode() if data is not None else None

        request = Request(
            f"https://{host}/repos/{self.repository}/{path}",
            method=method,
            data=body,
            headers={
                "Authorization": f"Bearer {self.token}",
                "Accept": "application/vnd.github+json",
                "User-Agent": "Caimack-Android-Release",
                "Content-Type": "application/vnd.android.package-archive" if upload else "application/json",
            },
        )

        try:
            with urlopen(request, timeout=180) as response:
                return None if response.status == 204 else json.load(response)

        except HTTPError as error:
            status = error.code
            error.close()

            if method == "GET" and status == 404:
                return None

            raise PublishError(f"GitHub rejected {method} {path} (HTTP {status}).") from None

        except (URLError, TimeoutError, OSError):
            raise PublishError("GitHub connection failed. The release can be retried manually.") from None

        except (ValueError, UnicodeError):
            raise PublishError("GitHub returned an invalid JSON response.") from None


def positive_id(value) -> int:
    if type(value) is not int or value <= 0:
        raise PublishError("GitHub returned an invalid release or asset ID.")
    return value


def ready(asset, name: str, size: int, digest: str) -> bool:
    return (
        isinstance(asset, dict) and asset.get("name") == name and asset.get("state") == "uploaded"
        and asset.get("size") == size and asset.get("digest") == digest
    )


def publish(apk: Path, tag: str, repository: str, github: GitHub, release_id: int | None = None,
            desktop: Path | None = None) -> str:
    target = version(tag)

    if target is None or not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
        raise PublishError("Expected a stable vX.Y.Z tag and a GitHub owner/repository.")

    name = f"caimack-{tag}-arm64.apk"

    if not apk.is_file() or apk.name != name or apk.stat().st_size == 0:
        raise PublishError(f"Expected the verified release APK named {name}.")

    release_path = f"releases/{positive_id(release_id)}" if release_id is not None else f"releases/tags/{tag}"
    release = github.request("GET", release_path)

    if release is None and release_id is None:
        release = github.request("POST", "releases", {
            "tag_name": tag,
            "name": f"Caimack {tag[1:]}",
            "draft": True,
            "prerelease": False,
            "generate_release_notes": True,
        })

    if not isinstance(release, dict) or release.get("tag_name") != tag or release.get("prerelease"):
        raise PublishError("GitHub returned an unexpected release.")

    release_id = positive_id(release.get("id"))

    assets = {asset["name"]: asset for asset in release.get("assets", [])}
    if desktop is not None:
        # Each packaging job has already checked exact versioned filenames.
        packages = {path.name for path in desktop.rglob("*") if path.is_file() and path.stat().st_size}
        if len(packages) != 6 or any(
            assets.get(package, {}).get("state") != "uploaded" or not assets[package].get("size")
            for package in packages
        ):
            raise PublishError("GitHub has not confirmed all six Desktop packages.")

    content = apk.read_bytes()
    digest = "sha256:" + hashlib.sha256(content).hexdigest()

    existing = assets.get(name)
    if not ready(existing, name, len(content), digest):
        staged_name = f"{name}.uploading"
        staged = assets.get(staged_name)
        if staged is not None:
            github.request("DELETE", f"releases/assets/{positive_id(staged.get('id'))}")

        upload_name = staged_name if existing is not None else name
        uploaded = github.request("POST", f"releases/{release_id}/assets?{urlencode({'name': upload_name})}", content, upload=True)

        if not ready(uploaded, upload_name, len(content), digest):
            raise PublishError("GitHub did not confirm the APK upload. The draft was not published.")

        if existing is not None:
            github.request("DELETE", f"releases/assets/{positive_id(existing.get('id'))}")
            renamed = github.request("PATCH", f"releases/assets/{positive_id(uploaded.get('id'))}", {"name": name})
            if not ready(renamed, name, len(content), digest):
                raise PublishError("Could not finalize the replacement APK. Retry the workflow.")

    if release.get("draft"):
        latest = github.request("GET", "releases/latest")
        latest_version = version(latest.get("tag_name", "")) if isinstance(latest, dict) else None
        make_latest = latest is None or (latest_version is not None and target >= latest_version)

        published = github.request("PATCH", f"releases/{release_id}", {"draft": False, "make_latest": str(make_latest).lower()})
        if not isinstance(published, dict) or published.get("draft") is not False:
            raise PublishError("GitHub did not confirm publication of the release.")
    return f"https://github.com/{repository}/releases/tag/{tag}"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--repository", required=True)
    parser.add_argument("--release-id", type=int)
    parser.add_argument("--desktop", type=Path)
    args = parser.parse_args()
    token = os.environ.get("GH_TOKEN", "")

    if not token:
        print("APK publication failed: GH_TOKEN is missing.", file=sys.stderr)
        return 1

    try:
        url = publish(args.apk, args.tag, args.repository, GitHub(args.repository, token), args.release_id, args.desktop)
    except (PublishError, OSError) as error:
        print(f"APK publication failed: {error if isinstance(error, PublishError) else 'Could not read the APK.'}", file=sys.stderr)
        return 1

    print(f"Android release ready: {url}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
