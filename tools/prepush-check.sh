#!/bin/sh
set -eu
exec python3 - "$@" 3<&0 <<'PY'
import os
import re
from pathlib import Path
import subprocess
import sys

def git(*args):
    return subprocess.check_output(["git", *args])

protected = re.compile(rb"(^|/)(?:\.signing|\.gradle|build)(?:/|$)|(?:^|/)local\.properties$|\.(?:jks|keystore)$|(?:^|/)[^/]*backup[^/]*\.xml$", re.I)
pat = re.compile(rb"\b(?:github_pat_[a-zA-Z0-9_]{20,}|gh[pousr]_[a-zA-Z0-9]{20,})\b")
text_secret = re.compile(rb"\b(?:github_pat_[a-zA-Z0-9_]{20,}|gh[pousr]_[a-zA-Z0-9]{20,})\b|(?i:password|passphrase|storePassword|keyPassword)\s*[:=]\s*['\"]?[a-zA-Z0-9_+./!@#%-]{12,}")
def private_values():
    values = []
    configured = os.environ.get("CAMWICH_SIGNING_DIR")
    root = Path(git("rev-parse", "--show-toplevel").decode().strip())
    signing = (Path(configured) if configured else root.parent / ".signing") / "keystore.properties"
    if signing.is_file():
        for line in signing.read_text().splitlines():
            key, separator, value = line.partition("=")
            if separator and key.strip() in {"storePassword", "keyPassword"}:
                values.append(value.strip().encode())
    candidate = os.environ.get("GITHUB_PAT_MBUCHOFF")
    if candidate:
        values.append(candidate.encode())
    fixture = os.environ.get("CAMWICH_PRIVATE_VALUES_FILE")
    if fixture:
        values.extend(Path(fixture).read_bytes().splitlines())
    return tuple(value for value in values if value)

values = private_values()

def has_secret(payload):
    return text_secret.search(payload) or contains_private_value(payload)


def contains_private_value(payload):
    return pat.search(payload) or any(value in payload for value in values)

if len(sys.argv) > 1 and sys.argv[1] == "--text":
    if any(has_secret(Path(path).read_bytes()) for path in sys.argv[2:]):
        sys.exit("Public text contains a possible credential.")
    sys.exit(0)

if len(sys.argv) == 2 and sys.argv[1] == "--all":
    commits = set(git("rev-list", "--all").splitlines())
else:
    commits = set()
    with open("/dev/fd/3") as refs:
        for local_ref, local_sha, remote_ref, remote_sha in map(str.split, refs):
            if local_ref == "refs/heads/prototype/remote-camera-control" or remote_ref == "refs/heads/prototype/remote-camera-control":
                sys.exit("The prototype branch is local only.")
            if not local_sha.strip("0"):
                continue
            span = f"{remote_sha}..{local_sha}" if remote_sha.strip("0") else local_sha
            commits.update(git("rev-list", span).splitlines())
checked_blobs = set()
for commit in commits:
    sha = commit.decode("ascii")
    if has_secret(git("show", "-s", "--format=%B", sha)):
        sys.exit(f"Commit {sha[:12]} contains a possible credential in its message.")
    for entry in git("ls-tree", "-rz", sha).split(b"\0"):
        if not entry:
            continue
        metadata, path = entry.split(b"\t", 1)
        _, object_type, oid = metadata.split()
        if protected.search(path):
            sys.exit(f"Commit {sha[:12]} contains a protected path.")
        if object_type == b"blob" and oid not in checked_blobs:
            if contains_private_value(git("cat-file", "blob", oid.decode("ascii"))):
                sys.exit(f"Commit {sha[:12]} contains a possible credential in a tracked file.")
            checked_blobs.add(oid)
PY
