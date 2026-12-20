"""Offline safety checks. No GitHub writes or real signing credentials."""
import hashlib
import os
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch

BASE = Path(__file__).resolve().parent
REPO = "Heasitation/EchoMusic"
EVENT = dict(GITHUB_REPOSITORY=REPO, GITHUB_REF="refs/heads/main", GITHUB_EVENT_NAME="workflow_dispatch")


class DeliveryTest(unittest.TestCase):
    def setUp(self):
        env = patch.dict(os.environ, dict(EVENT, ANDROID_HOME="/sdk"), clear=True)
        env.start()
        self.addCleanup(env.stop)
        self.sign = runpy.run_path(str(BASE / "actions-apk.py"))["sign"]
        self.publish = runpy.run_path(str(BASE / "publish-apk.py"))["publish"]

    def test_sign_fails_closed(self):
        for override in [dict(GITHUB_REF="refs/heads/dev"), dict(GITHUB_REPOSITORY="someone/fork"),
                         dict(GITHUB_EVENT_NAME="pull_request"), dict(ANDROID_STORE_PASSWORD="dummy"),
                         dict(ANDROID_KEYSTORE_BASE64="dummy"), dict(RELEASE_VERSION="1.2.3")]:
            with self.subTest(override=override), patch.dict(os.environ, override), self.assertRaises(SystemExit):
                self.sign()

    def test_fallback_when_unconfigured(self):
        with patch.dict(self.sign.__globals__, deliver=lambda: "local"), patch("builtins.print"):
            self.assertEqual(self.sign(), "local")

    def test_release_guard(self):
        for override in [dict(GITHUB_EVENT_NAME="push"), dict(GITHUB_REF="refs/heads/dev"),
                         dict(RELEASE_NOTES=" "), dict(RELEASE_VERSION=""), dict(RELEASE_VERSION="v1;exit")]:
            with patch.dict(os.environ, dict({"RELEASE_NOTES": "说明", "RELEASE_VERSION": "1.2.3"}, **override)):
                with self.assertRaises(SystemExit):
                    self.publish()

    def test_annotated_tag_and_exact_bytes(self):
        with tempfile.TemporaryDirectory() as folder:
            cwd = Path.cwd()
            try:
                os.chdir(folder)
                Path("app").mkdir()
                Path("app/build.gradle").write_text("versionName '1.2.3'\nversionCode 9")
                Path("dist").mkdir()
                apk = Path("dist/EchoMusic-1.2.3.apk")
                apk.write_bytes(b"verified")
                digest = hashlib.sha256(apk.read_bytes()).hexdigest()
                os.environ.update(GITHUB_SHA="abc", APK_SHA256=digest, RELEASE_NOTES="说明", RELEASE_VERSION="1.2.3")
                writes = []
                refs = [{"ref": "refs/tags/v1.2.2"}]

                def api(path, **args):
                    if args:
                        writes.append((path, args))
                        return {"sha": "annotated"}
                    if path == "git/ref/heads/main":
                        return {"object": {"sha": "abc"}}
                    if path == "git/matching-refs/tags/v":
                        return refs
                    self.assertEqual(path, "releases/tags/v1.2.3")
                    return dict(html_url="offline", assets=[
                        dict(name=p.name, digest="sha256:" + hashlib.sha256(p.read_bytes()).hexdigest())
                        for p in Path("dist").iterdir()])

                with patch.dict(self.publish.__globals__, api=api), patch("subprocess.run") as gh, \
                        patch("subprocess.check_output") as git:
                    git.return_value = "versionName '1.2.2'\nversionCode 9"
                    with self.assertRaises(SystemExit):
                        self.publish()
                    git.return_value = "versionName '1.2.2'\nversionCode 8"
                    with patch.dict(os.environ, APK_SHA256="mismatch"), self.assertRaises(SystemExit):
                        self.publish()
                    refs.append({"ref": "refs/tags/v1.2.3"})
                    with self.assertRaises(SystemExit):
                        self.publish()
                    refs.pop()
                    self.assertEqual(writes, [])
                    gh.assert_not_called()
                    with patch("builtins.print"):
                        self.publish()
                    self.assertEqual(writes[0][1]["object"], "abc")
                    self.assertEqual(writes[1], ("git/refs", dict(ref="refs/tags/v1.2.3", sha="annotated")))
                    self.assertIn("--verify-tag", gh.call_args.args[0])
                    self.assertEqual(gh.call_args.kwargs["input"], "说明")
            finally:
                os.chdir(cwd)


if __name__ == "__main__":
    unittest.main()
