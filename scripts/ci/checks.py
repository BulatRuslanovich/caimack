# SPDX-License-Identifier: AGPL-3.0-only
"""Plan component checks from a Git range and verify their final job results."""

import json
import os
import re
import subprocess
import sys
from fnmatch import fnmatchcase


WORKFLOWS = ".github/workflows/"
SHARED = (WORKFLOWS + "ci.yml", WORKFLOWS + "checks.yml", "scripts/ci/*")
# API routes and the application modules that own wire types. Internal
# storage, analysis, ranking and database changes stay backend-only.
API_CONTRACT = (
    "backend/crates/api/src/routes/*", "backend/crates/api/src/problem.rs",
    "backend/crates/api/src/extract.rs", "backend/crates/api/src/auth.rs",
    "backend/crates/api/src/client.rs", "backend/crates/api/src/csrf.rs", "backend/crates/api/src/files.rs",
) + tuple("backend/crates/app/src/" + path + ".rs" for path in (
    "audiobooks/mod", "audiobooks/edits", "auth/mod", "auth/invitations", "auth/journal",
    "catalog/albums", "catalog/artists", "catalog/dto", "catalog/edit", "catalog/lyrics",
    "catalog/overview", "catalog/search", "catalog/tracks", "error", "integrations/music/model", "json",
    "library/admin", "library/collection", "library/folders", "library/history", "library/listening",
    "library/listening/year", "library/playlists", "library/settings", "library_scan", "paging", "playback/connect",
    "playback/signals", "recommendations/duplicates", "recommendations/home/mod",
    "recommendations/home/mix", "recommendations/map", "recommendations/mod",
    "recommendations/radio", "recommendations/rules",
    "sync/actions", "sync/manifest", "sync/mod", "sync/revisions", "sync/tags",
    "upload/decision", "upload/mod", "upload/probe",
))
# fnmatchcase matches nested paths too. Renames contribute both the old and new names.
PATHS = {
    "backend": ("backend/*", "db/migrations/*", WORKFLOWS + "backend-ci.yml"),
    "frontend": ("frontend/*", WORKFLOWS + "frontend-ci.yml"),
    # Vite builds the desktop renderer from the web sources and dependencies.
    "desktop": (
        "LICENSE", "desktop/*", "frontend/src/*", "frontend/public/*", "frontend/desktop.html",
        "frontend/postcss.config.*", "frontend/tsconfig.json", "frontend/package*.json",
        WORKFLOWS + "desktop-ci.yml", WORKFLOWS + "desktop-release.yml",
    ),
    "android": ("android/*", "frontend/package.json", WORKFLOWS + "android-*.yml", "scripts/release/check_media3.py"),
    "tools": (
        "caimack.sh", "Makefile", "mert/*", "tests/*", "scripts/release/*", "scripts/offline/*",
        "extensions/vk-music/*", "frontend/src/integrations/vk/*", "deploy/*",
        "frontend/package*.json", "desktop/package*.json", "backend/Cargo.toml", "backend/Cargo.lock",
        "android/app/src/androidTest/assets/sync/tone.mp3", "frontend/public/cats/02.jpg",
        ".env.example", "backend/.env.example", WORKFLOWS + "server-tools-ci.yml",
        WORKFLOWS + "images.yml", WORKFLOWS + "*-release.yml", WORKFLOWS + "android-media3.yml",
    ),
    "pages": (
        "landing/*", "docs/*", "frontend/public/logo*.svg", "frontend/public/wordmark.svg",
        "android/app/src/main/res/font/onest_variable.ttf", "mkdocs.yml", "scripts/pages/*", WORKFLOWS + "pages.yml",
    ),
}


def select(paths):
    selected = set()
    for path in paths:
        if any(fnmatchcase(path, pattern) for pattern in SHARED):
            return list(PATHS)
        if not path.endswith("/tests.rs") and any(fnmatchcase(path, pattern) for pattern in API_CONTRACT):
            selected.update(("frontend", "desktop", "android"))
        if "/" not in path and fnmatchcase(path, "*compose*.yml"):
            selected.add("tools")
        for component, patterns in PATHS.items():
            if component == "desktop" and path.startswith("frontend/src/") and path.endswith((".test.ts", ".test.tsx")):
                continue
            if any(fnmatchcase(path, pattern) for pattern in patterns):
                selected.add(component)
    return sorted(selected)


def plan(base, head):
    if not re.fullmatch(r"[0-9a-f]{40}", head):
        raise ValueError("Expected the full source commit SHA")
    if not re.fullmatch(r"[0-9a-f]{40}", base) or base == "0" * 40:
        return list(PATHS)
    diff = subprocess.run(
        ["git", "diff", "--no-renames", "--name-only", "-z", base, head, "--"],
        stdout=subprocess.PIPE,
    )
    if diff.returncode:
        print("::warning::Git range unavailable. Running all checks.")
        return list(PATHS)
    return select(os.fsdecode(diff.stdout).split("\0"))


def verify(jobs, full):
    if jobs["plan"]["result"] != "success":
        raise ValueError("Could not determine required checks")
    required = json.loads(jobs["plan"]["outputs"]["components"])
    if not isinstance(required, list) or not set(required) <= PATHS.keys():
        raise ValueError("Invalid component list")
    if full and set(required) != PATHS.keys():
        raise ValueError("A full run requires all components")
    errors = []
    for name in PATHS:
        expected = "success" if name in required else "skipped"
        result = jobs[name]["result"]
        if result != expected:
            errors.append(f"{name} expected {expected}, got {result}")
    if errors:
        raise ValueError(", ".join(errors))


if __name__ == "__main__":
    if sys.argv[1] == "plan":
        components = plan(os.environ["BASE_SHA"], os.environ["SOURCE_SHA"])
        print("Selected checks:", ", ".join(components) or "none")
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
            print("components=" + json.dumps(components), file=output)
    elif sys.argv[1] == "verify":
        jobs = json.loads(os.environ["JOBS"])
        for name, job in jobs.items():
            print(f"{name}: {job['result']}")
        verify(jobs, os.environ["FULL_CHECK"] == "true")
    else:
        raise SystemExit("Expected plan or verify")
