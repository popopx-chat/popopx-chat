#!/usr/bin/env python3
"""Assert the iOS and Android invite-link test vectors are the same ground truth.

Two files carry the same 2026-11-26 invite-link vectors:

  iOS     apps/ios/PopopxMeshKit/Tests/PopopxMeshKitTests/PopopxOpaqueInviteVectors.swift
  Kotlin  apps/multiplatform/common/src/desktopTest/kotlin/chat/popopx/app/invite/PopopxOpaqueInviteVectors.kt

Both were copied verbatim from the two server repositories' published vector files, so any drift
between them is a parity defect: one client would disagree with what the servers actually seal.
The gate compares, from the two files:

  * the six derivation constants (ikmHex, keyHex, salt, info, aad, linkPrefix);
  * every `PopopxOpaqueInviteVector` (name -> nonce pair and the sealed link);
  * every long lowercase-hex literal and long base64url token, as multisets (this covers the
    RFC 5869 / RFC 8439 pinned cases as well).

usage: python3 scripts/parity/check-invite-vectors.py
"""

from __future__ import annotations

import re
import sys
from collections import Counter
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
SWIFT = REPO / "apps/ios/PopopxMeshKit/Tests/PopopxMeshKitTests/PopopxOpaqueInviteVectors.swift"
KOTLIN = (
    REPO
    / "apps/multiplatform/common/src/desktopTest/kotlin/chat/popopx/app/invite/PopopxOpaqueInviteVectors.kt"
)

CONSTANTS = ("ikmHex", "keyHex", "salt", "info", "aad", "linkPrefix")
EXPECTED_VECTOR_NAMES = 6


def read(path: Path) -> str:
    if not path.is_file():
        raise SystemExit(f"invite-vectors: FAIL - missing file: {path.relative_to(REPO)}")
    return path.read_text(encoding="utf-8")


def constants(text: str) -> dict[str, str]:
    found = {}
    for name in CONSTANTS:
        match = re.search(rf'\b{name}\s*[:=]\s*"([^"]+)"', text)
        if match:
            found[name] = match.group(1)
    return found


def vector_pairs(text: str) -> dict[str, str]:
    # Swift: PopopxOpaqueInviteVector(name: "x", nonceHex: "y", ...)
    pairs = dict(
        re.findall(r'PopopxOpaqueInviteVector\(name: "([^"]+)", nonceHex: "([^"]+)"', text)
    )
    # Kotlin: PopopxOpaqueInviteVector("x", "y", ...)
    pairs.update(
        dict(re.findall(r'PopopxOpaqueInviteVector\("([^"]+)", "([0-9a-fA-F]+)"', text))
    )
    return pairs


def links(text: str) -> Counter:
    return Counter(re.findall(r"https://popopx\.chat/i/v1/[A-Za-z0-9_-]+", text))


def long_hex(text: str) -> Counter:
    return Counter(re.findall(r'"([0-9a-f]{16,})"', text))


def long_b64url(text: str) -> Counter:
    return Counter(re.findall(r"([A-Za-z0-9_-]{40,})", text))


def main() -> int:
    swift_text = read(SWIFT)
    kotlin_text = read(KOTLIN)
    failures: list[str] = []

    swift_constants = constants(swift_text)
    kotlin_constants = constants(kotlin_text)
    for name in CONSTANTS:
        if name not in swift_constants or name not in kotlin_constants:
            failures.append(f"constant {name}: missing ({'swift' if name not in swift_constants else 'kotlin'})")
        elif swift_constants[name] != kotlin_constants[name]:
            failures.append(f"constant {name}: swift {swift_constants[name]!r} != kotlin {kotlin_constants[name]!r}")

    swift_pairs = vector_pairs(swift_text)
    kotlin_pairs = vector_pairs(kotlin_text)
    if len(swift_pairs) != EXPECTED_VECTOR_NAMES:
        failures.append(f"swift vector count {len(swift_pairs)} != {EXPECTED_VECTOR_NAMES}")
    if len(kotlin_pairs) != EXPECTED_VECTOR_NAMES:
        failures.append(f"kotlin vector count {len(kotlin_pairs)} != {EXPECTED_VECTOR_NAMES}")
    if swift_pairs != kotlin_pairs:
        for name in sorted(swift_pairs.keys() | kotlin_pairs.keys()):
            if swift_pairs.get(name) != kotlin_pairs.get(name):
                failures.append(f"vector {name!r}: swift nonce {swift_pairs.get(name)!r} != kotlin {kotlin_pairs.get(name)!r}")

    for label, extract in (("link", links), ("hex literal", long_hex), ("base64url token", long_b64url)):
        swift_set, kotlin_set = extract(swift_text), extract(kotlin_text)
        if swift_set != kotlin_set:
            only_swift = swift_set - kotlin_set
            only_kotlin = kotlin_set - swift_set
            failures.append(
                f"{label} multiset differs (only swift: {sorted(only_swift)[:3]}, only kotlin: {sorted(only_kotlin)[:3]})"
            )

    if failures:
        print("invite-vectors: FAIL", file=sys.stderr)
        for failure in failures:
            print(f"  - {failure}", file=sys.stderr)
        return 1
    print(
        f"invite-vectors: OK - {len(swift_pairs)} vectors, {len(CONSTANTS)} constants, "
        f"{sum(links(swift_text).values())} links agree"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
