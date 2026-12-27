# SPDX-License-Identifier: AGPL-3.0-only
import json
import subprocess
import unittest
from unittest.mock import patch

from scripts.ci.checks import PATHS, plan, select, verify


class ComponentChecks(unittest.TestCase):
    def test_scopes_and_shared_inputs(self):
        examples = {
            "db/migrations/0031_example.sql": {"backend"},
            "db/README.md": set(),
            "LICENSE": {"desktop"},
            "desktop/app/main.mjs": {"desktop"},
            "desktop/package-lock.json": {"desktop", "tools"},
            "backend/Cargo.lock": {"backend", "tools"},
            "backend/crates/api/src/routes/catalog.rs": {"backend", "frontend", "desktop", "android"},
            "backend/crates/app/src/catalog/dto.rs": {"backend", "frontend", "desktop", "android"},
            "backend/crates/api/src/files.rs": {"backend", "frontend", "desktop", "android"},
            "backend/crates/api/src/routes/media/tests.rs": {"backend"},
            "backend/crates/app/src/storage.rs": {"backend"},
            "frontend/next.config.ts": {"frontend"},
            "frontend/src/lib/example.test.ts": {"frontend"},
            "frontend/desktop.html": {"frontend", "desktop"},
            "deploy/Caddyfile.lan": {"tools"},
            "frontend/package.json": {"frontend", "desktop", "android", "tools"},
            "frontend/package-lock.json": {"frontend", "desktop", "tools"},
            "frontend/src/integrations/vk/index.ts": {"tools", "frontend", "desktop"},
            "android/app/src/main/kotlin/app/caimack/ui/Theme.kt": {"android"},
            "backend/.env.example": {"backend", "tools"},
            "android/app/src/main/res/font/onest_variable.ttf": {"android", "pages"},
            "frontend/public/logo-dark.svg": {"frontend", "desktop", "pages"},
            "scripts/release/check_media3.py": {"android", "tools"},
            "deploy/compose.dev.yml": {"tools"},
            "docker-compose.images.yml": {"tools"},
            ".github/workflows/images.yml": {"tools"},
            ".github/workflows/frontend-ci.yml": {"frontend"},
            ".github/workflows/desktop-ci.yml": {"desktop"},
            ".github/workflows/desktop-release.yml": {"desktop", "tools"},
            ".github/workflows/checks.yml": set(PATHS),
            "scripts/ci/checks.py": set(PATHS),
            "README.md": set(),
        }
        for path in ("auth/mod", "error", "json", "playback/signals", "sync/actions", "sync/revisions",
                     "sync/tags", "upload/probe", "upload/decision",
                     "library/playlists", "audiobooks/mod", "integrations/music/model", "recommendations/map"):
            examples[f"backend/crates/app/src/{path}.rs"] = {"backend", "frontend", "desktop", "android"}
        for path, expected in examples.items():
            with self.subTest(path=path):
                self.assertEqual(set(select([path])), expected)

    @patch("scripts.ci.checks.subprocess.run")
    def test_diff_keeps_both_sides_of_moves_and_handles_unusual_names(self, run):
        run.return_value = subprocess.CompletedProcess([], 0, b"backend/a\nfile\0frontend/src/b\0")
        base, head = "a" * 40, "b" * 40
        self.assertEqual(plan(base, head), ["backend", "desktop", "frontend"])
        self.assertIn("--no-renames", run.call_args.args[0])
        self.assertEqual(run.call_args.args[0][-3:], [base, head, "--"])

    @patch("scripts.ci.checks.subprocess.run")
    def test_unavailable_base_and_manual_runs_check_everything(self, run):
        for base in ["", "0" * 40, "invalid"]:
            self.assertEqual(set(plan(base, "a" * 40)), set(PATHS))
        run.assert_not_called()
        run.return_value = subprocess.CompletedProcess([], 128)
        with patch("builtins.print") as warning:
            self.assertEqual(set(plan("b" * 40, "a" * 40)), set(PATHS))
            warning.assert_called_once()
        with self.assertRaises(ValueError):
            plan("", "master")

    def test_only_intentionally_skipped_components_can_pass(self):
        jobs = {name: {"result": "skipped"} for name in PATHS}
        jobs["plan"] = {"result": "success", "outputs": {"components": "[]"}}
        verify(jobs, full=False)
        with self.assertRaises(ValueError):
            verify(jobs, full=True)
        jobs["plan"] = {"result": "success", "outputs": {"components": '["backend"]'}}
        jobs["backend"]["result"] = "success"
        verify(jobs, full=False)
        with self.assertRaises(ValueError):
            verify(jobs, full=True)
        for result in ["failure", "cancelled", "skipped"]:
            jobs["backend"]["result"] = result
            with self.assertRaises(ValueError):
                verify(jobs, full=False)

    def test_shared_renderer_requires_both_clients(self):
        jobs = {name: {"result": "skipped"} for name in PATHS}
        required = select(["frontend/src/desktop/Link.tsx"])
        self.assertEqual(required, ["desktop", "frontend"])
        jobs["plan"] = {"result": "success", "outputs": {"components": json.dumps(required)}}
        jobs["desktop"]["result"] = jobs["frontend"]["result"] = "success"
        verify(jobs, full=False)
        for name in required:
            with self.subTest(name=name), self.assertRaises(ValueError):
                verify({**jobs, name: {"result": "skipped"}}, full=False)

    def test_release_requires_all_checks_and_a_successful_plan(self):
        jobs = {name: {"result": "success"} for name in PATHS}
        jobs["plan"] = {"result": "success", "outputs": {"components": json.dumps(list(PATHS))}}
        verify(jobs, full=True)
        for name in jobs:
            for result in ["failure", "cancelled", "skipped"]:
                with self.subTest(name=name, result=result), self.assertRaises(ValueError):
                    verify({**jobs, name: {"result": result}}, full=True)
