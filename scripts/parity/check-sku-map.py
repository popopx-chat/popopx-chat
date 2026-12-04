#!/usr/bin/env python3
"""SKU baseline gate: iOS enum <-> PopopxStoreKit.storekit <-> scripts/parity/sku-map.json.

The iOS enum `PopopxNodeBadgeSku` is the only source of truth for the seven in-app products
(2 subscriptions + 2 gift cards + 3 credit tiers). This gate fails when:

  * the enum no longer declares exactly 7 cases with exactly 7 product ids;
  * `PopopxStoreKit.storekit` disagrees with the enum (it must hold 5 one-time products and
    2 subscriptions, union-equal to the enum's ids);
  * `scripts/parity/sku-map.json` drifts from the enum (wrong id, kind, period or amount);
  * the Android Google entries are not valid Play product ids mirroring the iOS ids, or the
    foss channel is not voucher redemption (ruling D-C, 2026-12-04);
  * the Android credit denominations (PopopxCommerceLimits.CREDIT_GIFT_AMOUNTS) no longer
    carry the same {100, 500, 2000} ladder as the iOS credit SKUs.

usage: python3 scripts/parity/check-sku-map.py
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
MODELS = REPO / "apps/ios/Shared/Features/BadgeCredits/PopopxBadgeCreditsModels.swift"
STOREKIT = REPO / "apps/ios/Shared/Features/BadgeCredits/PopopxStoreKit.storekit"
SKU_MAP = REPO / "scripts/parity/sku-map.json"
ANDROID_LIMITS = (
    REPO / "apps/multiplatform/common/src/commonMain/kotlin/chat/popopx/common/commerce/PopopxCommerceLimits.kt"
)

PLAY_ID = re.compile(r"^[a-z][a-z0-9_.]*$")
EXPECTED_PRODUCT_IDS = 7
EXPECTED_ONE_TIME = 5
EXPECTED_SUBSCRIPTIONS = 2


def fail(failures: list[str], message: str) -> None:
    failures.append(message)


def enum_block(text: str) -> str:
    lines = text.splitlines()
    # The colon matters: `PopopxNodeBadgeSkuKind` is declared just above and shares the prefix.
    start = next((i for i, line in enumerate(lines) if line.startswith("enum PopopxNodeBadgeSku:")), None)
    if start is None:
        raise SystemExit("sku-map: FAIL - enum PopopxNodeBadgeSku not found")
    end = next((i for i in range(start + 1, len(lines)) if lines[i] == "}"), None)
    if end is None:
        raise SystemExit("sku-map: FAIL - enum PopopxNodeBadgeSku is not closed at column 0")
    return "\n".join(lines[start : end + 1])


def swift_expectations(failures: list[str]) -> dict[str, dict]:
    block = enum_block(MODELS.read_text(encoding="utf-8"))
    cases = re.findall(r"^    case (\w+)$", block, flags=re.MULTILINE)
    products = dict(re.findall(r'case \.(\w+): "(com\.popopx\.[^"]+)"', block))
    kinds: dict[str, dict] = {}
    for case, kind, arg in re.findall(r"case \.(\w+): \.(\w+)\(([^)]+)\)", block):
        if kind == "credits":
            kinds[case] = {"kind": kind, "amount": int(arg.replace("_", ""))}
        else:
            kinds[case] = {"kind": kind, "period": arg.lstrip(".")}
    if len(cases) != EXPECTED_PRODUCT_IDS:
        fail(failures, f"enum has {len(cases)} cases, expected {EXPECTED_PRODUCT_IDS}")
    if set(cases) != set(products):
        fail(failures, f"enum cases {sorted(cases)} != productId switch cases {sorted(products)}")
    if len(kinds) != len(products):
        fail(failures, f"kind switch covers {len(kinds)} cases, productId switch covers {len(products)}")
    expected = {}
    for case, product_id in products.items():
        entry = {"productId": product_id}
        entry.update(kinds.get(case, {}))
        expected[case] = entry
    return expected


def storekit_products(failures: list[str]) -> tuple[set[str], set[str]]:
    data = json.loads(STOREKIT.read_text(encoding="utf-8"))
    one_time = {item["productID"] for item in data.get("products", [])}
    subscriptions = {
        subscription["productID"]
        for group in data.get("subscriptionGroups", [])
        for subscription in group.get("subscriptions", [])
    }
    if len(one_time) != EXPECTED_ONE_TIME:
        fail(failures, f"storekit holds {len(one_time)} one-time products, expected {EXPECTED_ONE_TIME}")
    if len(subscriptions) != EXPECTED_SUBSCRIPTIONS:
        fail(failures, f"storekit holds {len(subscriptions)} subscriptions, expected {EXPECTED_SUBSCRIPTIONS}")
    return one_time, subscriptions


def sku_map_entries(failures: list[str]) -> tuple[dict[str, dict], list[dict]]:
    data = json.loads(SKU_MAP.read_text(encoding="utf-8"))
    entries = data.get("skus", [])
    if len(entries) != EXPECTED_PRODUCT_IDS:
        fail(failures, f"sku-map has {len(entries)} entries, expected {EXPECTED_PRODUCT_IDS}")
    channels = data.get("channels", {})
    expected_channels = {"ios": "storekit2", "androidGoogle": "play-billing", "androidFoss": "voucher-redemption"}
    if channels != expected_channels:
        fail(failures, f"sku-map channels {channels} != {expected_channels}")
    by_id = {}
    for entry in entries:
        sku_id = entry.get("id")
        if sku_id in by_id:
            fail(failures, f"sku-map duplicate id {sku_id}")
        by_id[sku_id] = entry
    return by_id, entries


def android_credit_ladder(failures: list[str]) -> list[int]:
    text = ANDROID_LIMITS.read_text(encoding="utf-8")
    match = re.search(r"CREDIT_GIFT_AMOUNTS\s*=\s*listOf\(([^)]*)\)", text)
    if not match:
        fail(failures, "PopopxCommerceLimits.CREDIT_GIFT_AMOUNTS not found")
        return []
    return sorted(int(part.strip().replace("_", "")) for part in match.group(1).split(","))


def main() -> int:
    failures: list[str] = []
    expected = swift_expectations(failures)
    one_time, subscriptions = storekit_products(failures)

    enum_ids = {entry["productId"] for entry in expected.values()}
    storekit_ids = one_time | subscriptions
    if storekit_ids != enum_ids:
        fail(failures, f"storekit ids {sorted(storekit_ids)} != enum ids {sorted(enum_ids)}")
    storekit_sub_ids = {entry["productId"] for entry in expected.values() if entry.get("kind") == "subscription"}
    if subscriptions != storekit_sub_ids:
        fail(failures, f"storekit subscriptions {sorted(subscriptions)} != subscription SKUs {sorted(storekit_sub_ids)}")

    by_id, entries = sku_map_entries(failures)
    if set(by_id) != set(expected):
        fail(failures, f"sku-map ids {sorted(by_id)} != enum cases {sorted(expected)}")
    for sku_id, want in expected.items():
        entry = by_id.get(sku_id)
        if entry is None:
            continue
        if entry.get("iosProductId") != want["productId"]:
            fail(failures, f"{sku_id}: iosProductId {entry.get('iosProductId')!r} != enum {want['productId']!r}")
        if entry.get("kind") != want.get("kind"):
            fail(failures, f"{sku_id}: kind {entry.get('kind')!r} != enum {want.get('kind')!r}")
        if "period" in want and entry.get("period") != want["period"]:
            fail(failures, f"{sku_id}: period {entry.get('period')!r} != enum {want['period']!r}")
        if "amount" in want and entry.get("amount") != want["amount"]:
            fail(failures, f"{sku_id}: amount {entry.get('amount')!r} != enum {want['amount']!r}")
        google = entry.get("androidGoogle", {})
        google_id = google.get("productId", "")
        if not PLAY_ID.match(google_id):
            fail(failures, f"{sku_id}: androidGoogle.productId {google_id!r} is not a valid Play product id")
        if google_id != want["productId"]:
            fail(failures, f"{sku_id}: androidGoogle.productId {google_id!r} does not mirror the iOS id")
        expected_type = "subs" if want.get("kind") == "subscription" else "inapp"
        if google.get("type") != expected_type:
            fail(failures, f"{sku_id}: androidGoogle.type {google.get('type')!r} != {expected_type!r}")
        if expected_type == "subs" and google.get("basePlanId") != want.get("period"):
            fail(failures, f"{sku_id}: androidGoogle.basePlanId {google.get('basePlanId')!r} != {want.get('period')!r}")
        if expected_type == "inapp" and "basePlanId" in google:
            fail(failures, f"{sku_id}: one-time product must not carry basePlanId")
        if entry.get("androidFoss", {}).get("mode") != "voucher":
            fail(failures, f"{sku_id}: androidFoss.mode must be 'voucher' (ruling D-C)")

    credit_amounts = sorted(entry.get("amount", 0) for entry in entries if entry.get("kind") == "credits")
    ladder = android_credit_ladder(failures)
    if credit_amounts != ladder:
        fail(failures, f"credit ladder: iOS SKUs {credit_amounts} != Android CREDIT_GIFT_AMOUNTS {ladder}")

    if failures:
        print("sku-map: FAIL", file=sys.stderr)
        for failure in failures:
            print(f"  - {failure}", file=sys.stderr)
        return 1
    print(
        f"sku-map: OK - {len(expected)} SKUs agree across enum, .storekit and sku-map.json; "
        f"credit ladder {credit_amounts}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
