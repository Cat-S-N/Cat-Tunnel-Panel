import json
import tempfile
import unittest
from pathlib import Path

from create_image_manifest import create_manifest, write_manifest


COMMIT = "0123456789abcdef0123456789abcdef01234567"
FRONTEND = "sha256:" + "a" * 64
BACKEND = "sha256:" + "b" * 64


class ImageManifestTest(unittest.TestCase):
    def test_complete_pair_records_source_platforms_and_immutable_refs(self):
        result = create_manifest(COMMIT, FRONTEND, BACKEND)
        self.assertEqual(result["sourceCommit"], COMMIT)
        self.assertEqual(result["platforms"], ["linux/amd64", "linux/arm64"])
        self.assertEqual(
            result["images"]["frontend"]["reference"],
            f"ghcr.io/cat-s-n/vite-frontend@{FRONTEND}",
        )
        self.assertEqual(
            result["images"]["backend"]["reference"],
            f"ghcr.io/cat-s-n/springboot-backend@{BACKEND}",
        )

    def test_rejects_partial_or_malformed_pair(self):
        for args in [
            ("short", FRONTEND, BACKEND),
            (COMMIT, "latest", BACKEND),
            (COMMIT, FRONTEND, "sha256:xyz"),
        ]:
            with self.subTest(args=args), self.assertRaises(ValueError):
                create_manifest(*args)

    def test_atomic_replace_keeps_previous_manifest_on_invalid_retry(self):
        with tempfile.TemporaryDirectory() as directory:
            target = Path(directory) / "manifest.json"
            write_manifest(target, COMMIT, FRONTEND, BACKEND)
            previous = target.read_bytes()
            with self.assertRaises(ValueError):
                write_manifest(target, COMMIT, FRONTEND, "invalid")
            self.assertEqual(target.read_bytes(), previous)
            parsed = json.loads(target.read_text())
            self.assertEqual(parsed["sourceCommit"], COMMIT)

            retry_frontend = "sha256:" + "c" * 64
            retry_backend = "sha256:" + "d" * 64
            write_manifest(target, "f" * 40, retry_frontend, retry_backend)
            retried = json.loads(target.read_text())
            self.assertEqual(retried["sourceCommit"], "f" * 40)
            self.assertEqual(retried["images"]["frontend"]["digest"], retry_frontend)
            self.assertEqual(retried["images"]["backend"]["digest"], retry_backend)


if __name__ == "__main__":
    unittest.main()
