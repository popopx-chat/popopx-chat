#!/bin/bash
# Verify the vendored PopopxPECSCore snapshot against its manifest and — when
# the pinned commit is present locally — against the Embedded repository.
set -euo pipefail

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
VENDOR="$REPO/apps/ios/Vendor/PopopxPECSCore"
MANIFEST="$VENDOR/MANIFEST.json"

if [ ! -f "$MANIFEST" ]; then
  echo "FAIL: missing $MANIFEST"
  exit 1
fi

PY_OUT="$(python3 - "$VENDOR" "$MANIFEST" <<'PY'
import hashlib, json, sys
from pathlib import Path

vendor = Path(sys.argv[1])
manifest = json.loads(Path(sys.argv[2]).read_text())

failures = []
expected = set()
for entry in manifest["files"]:
    rel, want = entry["path"], entry["sha256"]
    expected.add(rel)
    path = vendor / rel
    if not path.is_file():
        failures.append(f"missing {rel}")
        continue
    got = hashlib.sha256(path.read_bytes()).hexdigest()
    if got != want:
        failures.append(f"sha mismatch {rel}: {got} != {want}")

for sub in ("include", "sources"):
    for path in sorted((vendor / sub).rglob("*")):
        if path.is_file() and str(path.relative_to(vendor)) not in expected:
            failures.append(f"unexpected {path.relative_to(vendor)}")

corpus_rel = manifest["corpus"]["path"]
# vendor = <repo>/apps/ios/Vendor/PopopxPECSCore -> parents[3] = repo root
corpus = vendor.parents[3] / corpus_rel
if not corpus.is_file():
    failures.append(f"missing corpus {corpus_rel}")
else:
    got = hashlib.sha256(corpus.read_bytes()).hexdigest()
    if got != manifest["corpus"]["sha256"]:
        failures.append(f"corpus sha mismatch: {got} != {manifest['corpus']['sha256']}")

if failures:
    print("FAILURES:" + "\n".join(failures))
    sys.exit(1)

print(f"ok: {len(expected)} vendored files match manifest ({manifest['embedded_commit'][:7]})")
print(f"ok: corpus sha256 {manifest['corpus']['sha256'][:8]}… ({manifest['corpus']['rows']} rows declared)")
PY
)" || { echo "$PY_OUT"; exit 1; }
echo "$PY_OUT"

COMMIT="$(python3 -c "import json,sys; print(json.load(open(sys.argv[1]))['embedded_commit'])" "$MANIFEST")"

EMBEDDED="${POPOPX_EMBEDDED_CHECKOUT:-$REPO/../popopx-embedded}"
if [ -d "$EMBEDDED/.git" ] && git -C "$EMBEDDED" cat-file -e "$COMMIT^{commit}" 2>/dev/null; then
  while IFS=$'\t' read -r rel src; do
    if ! cmp -s <(git -C "$EMBEDDED" show "$COMMIT:$src") "$VENDOR/$rel"; then
      echo "FAIL: $rel differs from embedded $COMMIT:$src"
      exit 1
    fi
  done < <(python3 - "$MANIFEST" <<'PY'
import json, sys
m = json.load(open(sys.argv[1]))
for e in m["files"]:
    rel = e["path"]
    src = "core/" + rel.split("/")[-1] if rel.startswith("sources/core/") else rel
    print(f"{rel}\t{src}")
PY
)
  CORPUS_SRC="$(python3 -c "import json,sys; print(json.load(open(sys.argv[1]))['corpus']['path'])" "$MANIFEST")"
  if ! cmp -s <(git -C "$EMBEDDED" show "$COMMIT:$CORPUS_SRC") "$REPO/$CORPUS_SRC"; then
    echo "FAIL: corpus differs from embedded $COMMIT:$CORPUS_SRC"
    exit 1
  fi
  echo "ok: provenance cross-check vs embedded $COMMIT"
else
  echo "skipped: provenance cross-check (no embedded checkout with $COMMIT at $EMBEDDED)"
fi

echo "VERIFY_PECS_IDENTITY_SOURCES=PASS"
