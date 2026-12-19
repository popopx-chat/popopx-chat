#!/usr/bin/env python3
"""Freeze gate for the cross-platform mesh vectors.

`PopopxMeshSwiftVectors.kt` (apps/multiplatform/common/src/desktopTest/kotlin/chat/popopx/app/mesh/)
was minted on 2026-11-26 by compiling the iOS PopopxMeshKit sources for macOS and running a probe
over them (see README.md). The probe package lived under /tmp and no longer exists, so this gate
pins both halves of the ground-truth pair instead of regenerating it:

  * the Kotlin vectors file (a hand edit without a re-mint fails here), and
  * every Swift source under apps/ios/PopopxMeshKit/Sources/PopopxMeshKit (a protocol edit that
    does not come with a re-mint fails here instead of drifting silently).

Usage:
  python3 scripts/parity/mesh-vectors/freeze.py            # check (CI)
  python3 scripts/parity/mesh-vectors/freeze.py --update   # re-freeze after a deliberate re-mint
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]

MANIFEST_PATH = HERE / "manifest.json"
SWIFT_MESH_ROOT = "apps/ios/PopopxMeshKit/Sources/PopopxMeshKit"
KOTLIN_VECTORS = (
    "apps/multiplatform/common/src/desktopTest/kotlin/chat/popopx/app/mesh/PopopxMeshSwiftVectors.kt",
)

NOTE = (
    "Ground truth minted 2026-11-26 (Swift 6.4.2) from the iOS MeshKit sources; re-mint and run "
    "`freeze.py --update` in the same change that touches either side."
)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def collect() -> dict:
    root = REPO / SWIFT_MESH_ROOT
    if not root.is_dir():
        raise SystemExit(f"freeze: FAIL - mesh source root missing: {SWIFT_MESH_ROOT}")
    files = {
        path.relative_to(REPO).as_posix(): sha256(path)
        for path in sorted(root.rglob("*.swift"))
    }
    kotlin = {}
    for rel in KOTLIN_VECTORS:
        path = REPO / rel
        if not path.is_file():
            raise SystemExit(f"freeze: FAIL - vectors file missing: {rel}")
        kotlin[rel] = sha256(path)
    return {"version": 1, "note": NOTE, "swiftMeshSources": files, "kotlinVectors": kotlin}


def check(current: dict) -> int:
    if not MANIFEST_PATH.is_file():
        print(f"freeze: FAIL - manifest missing: {MANIFEST_PATH.relative_to(REPO)}", file=sys.stderr)
        return 1
    frozen = json.loads(MANIFEST_PATH.read_text(encoding="utf-8"))
    failures = 0
    for section in ("swiftMeshSources", "kotlinVectors"):
        now, pinned = current[section], frozen.get(section, {})
        for rel in sorted(now.keys() - pinned.keys()):
            print(f"freeze: FAIL - new file not in freeze: {rel}", file=sys.stderr)
            failures += 1
        for rel in sorted(pinned.keys() - now.keys()):
            print(f"freeze: FAIL - frozen file removed: {rel}", file=sys.stderr)
            failures += 1
        for rel in sorted(now.keys() & pinned.keys()):
            if now[rel] != pinned[rel]:
                print(f"freeze: FAIL - changed since the last re-mint: {rel}", file=sys.stderr)
                failures += 1
    if failures:
        print(
            "freeze: the mesh vectors (or a file they were minted from) changed. If the protocol "
            "change is intentional, re-mint per scripts/parity/mesh-vectors/README.md and run "
            "`python3 scripts/parity/mesh-vectors/freeze.py --update` in the same change.",
            file=sys.stderr,
        )
        return 1
    total = len(current["swiftMeshSources"])
    print(f"freeze: OK - {total} Swift mesh sources + {len(current['kotlinVectors'])} Kotlin vectors file pinned")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--update", action="store_true", help="rewrite the manifest from the tree")
    args = parser.parse_args()
    current = collect()
    if args.update:
        MANIFEST_PATH.write_text(
            json.dumps(current, indent=2, sort_keys=True) + "\n", encoding="utf-8"
        )
        print(f"freeze: manifest updated ({MANIFEST_PATH.relative_to(REPO)})")
        return 0
    return check(current)


if __name__ == "__main__":
    sys.exit(main())
