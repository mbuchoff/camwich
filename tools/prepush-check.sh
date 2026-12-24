#!/bin/sh
set -eu
exec python3 - "$@" 3<&0 <<'PY'
import html
import json
import os
import re
from pathlib import Path
import subprocess
import sys

def git(*args):
    return subprocess.check_output(["git", *args])

protected = re.compile(rb"(^|/)(?:\.signing|\.gradle|build)(?:/|$)|(?:^|/)local\.properties$|\.(?:jks|keystore)$|(?:^|/)[^/]*backup[^/]*\.xml$", re.I)
pat = re.compile(rb"\b(?:github_pat_[a-zA-Z0-9_]{20,}|gh[pousr]_[a-zA-Z0-9]{20,})\b")
literal = rb"[a-zA-Z0-9_+./!@#%-]{12,}"
text_secret = re.compile(
    rb"(?im)\b(?:password|passphrase|storePassword|keyPassword)[ \t]*[:=][ \t]*"
    rb"(?:['\"]" + literal + rb"['\"]|" + literal + rb"(?=[ \t]*(?:$|[,}\]])))"
)
json_decoder = json.JSONDecoder()
quoted_pair_credential = re.compile(r"""(?<![\w])(['"])pass\1\s*:\s*(['"])[A-Za-z0-9]{16}\2""")

def contains_pair_record(payload):
    if b"Camwich" not in payload or b"ssid" not in payload:
        return False
    text = html.unescape(payload.decode(errors="replace"))
    for match in re.finditer(r"\{", text):
        try:
            fields, _ = json_decoder.raw_decode(text[match.start():match.start() + 4096])
        except ValueError:
            continue
        if (isinstance(fields, dict)
                and re.fullmatch(r"[a-f0-9]{8}", str(fields.get("pair", "")))
                and re.fullmatch(r"DIRECT-[A-Za-z0-9]{2}-Camwich", str(fields.get("ssid", "")))
                and re.fullmatch(r"[A-Za-z0-9]{16}", str(fields.get("pass", "")))):
            return True
    return False
def private_values():
    values = []
    configured = os.environ.get("CAMWICH_SIGNING_DIR")
    root = Path(git("rev-parse", "--show-toplevel").decode().strip())
    signing = (Path(configured) if configured else root.parent / ".signing") / "keystore.properties"
    if signing.is_file():
        for line in signing.read_bytes().splitlines():
            line = line.lstrip(b" \t\f")
            if not line or line.startswith((b"#", b"!")):
                continue
            prop = re.fullmatch(rb"([A-Za-z][\w.-]*)[ \t\f]*=[ \t\f]*([^\\]*)", line)
            if not prop:
                sys.exit("Signing properties must use single-line key=value entries without Java escapes.")
            if prop[1] in {b"storePassword", b"keyPassword"}:
                values.append(prop[2].decode("iso-8859-1").encode())
    candidate = os.environ.get("GITHUB_PAT_MBUCHOFF")
    if candidate:
        values.append(candidate.encode())
    fixture = os.environ.get("CAMWICH_PRIVATE_VALUES_FILE")
    if fixture:
        values.extend(Path(fixture).read_bytes().splitlines())
    return tuple(value for value in values if value)

values = private_values()

def has_secret(payload):
    return contains_private_value(payload) or (b"\0" not in payload and text_secret.search(payload))


def contains_private_value(payload):
    return (pat.search(payload) or any(value in payload for value in values)
            or contains_pair_record(payload) or contains_quoted_pair_credential(payload))


def contains_quoted_pair_credential(payload):
    if b"pass" not in payload:
        return False
    text = html.unescape(payload.decode(errors="replace"))
    text = re.sub(r"""\\+(?=['"])""", "", text)
    text = re.sub(r"\\+u0022", '"', text)
    return quoted_pair_credential.search(text) is not None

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
            if has_secret(git("cat-file", "blob", oid.decode("ascii"))):
                sys.exit(f"Commit {sha[:12]} contains a possible credential in a tracked file.")
            checked_blobs.add(oid)
PY
