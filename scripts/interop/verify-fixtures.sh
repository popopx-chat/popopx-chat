#!/bin/sh
# Verify tests/interop/ against its manifest: every listed file must exist,
# match its byte count and its SHA-256. Fails on any missing, extra or
# altered fixture.
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
python3 - "$ROOT/tests/interop" <<'PY'
import hashlib
import json
import pathlib
import sys

root = pathlib.Path(sys.argv[1])
manifest = json.loads((root / "manifest.json").read_text())
failures = []
listed = set()

for fixture in manifest["fixtures"]:
    path = root / fixture["path"]
    listed.add(fixture["path"])
    if not path.is_file():
        failures.append(f"missing: {fixture['path']}")
        continue
    data = path.read_bytes()
    if len(data) != fixture["bytes"]:
        failures.append(f"size: {fixture['path']} {len(data)} != {fixture['bytes']}")
    digest = hashlib.sha256(data).hexdigest()
    if digest != fixture["sha256"]:
        failures.append(f"sha256: {fixture['path']} {digest} != {fixture['sha256']}")

for path in sorted(root.rglob("*.bin")):
    rel = str(path.relative_to(root))
    if rel not in listed:
        failures.append(f"unlisted: {rel}")

if failures:
    print("\n".join(failures), file=sys.stderr)
    sys.exit(1)
print(f"ok: {len(listed)} fixtures match manifest ({manifest['embedded']['commit'][:12]})")
PY
