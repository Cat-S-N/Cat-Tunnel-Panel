#!/usr/bin/env python3
"""Build a deterministic, paired multi-arch image manifest from validated inputs."""

import json
import re
import sys
from pathlib import Path

DIGEST_RE = re.compile(r"^sha256:[0-9a-f]{64}$")
COMMIT_RE = re.compile(r"^[0-9a-f]{40}$")


def create_manifest(commit: str, frontend_digest: str, backend_digest: str) -> dict:
    if not COMMIT_RE.fullmatch(commit):
        raise ValueError("source commit must be a full 40 character SHA")
    if not DIGEST_RE.fullmatch(frontend_digest):
        raise ValueError("frontend must be a sha256 digest")
    if not DIGEST_RE.fullmatch(backend_digest):
        raise ValueError("backend must be a sha256 digest")
    return {
        "schemaVersion": 1,
        "sourceCommit": commit,
        "platforms": ["linux/amd64", "linux/arm64"],
        "images": {
            "frontend": {
                "repository": "ghcr.io/cat-s-n/vite-frontend",
                "digest": frontend_digest,
                "reference": f"ghcr.io/cat-s-n/vite-frontend@{frontend_digest}",
            },
            "backend": {
                "repository": "ghcr.io/cat-s-n/springboot-backend",
                "digest": backend_digest,
                "reference": f"ghcr.io/cat-s-n/springboot-backend@{backend_digest}",
            },
        },
    }


def write_manifest(path: Path, commit: str, frontend_digest: str, backend_digest: str) -> None:
    document = create_manifest(commit, frontend_digest, backend_digest)
    temp_path = path.with_suffix(path.suffix + ".tmp")
    temp_path.write_text(json.dumps(document, indent=2) + "\n", encoding="utf-8")
    temp_path.replace(path)


if __name__ == "__main__":
    if len(sys.argv) != 5:
        raise SystemExit("usage: create_image_manifest.py COMMIT FRONTEND_DIGEST BACKEND_DIGEST OUTPUT")
    write_manifest(Path(sys.argv[4]), sys.argv[1], sys.argv[2], sys.argv[3])
