#!/usr/bin/env python3
"""Cross-check apps/commerce/sku-mapping.json against the store sources it names.

iOS side (always checked):
  - the legacy badge switch in BadgeStore.swift must define exactly the uppercase
    ids the mapping lists, keyed by the same (level, period) pairs;
  - the node badge switch in PopopxBadgeCreditsModels.swift must define exactly
    the com.popopx.* ids under the enum cases the mapping names;
  - PopopxStoreKit.storekit must reference exactly the seven node ids.

Android side (checked by default — apps/multiplatform ships in this branch):
  - the badgeStoreProductId when-table must produce exactly the mapping's
    (productId, basePlanId) pairs for the six badge combos.

--kotlin PATH (or POPOPX_ANDROID_BADGE_STORE) points the Android check at a
different checkout; without a reachable BadgeStore.kt the check is skipped.

Exit code 0 only when every reachable check passes.
"""

import argparse
import json
import os
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MAPPING_PATH = ROOT / "apps/commerce/sku-mapping.json"

KINDS = {"subscription", "oneTimePass", "giftCard", "credits", "creditGiftCard"}
LEVELS = {"supporter", "legend"}
PERIODS = {"oneMonth", "monthly", "annual"}

problems = []


def problem(where, message):
    problems.append(f"{where}: {message}")


def load_mapping(path):
    try:
        data = json.loads(path.read_text())
    except FileNotFoundError:
        problem("mapping", f"{path} does not exist")
        return None
    except json.JSONDecodeError as exc:
        problem("mapping", f"invalid JSON: {exc}")
        return None
    if data.get("version") != 1:
        problem("mapping", f"unsupported version {data.get('version')!r}")
    entries = data.get("entries")
    if not isinstance(entries, list) or not entries:
        problem("mapping", "entries must be a non-empty array")
        return None
    return data


def validate_mapping(mapping):
    intents, legacy_keys, node_cases, ios_ids, android_keys = set(), set(), set(), set(), set()
    for i, entry in enumerate(mapping["entries"]):
        where = f"mapping.entries[{i}]"
        intent = entry.get("intent")
        if not isinstance(intent, str) or not intent:
            problem(where, "missing intent")
            continue
        if intent in intents:
            problem(where, f"duplicate intent {intent!r}")
        intents.add(intent)
        if entry.get("kind") not in KINDS:
            problem(where, f"unknown kind {entry.get('kind')!r}")

        ios = entry.get("ios")
        if not isinstance(ios, dict):
            problem(where, "missing ios object")
            continue
        product_id = ios.get("productId")
        if not isinstance(product_id, str) or not product_id:
            problem(where, "missing ios.productId")
            continue
        if product_id in ios_ids:
            problem(where, f"duplicate ios.productId {product_id!r}")
        ios_ids.add(product_id)

        if ios.get("family") == "legacyBadge":
            level, period = ios.get("level"), ios.get("period")
            if level not in LEVELS:
                problem(where, f"unknown level {level!r}")
            if period not in PERIODS:
                problem(where, f"unknown period {period!r}")
            key = (level, period)
            if key in legacy_keys:
                problem(where, f"duplicate legacy combo {key}")
            legacy_keys.add(key)
        elif ios.get("family") == "nodeBadge":
            case = ios.get("case")
            if not isinstance(case, str) or not case:
                problem(where, "missing ios.case for a node sku")
            if case in node_cases:
                problem(where, f"duplicate node case {case!r}")
            node_cases.add(case)
            if not product_id.startswith("com.popopx."):
                problem(where, f"node sku {product_id!r} does not start with com.popopx.")
        else:
            problem(where, f"unknown ios.family {ios.get('family')!r}")

        android = entry.get("android")
        if android is None:
            if not isinstance(entry.get("unmatchedReason"), str) or not entry["unmatchedReason"].strip():
                problem(where, "android: null needs a non-empty unmatchedReason")
        elif isinstance(android, dict):
            android_id = android.get("productId")
            if not isinstance(android_id, str) or not android_id:
                problem(where, "missing android.productId")
            if "basePlanId" not in android:
                problem(where, "android entry must state basePlanId (null for one-time)")
            key = (android_id, android.get("basePlanId"))
            if key in android_keys:
                problem(where, f"duplicate android purchase {key}")
            android_keys.add(key)
        else:
            problem(where, "android must be an object or null")
    return legacy_keys, node_cases, ios_ids


def check_ios_legacy(mapping):
    path = ROOT / mapping["sources"]["iosLegacyBadges"]
    try:
        text = path.read_text()
    except FileNotFoundError:
        problem("ios.legacy", f"{path} does not exist")
        return
    found = {}
    for level, period, product_id in re.findall(r'case \(\.(\w+), \.(\w+)\):\s*"([^"]+)"', text):
        if (level, period) in found:
            problem("ios.legacy", f"duplicate switch arm ({level}, {period})")
        found[(level, period)] = product_id
    expected = {
        (e["ios"]["level"], e["ios"]["period"]): e["ios"]["productId"]
        for e in mapping["entries"]
        if e["ios"]["family"] == "legacyBadge"
    }
    for key in sorted(set(found) - set(expected)):
        problem("ios.legacy", f"BadgeStore.swift defines {found[key]!r} for {key}, the mapping does not")
    for key in sorted(set(expected) - set(found)):
        problem("ios.legacy", f"the mapping lists {expected[key]!r} for {key}, BadgeStore.swift does not")
    for key in sorted(set(found) & set(expected)):
        if found[key] != expected[key]:
            problem("ios.legacy", f"{key}: BadgeStore.swift says {found[key]!r}, the mapping says {expected[key]!r}")
    if not found:
        problem("ios.legacy", "found no switch arms — the parser lost its target")


def check_ios_node(mapping):
    path = ROOT / mapping["sources"]["iosNodeSkus"]
    try:
        text = path.read_text()
    except FileNotFoundError:
        problem("ios.node", f"{path} does not exist")
        return
    found = {}
    for case, product_id in re.findall(r'case \.(\w+):\s*"(com\.popopx\.[A-Za-z0-9.]+)"', text):
        if case in found and found[case] != product_id:
            problem("ios.node", f"duplicate arm {case} with two ids")
        found[case] = product_id
    expected = {
        e["ios"]["case"]: e["ios"]["productId"]
        for e in mapping["entries"]
        if e["ios"]["family"] == "nodeBadge"
    }
    for case in sorted(set(found) - set(expected)):
        problem("ios.node", f"PopopxBadgeCreditsModels.swift defines {found[case]!r} for .{case}, the mapping does not")
    for case in sorted(set(expected) - set(found)):
        problem("ios.node", f"the mapping lists {expected[case]!r} for .{case}, the source does not")
    for case in sorted(set(found) & set(expected)):
        if found[case] != expected[case]:
            problem("ios.node", f".{case}: source says {found[case]!r}, the mapping says {expected[case]!r}")
    if not found:
        problem("ios.node", "found no switch arms — the parser lost its target")


def check_storekit(mapping):
    path = ROOT / mapping["sources"]["iosStoreKitConfig"]
    try:
        config = json.loads(path.read_text())
    except FileNotFoundError:
        problem("ios.storekit", f"{path} does not exist")
        return
    except json.JSONDecodeError as exc:
        problem("ios.storekit", f"invalid JSON: {exc}")
        return
    ids = set()

    def walk(node):
        if isinstance(node, dict):
            if isinstance(node.get("productID"), str):
                ids.add(node["productID"])
            for value in node.values():
                walk(value)
        elif isinstance(node, list):
            for value in node:
                walk(value)

    walk(config)
    expected = {
        e["ios"]["productId"] for e in mapping["entries"] if e["ios"]["family"] == "nodeBadge"
    }
    for missing in sorted(expected - ids):
        problem("ios.storekit", f"the StoreKit configuration does not reference {missing!r}")
    for extra in sorted(ids - expected):
        problem("ios.storekit", f"the StoreKit configuration references {extra!r}, the mapping does not")


KOTLIN_PERIOD = {"onemonth": "oneMonth", "monthly": "monthly", "annual": "annual"}


def check_android(mapping, kotlin_path):
    if kotlin_path is None:
        print("SKU MAPPING: kotlin check SKIPPED (BadgeStore.kt not found; pass --kotlin)")
        return "skipped"
    try:
        text = kotlin_path.read_text()
    except FileNotFoundError:
        problem("android", f"{kotlin_path} does not exist")
        return "checked"
    level, period = None, None
    found = {}
    for number, line in enumerate(text.splitlines(), start=1):
        match = re.search(r"BadgeLevel\.(\w+)\s*->", line)
        if match:
            level = match.group(1).lower()
        match = re.search(r"BadgePeriod\.(\w+)\s*->", line)
        if match:
            period = KOTLIN_PERIOD.get(match.group(1).lower())
        match = re.search(r'BadgeStoreProductId\("([^"]+)"(?:,\s*"([^"]+)")?\)', line)
        if match:
            if not level or not period:
                problem("android", f"line {number}: product id outside a level/period branch")
                continue
            found[(level, period)] = (match.group(1), match.group(2))
    expected = {
        (e["ios"]["level"], e["ios"]["period"]): (e["android"]["productId"], e["android"]["basePlanId"])
        for e in mapping["entries"]
        if e["android"] is not None
    }
    for key in sorted(set(found) - set(expected)):
        problem("android", f"BadgeStore.kt defines {found[key]} for {key}, the mapping does not")
    for key in sorted(set(expected) - set(found)):
        problem("android", f"the mapping lists {expected[key]} for {key}, BadgeStore.kt does not")
    for key in sorted(set(found) & set(expected)):
        if found[key] != expected[key]:
            problem("android", f"{key}: BadgeStore.kt says {found[key]}, the mapping says {expected[key]}")
    if not found:
        problem("android", "found no BadgeStoreProductId table — the parser lost its target")
    return "checked"


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="verify (default; kept for symmetry with other gates)")
    parser.add_argument("--mapping", type=Path, default=MAPPING_PATH, help="path to sku-mapping.json")
    parser.add_argument(
        "--kotlin",
        type=Path,
        default=None,
        help="path to the Android BadgeStore.kt (falls back to POPOPX_ANDROID_BADGE_STORE)",
    )
    args = parser.parse_args()

    mapping = load_mapping(args.mapping)
    if mapping is None:
        for line in problems:
            print(f"SKU MAPPING: {line}")
        print(f"SKU MAPPING FAILED: {len(problems)} problem(s)")
        return 1

    validate_mapping(mapping)
    check_ios_legacy(mapping)
    check_ios_node(mapping)
    check_storekit(mapping)

    kotlin_path = args.kotlin
    if kotlin_path is None and os.environ.get("POPOPX_ANDROID_BADGE_STORE"):
        kotlin_path = Path(os.environ["POPOPX_ANDROID_BADGE_STORE"])
    if kotlin_path is None:
        candidate = ROOT / mapping["sources"]["androidBadges"]
        if candidate.exists():
            kotlin_path = candidate
    android_state = check_android(mapping, kotlin_path)

    if problems:
        for line in problems:
            print(f"SKU MAPPING: {line}")
        print(f"SKU MAPPING FAILED: {len(problems)} problem(s)")
        return 1

    legacy = sum(1 for e in mapping["entries"] if e["ios"]["family"] == "legacyBadge")
    node = sum(1 for e in mapping["entries"] if e["ios"]["family"] == "nodeBadge")
    print(
        f"SKU MAPPING OK: {len(mapping['entries'])} entries "
        f"({legacy} legacy badge <-> Android, {node} node App-Store-only); "
        f"storekit {node}/{node}; kotlin={android_state}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
