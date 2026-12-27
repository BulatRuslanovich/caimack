# SPDX-License-Identifier: AGPL-3.0-only
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "scripts" / "release" / "release_notes.py"


class ReleaseNotesTests(unittest.TestCase):
    def setUp(self):
        repo = tempfile.TemporaryDirectory()
        self.addCleanup(repo.cleanup)
        self.repository = repo.name
        self.git("init", "-b", "main")
        self.git("config", "user.name", "Release test")
        self.git("config", "user.email", "release@example.com")
        self.git("config", "commit.gpgSign", "false")
        self.git("config", "tag.gpgSign", "false")

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.repository, encoding="utf-8").strip()

    def commit(self, subject, *args):
        self.git("commit", "--allow-empty", "-m", subject, *args)
        return self.git("rev-parse", "HEAD")

    def notes(self, ref):
        return subprocess.check_output(
            [sys.executable, "-X", "utf8", str(SCRIPT), ref, "--repository", "owner/caimack"],
            cwd=self.repository,
            encoding="utf-8",
        )

    def test_tag_uses_earlier_stable_ancestor_and_includes_merged_changes(self):
        self.commit("feat: ship earlier version")
        self.git("tag", "v1.2.9")
        self.commit("fix: already released")
        self.git("tag", "-m", "Caimack 1.2.10", "v1.2.10")
        self.git("switch", "-c", "side")
        self.commit("feat: unrelated release")
        self.git("tag", "v1.3.0")
        self.git("switch", "main")
        feature = self.commit("feat(search): add genre filters")
        self.git("tag", "v1.4.0-rc.1")
        self.git("switch", "-c", "fixes")
        fix = self.commit("fix(android): restore playback")
        self.git("switch", "main")
        self.git("merge", "--no-ff", "--no-edit", "fixes")
        self.commit("chore(release): v1.4.0")
        self.git("tag", "v1.4.0")
        self.git("tag", "v2.0.0")
        self.commit("feat: next release")

        self.assertEqual(
            "**2 changes** since `v1.2.10`\n\n"
            "## ✨ New features (1)\n\n- **search** · add genre filters "
            f"[`{feature[:8]}`](https://github.com/owner/caimack/commit/{feature})\n\n"
            "## 🐛 Bug fixes (1)\n\n- **android** · restore playback "
            f"[`{fix[:8]}`](https://github.com/owner/caimack/commit/{fix})\n\n"
            "[Full changelog](https://github.com/owner/caimack/compare/v1.2.10...v1.4.0)\n",
            self.notes("v1.4.0"),
        )

    def test_head_preview_groups_legacy_and_breaking_changes_and_omits_reverted_pairs(self):
        previous = self.commit("feat: old feature")
        self.git("tag", "v1.0.0")
        self.commit("fix(api)!: drop version one")
        self.commit("feat(config): rename the setting", "-m", "BREAKING-CHANGE: Existing configs must be updated.")
        self.commit("Keep [library] rows stable")
        reverted = self.commit("feat: temporary behavior")
        self.commit('Revert "feat: temporary behavior"', "-m", f"This reverts commit {reverted}.")
        head = self.commit('Revert "feat: old feature"', "-m", f"This reverts commit {previous}.")

        notes = self.notes("HEAD")
        self.assertIn("**4 changes** since `v1.0.0`", notes)
        self.assertIn("## ⚠️ Breaking changes (2)\n\n- **config** · rename the setting", notes)
        self.assertIn("\n- **api** · drop version one", notes)
        self.assertIn('<details>\n<summary><strong>📦 Other changes (2)</strong></summary>\n\n'
                      '- Revert "feat: old feature"', notes)
        self.assertIn("- Keep \\[library\\] rows stable", notes)
        self.assertIn("\n\n</details>\n\n[Full changelog]", notes)
        self.assertIn(f"/compare/v1.0.0...{head}", notes)
        self.assertNotIn("temporary behavior", notes)

    def test_first_release_lists_history(self):
        self.commit("feat: start Caimack")
        self.git("tag", "v1.0.0")

        notes = self.notes("v1.0.0")
        self.assertIn("**1 change**\n\n## ✨ New features (1)\n\n- start Caimack", notes)
        self.assertIn("[Commit history](https://github.com/owner/caimack/commits/v1.0.0)", notes)

    def test_partial_pr_uses_the_merge_summary_and_keeps_mainline_commits(self):
        self.commit("feat: start")
        self.git("tag", "v1.0.0")
        self.commit("fix: shared ancestor")
        self.git("switch", "-c", "contributor")
        self.commit("feat(android): discard earlier tracks")
        self.commit("feat(android): add queue actions")
        self.git("switch", "main")
        self.commit("fix: preserve queue order")
        self.git("merge", "--no-ff", "contributor", "-m", "Merge pull request #54 from user/contributor",
                 "-m", "feat(android): improve queue controls", "-m", "Keep playback history.")
        merge = self.git("rev-parse", "HEAD")
        preview = self.notes("HEAD")
        self.git("tag", "v1.1.0")
        for notes in (preview, self.notes("v1.1.0")):
            self.assertEqual(1, notes.count("**android** · improve queue controls"))
            self.assertIn(f"improve queue controls [`{merge[:8]}`](https://github.com/owner/caimack/commit/{merge})", notes)
            self.assertNotIn("discard earlier tracks", notes)
            self.assertNotIn("add queue actions", notes)
            self.assertIn("preserve queue order", notes)
            self.assertEqual(1, notes.count("shared ancestor"))

    def test_pr_without_conventional_summary_keeps_individual_changes(self):
        self.commit("feat: start")
        self.git("switch", "-c", "contributor")
        self.commit("feat(api)!: change the protocol")
        self.git("switch", "main")
        self.git("merge", "--no-ff", "contributor", "-m", "Merge pull request #1 from user/contributor",
                 "-m", "Protocol changes")

        notes = self.notes("HEAD")
        self.assertIn("## ⚠️ Breaking changes (1)\n\n- **api** · change the protocol", notes)
        self.assertNotIn("Merge pull request", notes)

    def test_maintenance_only_release_keeps_first_section_visible(self):
        self.commit("ci: update <tools> & checks")
        notes = self.notes("HEAD")
        self.assertIn("## 🛠️ Maintenance (1)\n\n- update &lt;tools&gt; &amp; checks", notes)
        self.assertNotIn("<details>", notes)

    def test_empty_preview_keeps_history_link_without_counts(self):
        self.commit("chore(release): v1.0.0")
        self.git("tag", "v1.0.0")
        notes = self.notes("HEAD")
        self.assertTrue(notes.startswith("No changes to list for this release.\n\n[Full changelog]"))


if __name__ == "__main__":
    unittest.main()
