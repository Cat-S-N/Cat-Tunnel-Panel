import json
import subprocess
import tempfile
import unittest
from pathlib import Path

from publish_image_manifest import publish


def run(*args, cwd=None, check=True):
    return subprocess.run(args, cwd=cwd, check=check, text=True, capture_output=True)


class PublishManifestTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.remote = self.root / "remote.git"
        self.repo = self.root / "repo"
        run("git", "init", "--bare", str(self.remote))
        run("git", "init", "-b", "main", str(self.repo))
        run("git", "-C", str(self.repo), "config", "user.name", "Fixture")
        run("git", "-C", str(self.repo), "config", "user.email", "fixture@example.invalid")
        run("git", "-C", str(self.repo), "remote", "add", "origin", str(self.remote))
        (self.repo / "source.txt").write_text("one\n")
        run("git", "-C", str(self.repo), "add", "source.txt")
        run("git", "-C", str(self.repo), "commit", "-m", "source one")
        run("git", "-C", str(self.repo), "push", "-u", "origin", "main")
        self.first = run("git", "-C", str(self.repo), "rev-parse", "HEAD").stdout.strip()

    def tearDown(self):
        self.temp.cleanup()

    def manifest(self, letter, commit=None):
        path = self.root / f"{letter}-{commit or 'candidate'}.json"
        document = {
            "schemaVersion": 1,
            "sourceCommit": commit or self.first,
            "platforms": ["linux/amd64", "linux/arm64"],
            "images": {
                "frontend": {"repository": "ghcr.io/cat-s-n/vite-frontend", "digest": "sha256:" + letter * 64, "reference": "ghcr.io/cat-s-n/vite-frontend@sha256:" + letter * 64},
                "backend": {"repository": "ghcr.io/cat-s-n/springboot-backend", "digest": "sha256:" + ("b" if letter != "a" else "c") * 64, "reference": "ghcr.io/cat-s-n/springboot-backend@sha256:" + ("b" if letter != "a" else "c") * 64},
            },
        }
        path.write_text(json.dumps(document, indent=2) + "\n")
        return path

    def stable(self):
        raw = run("git", "--git-dir", str(self.remote), "show", "refs/heads/image-manifests:stable.json").stdout
        return json.loads(raw)

    def test_first_publish_sequential_advance_old_run_failure_and_retry(self):
        first_manifest = self.manifest("a", self.first)
        self.assertEqual(publish(self.repo, first_manifest, self.first, "origin", "image-manifests"), "published")
        self.assertEqual(self.stable()["sourceCommit"], self.first)

        (self.repo / "source.txt").write_text("two\n")
        run("git", "-C", str(self.repo), "commit", "-am", "source two")
        second = run("git", "-C", str(self.repo), "rev-parse", "HEAD").stdout.strip()
        run("git", "-C", str(self.repo), "push", "origin", "main")
        second_manifest = self.manifest("d", second)
        self.assertEqual(publish(self.repo, second_manifest, second, "origin", "image-manifests"), "published")
        self.assertEqual(self.stable()["sourceCommit"], second)

        with self.assertRaisesRegex(RuntimeError, "refusing stale"):
            publish(self.repo, first_manifest, self.first, "origin", "image-manifests")
        self.assertEqual(self.stable()["sourceCommit"], second)

        with self.assertRaises(RuntimeError):
            publish(self.repo, second_manifest, second, "missing-remote", "image-manifests")
        self.assertEqual(self.stable()["sourceCommit"], second)

        self.assertEqual(publish(self.repo, second_manifest, second, "origin", "image-manifests"), "unchanged")
        self.assertEqual(self.stable()["sourceCommit"], second)

    def test_candidate_must_be_the_checked_out_commit(self):
        manifest = self.manifest("a", self.first)
        with self.assertRaisesRegex(ValueError, "full lowercase"):
            publish(self.repo, manifest, "short", "origin", "image-manifests")


if __name__ == "__main__":
    unittest.main()
