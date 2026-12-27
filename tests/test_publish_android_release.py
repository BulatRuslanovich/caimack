# SPDX-License-Identifier: AGPL-3.0-only
import hashlib
import importlib.util
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError

SCRIPT = Path(__file__).resolve().parents[1] / "scripts" / "release" / "publish_android_release.py"
SPEC = importlib.util.spec_from_file_location("publish_android_release", SCRIPT)
release = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(release)


class PublishTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.apk = Path(self.temp.name) / "caimack-v1.2.3-arm64.apk"
        self.apk.write_bytes(b"verified signed APK fixture")
        self.api = Mock()
        self.draft = {"id": 7, "tag_name": "v1.2.3", "draft": True, "assets": []}
        self.asset = {
            "id": 9, "name": self.apk.name, "state": "uploaded", "size": self.apk.stat().st_size,
            "digest": "sha256:" + hashlib.sha256(self.apk.read_bytes()).hexdigest(),
        }

    def publish(self):
        return release.publish(self.apk, "v1.2.3", "owner/music", self.api)

    def test_new_release_is_published_only_after_confirmed_apk_upload(self):
        self.api.request.side_effect = [None, self.draft, self.asset, None, {"draft": False}]
        self.assertEqual("https://github.com/owner/music/releases/tag/v1.2.3", self.publish())
        calls = self.api.request.call_args_list
        self.assertEqual(("POST", "releases"), calls[1].args[:2])
        self.assertTrue(calls[1].args[2]["draft"])
        self.assertTrue(calls[1].args[2]["generate_release_notes"])
        self.assertEqual(self.apk.read_bytes(), calls[2].args[2])
        self.assertEqual({"draft": False, "make_latest": "true"}, calls[-1].args[2])

    def test_failed_upload_does_not_publish_a_draft(self):
        self.api.request.side_effect = [None, self.draft, release.PublishError("Upload interrupted")]
        with self.assertRaises(release.PublishError):
            self.publish()
        self.assertFalse(any(call.args[0] == "PATCH" for call in self.api.request.call_args_list))

    def test_desktop_draft_is_reused_by_release_id(self):
        draft = dict(self.draft, assets=[{"name": "caimack-desktop-1.2.3-windows-x64-setup.exe"}])
        self.api.request.side_effect = [draft, self.asset, None, {"draft": False}]
        release.publish(self.apk, "v1.2.3", "owner/music", self.api, release_id=7)
        calls = self.api.request.call_args_list
        self.assertEqual(("GET", "releases/7"), calls[0].args)
        self.assertEqual(("PATCH", "releases/7"), calls[-1].args[:2])

    def test_wrong_upload_digest_preserves_previous_apk_and_draft(self):
        old = dict(self.asset, digest="old")
        staged = dict(self.asset, id=10, name=self.apk.name + ".uploading", digest="wrong")
        self.api.request.side_effect = [dict(self.draft, assets=[old]), staged]
        with self.assertRaises(release.PublishError):
            self.publish()
        self.assertEqual(["GET", "POST"], [call.args[0] for call in self.api.request.call_args_list])

    def test_missing_desktop_asset_blocks_publication_until_retry(self):
        directory = self.apk.parent / "desktop"
        directory.mkdir()
        packages = []
        for i in range(6):
            name = f"package-{i}"
            (directory / name).write_bytes(b"fixture")
            packages.append({"name": name, "state": "uploaded", "size": 7})
        draft = dict(self.draft, assets=packages)
        self.api.request.side_effect = [dict(draft, assets=packages[:-1]), draft, self.asset, None, {"draft": False}]
        with self.assertRaises(release.PublishError):
            release.publish(self.apk, "v1.2.3", "owner/music", self.api, 7, directory)
        self.assertEqual(1, self.api.request.call_count)
        release.publish(self.apk, "v1.2.3", "owner/music", self.api, 7, directory)
        self.assertEqual("PATCH", self.api.request.call_args.args[0])

    def test_unconfirmed_publication_does_not_report_success(self):
        self.api.request.side_effect = [self.draft, self.asset, None, self.draft]
        with self.assertRaises(release.PublishError):
            self.publish()

    def test_unfinished_upload_does_not_publish_a_draft(self):
        self.api.request.side_effect = [None, self.draft, dict(self.asset, state="starter")]
        with self.assertRaises(release.PublishError):
            self.publish()
        self.assertFalse(any(call.args[0] == "PATCH" for call in self.api.request.call_args_list))

    def test_old_tag_does_not_replace_latest(self):
        self.api.request.side_effect = [self.draft, self.asset, {"tag_name": "v1.10.0"}, {"draft": False}]
        self.publish()
        self.assertEqual("false", self.api.request.call_args_list[-1].args[2]["make_latest"])

    def test_existing_public_release_notes_and_status_are_untouched(self):
        self.api.request.side_effect = [dict(self.draft, draft=False, body="Hand-written notes"), self.asset]
        self.publish()
        self.assertEqual(2, self.api.request.call_count)
        self.assertFalse(any(call.args[0] == "PATCH" for call in self.api.request.call_args_list))

    def test_existing_asset_is_replaced_on_rebuild(self):
        staged = dict(self.asset, id=10, name=self.apk.name + ".uploading")
        self.api.request.side_effect = [dict(self.draft, draft=False, assets=[dict(self.asset, digest="old")]), staged, None, self.asset]
        self.publish()
        calls = self.api.request.call_args_list
        self.assertEqual("POST", calls[1].args[0])
        self.assertEqual(("DELETE", "releases/assets/9"), calls[2].args)
        self.assertEqual(("PATCH", "releases/assets/10", {"name": self.apk.name}), calls[3].args)

    def test_failed_replacement_upload_leaves_existing_public_apk_available(self):
        self.api.request.side_effect = [dict(self.draft, draft=False, assets=[dict(self.asset, digest="old")]), release.PublishError("offline")]
        with self.assertRaises(release.PublishError):
            self.publish()
        self.assertFalse(any(call.args[0] == "DELETE" for call in self.api.request.call_args_list))

    def test_identical_uploaded_apk_does_not_need_replacement(self):
        self.api.request.return_value = dict(self.draft, draft=False, assets=[self.asset])
        self.publish()
        self.assertEqual(1, self.api.request.call_count)

    def test_unknown_latest_tag_is_not_overridden(self):
        self.api.request.side_effect = [self.draft, self.asset, {"tag_name": "custom-release"}, {"draft": False}]
        self.publish()
        self.assertEqual("false", self.api.request.call_args_list[-1].args[2]["make_latest"])

    def test_invalid_tag_repository_or_filename_never_call_github(self):
        for tag, repo in [("v1.100.0", "owner/music"), ("v1.2.3-beta", "owner/music"), ("v1.2.3", "owner/music/extra")]:
            with self.assertRaises(release.PublishError):
                release.publish(self.apk, tag, repo, self.api)
        with self.assertRaises(release.PublishError):
            release.publish(self.apk.with_name("other.apk"), "v1.2.3", "owner/music", self.api)
        self.api.request.assert_not_called()

    def test_missing_release_is_distinguished_from_authorization_errors(self):
        api = release.GitHub("owner/music", "fixture-secret-token")
        with patch.object(release, "urlopen", side_effect=HTTPError("https://api.github.com", 404, "Not found", {}, io.BytesIO())):
            self.assertIsNone(api.request("GET", "releases/latest"))
        with patch.object(release, "urlopen", side_effect=HTTPError("https://api.github.com", 403, "Forbidden", {}, io.BytesIO())):
            with self.assertRaises(release.PublishError) as error:
                api.request("GET", "releases/latest")
            self.assertNotIn("fixture-secret-token", str(error.exception))


if __name__ == "__main__":
    unittest.main()
