import json
from pathlib import Path
import runpy
import unittest


notices = runpy.run_path(str(Path(__file__).resolve().parents[1] / "verify_notices.py"))


class ReleaseNoticesTest(unittest.TestCase):
    def setUp(self):
        self.catalogue = json.loads(notices["CATALOGUE"].read_text(encoding="utf-8"))
        self.entries = self.catalogue["libraries"]
        self.verify = notices["verify"]
        self.modules = {e["id"] for e in self.entries if e["id"].startswith("androidx.")}

    def test_missing_release_dependency_fails_and_stale_only_warns(self):
        other = "example:library:1"
        with self.assertRaisesRegex(ValueError, other):
            self.verify(self.catalogue, self.modules | {other})
        removed = self.modules.pop()
        self.assertIn(removed, self.verify(self.catalogue, self.modules))

    def test_missing_crate_fails(self):
        self.entries.remove(next(e for e in self.entries if e["id"].startswith("cargo:")))
        with self.assertRaisesRegex(ValueError, "crate list"):
            self.verify(self.catalogue, self.modules)

    def test_empty_notice_reference_fails(self):
        self.entries[0]["notices"] = ["missing"]
        with self.assertRaisesRegex(ValueError, "Missing notice text"):
            self.verify(self.catalogue, self.modules)
