#!/usr/bin/env python3
"""Advance the stable manifest ref without allowing stale publication runs."""

import argparse
import subprocess
import tempfile
from pathlib import Path


def git(repo: Path, *args: str, check: bool = True) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["git", "-C", str(repo), *args],
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=check,
    )


def publish(repo: Path, manifest: Path, candidate: str, remote: str, branch: str) -> str:
    if len(candidate) != 40 or any(c not in "0123456789abcdef" for c in candidate):
        raise ValueError("candidate source must be a full lowercase commit SHA")
    git(repo, "cat-file", "-e", f"{candidate}^{{commit}}")

    # ls-remote failure is a network/auth failure; an empty successful result is a new ref.
    listed = git(repo, "ls-remote", "--heads", remote, f"refs/heads/{branch}", check=False)
    if listed.returncode != 0:
        raise RuntimeError(f"cannot inspect stable manifest ref: {listed.stderr.strip()}")
    has_branch = bool(listed.stdout.strip())
    if has_branch:
        fetched = git(repo, "fetch", "--no-tags", remote, f"+refs/heads/{branch}:refs/remotes/{remote}/{branch}", check=False)
        if fetched.returncode != 0:
            raise RuntimeError(f"cannot fetch current stable manifest: {fetched.stderr.strip()}")
        existing_manifest = git(
            repo, "show", f"refs/remotes/{remote}/{branch}:stable.json", check=False
        )
        if existing_manifest.returncode != 0:
            raise RuntimeError("stable branch exists without a readable stable.json")
    else:
        existing_manifest = None

    if existing_manifest and existing_manifest.returncode == 0:
        import json

        old = json.loads(existing_manifest.stdout)
        old_commit = old.get("sourceCommit", "")
        if old_commit == candidate:
            if manifest.read_bytes() == existing_manifest.stdout.encode():
                return "unchanged"
            raise RuntimeError("same source commit produced a different manifest")
        is_ancestor = git(repo, "merge-base", "--is-ancestor", old_commit, candidate, check=False)
        if is_ancestor.returncode != 0:
            raise RuntimeError(f"refusing stale or unrelated publication {candidate}; stable source is {old_commit}")

    with tempfile.TemporaryDirectory(prefix="stable-manifest-") as temp:
        work = Path(temp) / "worktree"
        if has_branch:
            git(repo, "worktree", "add", "--detach", str(work), f"refs/remotes/{remote}/{branch}")
        else:
            git(repo, "worktree", "add", "--detach", str(work), candidate)
            git(work, "checkout", "--orphan", f"manifest-{candidate[:12]}")
            for item in work.iterdir():
                if item.name == ".git":
                    continue
                if item.is_dir():
                    import shutil

                    shutil.rmtree(item)
                else:
                    item.unlink()
        target = work / "stable.json"
        temp_file = work / "stable.json.new"
        temp_file.write_bytes(manifest.read_bytes())
        temp_file.replace(target)
        git(work, "add", "stable.json")
        git(work, "-c", "user.name=github-actions[bot]", "-c", "user.email=41898282+github-actions[bot]@users.noreply.github.com", "commit", "-m", f"Publish image pair for {candidate}")
        git(work, "push", remote, f"HEAD:refs/heads/{branch}")
    return "published"


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", type=Path, default=Path.cwd())
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--remote", default="origin")
    parser.add_argument("--branch", default="image-manifests")
    args = parser.parse_args()
    print(publish(args.repo.resolve(), args.manifest.resolve(), args.commit, args.remote, args.branch))
