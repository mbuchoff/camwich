#!/bin/sh
set -eu
exec python3 - "$@" 3<&0 <<'PY'
import re
import subprocess
import sys

def git(*args):
    return subprocess.check_output(["git", *args])

protected = re.compile(rb"(^|/)(?:\.signing|\.gradle|build)(?:/|$)|(?:^|/)local\.properties$|\.(?:jks|keystore)$|(?:^|/)[^/]*backup[^/]*\.xml$", re.I)
token = re.compile(rb"\b(?:github_pat_[a-zA-Z0-9_]{20,}|gh[pousr]_[a-zA-Z0-9]{20,})\b|(?i:password|passphrase|storePassword|keyPassword)\s*[:=]\s*['\"]?[a-zA-Z0-9_+./!@#%-]{12,}")
if len(sys.argv) > 1 and sys.argv[1] == "--text":
    if any(token.search(open(path, "rb").read()) for path in sys.argv[2:]):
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
for commit in commits:
    sha = commit.decode("ascii")
    if any(protected.search(path) for path in git("ls-tree", "-rz", "--name-only", sha).split(b"\0")):
        sys.exit(f"Commit {sha[:12]} contains a protected path.")
    if token.search(git("show", "-s", "--format=%B", sha)):
        sys.exit(f"Commit {sha[:12]} contains a possible credential in its message.")
PY
