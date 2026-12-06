import hashlib
import json
from pathlib import Path
import runpy
import tempfile
import unittest


class TorNativeCacheTest(unittest.TestCase):
    def test_only_source_pinned_complete_bundles_are_reused(self):
        repo = Path(__file__).resolve().parents[3]
        builder = runpy.run_path(str(repo / "native/tor/build.py"))
        expected = {}
        with tempfile.TemporaryDirectory() as temp:
            bundle = Path(temp)
            for abi in builder["ABIS"]:
                lib = bundle / "jniLibs" / abi / builder["LIBRARY"]
                lib.parent.mkdir(parents=True)
                payload = abi.encode("ascii")
                lib.write_bytes(payload)
                expected[abi] = hashlib.sha256(payload).hexdigest()

            verify = builder["verified"]
            self.assertTrue(verify(bundle, expected))

            lib = bundle / "jniLibs/x86" / builder["LIBRARY"]
            lib.write_bytes(b"modified")
            local_manifest = dict(expected, x86=hashlib.sha256(lib.read_bytes()).hexdigest())
            (bundle / "sha256.json").write_text(json.dumps(local_manifest))
            self.assertFalse(verify(bundle, expected))

            lib.unlink()
            self.assertFalse(verify(bundle, expected))
