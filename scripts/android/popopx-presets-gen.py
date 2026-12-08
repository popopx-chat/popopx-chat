#!/usr/bin/env python3
"""Generate the obfuscated operator preset table (cpp/presets/popopx_presets_gen.c).

Reads the git-ignored operator config:
  * channel / bot URIs from the private copy of PopopxServerConfigSignalHandler.swift
  * the team URI from the git-ignored apps/ios/Local.xcconfig (POPOPX_TEAM_URL)
  * optional offline-bootstrap node lists from local/private-servers/preset-nodes.env:
        NODE_SMP_SERVERS=smp://key@host1,smp://key@host2
        NODE_XFTP_SERVERS=xftp://key@host1

and writes a C table of five entries (channel, bot, team, SMP list, XFTP list), each XOR-obfuscated with a
keystream derived from a seed over the plaintext bundle and stored out of order. The same private input
always produces byte-identical output, so the artifact is reproducible.

Threat model: this keeps the values out of plain `strings` output of the library and the APK. It is
obfuscation, not encryption - the keystream ships beside the ciphertext. The values the app dials are
delivered at runtime by the signed configuration channel either way; this table is the offline bootstrap.

Never prints a value: only counts and byte sizes. A missing/unreadable source is an error; this script is
only ever run for operator builds (scripts/android/build-local-prod-apks.sh).

usage: popopx-presets-gen.py --out <file> [--swift <file>] [--xcconfig <file>] [--env <file>]
"""

import argparse
import hashlib
import os
import re
import sys

KINDS = ["channel", "bot", "team", "smp", "xftp"]
SEED_LABEL = b"popopx-presets-v1"


def fail(message):
    print(f"error: {message}", file=sys.stderr)
    sys.exit(1)


def read_text(path, what):
    try:
        with open(path, "r", encoding="utf-8") as handle:
            return handle.read()
    except OSError as exc:
        fail(f"cannot read {what} at {path}: {exc.strerror}")


def extract_swift_uris(path):
    text = read_text(path, "the private server-config handler")
    channel = re.search(r'officialConfigChannelURI = "([^"]*)"', text)
    bot = re.search(r'officialConfigBotURI = "([^"]*)"', text)
    if not channel or not channel.group(1):
        fail(f"no officialConfigChannelURI value in {path}")
    if not bot or not bot.group(1):
        fail(f"no officialConfigBotURI value in {path}")
    return channel.group(1), bot.group(1)


def extract_team_uri(path):
    text = read_text(path, "the local xcconfig")
    match = re.search(r"^[ \t]*POPOPX_TEAM_URL[ \t]*=[ \t]*([^ \t\r\n]+)", text, re.MULTILINE)
    if not match:
        fail(f"no POPOPX_TEAM_URL value in {path}")
    return match.group(1)


def extract_env_lists(path):
    """NODE_SMP_SERVERS / NODE_XFTP_SERVERS, comma-separated. Absent file means empty lists; a file present
    without either key is treated as a mistake, not as 'no lists'."""
    if not os.path.isfile(path):
        return "", ""
    values = {}
    for line in read_text(path, "the preset-nodes env").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        name, sep, value = line.partition("=")
        if not sep:
            fail(f"preset-nodes env line without '=': {path}")
        name = name.strip()
        if name in ("NODE_SMP_SERVERS", "NODE_XFTP_SERVERS"):
            values[name] = value.strip()
    if not values:
        fail(f"preset-nodes env has neither NODE_SMP_SERVERS nor NODE_XFTP_SERVERS: {path}")
    return values.get("NODE_SMP_SERVERS", ""), values.get("NODE_XFTP_SERVERS", "")


def normalize(value, what):
    if "\n" in value or "\r" in value:
        fail(f"a {what} value contains a line break")
    if len(value) > 65535:
        fail(f"the {what} value exceeds 65535 bytes")
    return value.encode("utf-8")


def seed_for(segments):
    digest = hashlib.sha256()
    digest.update(SEED_LABEL)
    digest.update(b"\x00")
    for segment in segments:
        digest.update(len(segment).to_bytes(4, "little"))
        digest.update(segment)
    return digest.digest()


def keystream(seed, kind, length):
    blocks = bytearray()
    counter = 0
    while len(blocks) < length:
        blocks.extend(hashlib.sha256(seed + kind.to_bytes(2, "little") + counter.to_bytes(4, "little")).digest())
        counter += 1
    return bytes(blocks[:length])


def xor(data, stream):
    return bytes(a ^ b for a, b in zip(data, stream))


def c_bytes(name, data, per_line=20):
    lines = [f"const unsigned char {name}[] = {{"]
    for start in range(0, len(data), per_line):
        chunk = data[start:start + per_line]
        lines.append("  " + ", ".join(f"0x{byte:02x}" for byte in chunk) + ",")
    if not data:
        lines.append("  0x00,")
    lines.append("};")
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description="Generate the obfuscated operator preset table.")
    parser.add_argument("--out", required=True, help="the popopx_presets_gen.c to write")
    parser.add_argument("--swift", default=None, help="private PopopxServerConfigSignalHandler.swift")
    parser.add_argument("--xcconfig", default=None, help="Local.xcconfig carrying POPOPX_TEAM_URL")
    parser.add_argument("--env", default=None, help="preset-nodes.env with the node lists (optional)")
    args = parser.parse_args()

    repo_root = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    swift = args.swift or os.path.join(
        repo_root, "local/private-servers/overrides/apps/ios/Shared/Features/ServerConfigSync/PopopxServerConfigSignalHandler.swift"
    )
    xcconfig = args.xcconfig
    if xcconfig is None:
        candidates = [
            os.path.join(repo_root, "local/private-servers/overrides/apps/ios/Local.xcconfig"),
            os.path.join(repo_root, "apps/ios/Local.xcconfig"),
            os.path.join(repo_root, "..", "popopx-chat", "apps/ios/Local.xcconfig"),
        ]
        xcconfig = next((c for c in candidates if os.path.isfile(c)), candidates[0])
    env = args.env or os.path.join(repo_root, "local/private-servers/preset-nodes.env")

    channel, bot = extract_swift_uris(swift)
    team = extract_team_uri(xcconfig)
    smp, xftp = extract_env_lists(env)
    plain = [
        normalize(channel, "channel"),
        normalize(bot, "bot"),
        normalize(team, "team"),
        normalize(smp, "NODE_SMP_SERVERS"),
        normalize(xftp, "NODE_XFTP_SERVERS"),
    ]

    seed = seed_for(plain)
    order = sorted(range(len(KINDS)), key=lambda kind: hashlib.sha256(seed + b"order" + bytes([kind])).digest())
    cipher = bytearray()
    stream = bytearray()
    offsets = [0] * len(KINDS)
    for kind in order:
        offsets[kind] = len(cipher)
        key = keystream(seed, kind, len(plain[kind]))
        cipher.extend(xor(plain[kind], key))
        stream.extend(key)

    lengths = ", ".join(str(len(segment)) for segment in plain)
    offs = ", ".join(str(offset) for offset in offsets)
    body = "\n\n".join(
        [
            "/* Generated by scripts/android/popopx-presets-gen.py from the git-ignored operator config.\n"
            " * Do not commit; the tracked default is popopx_presets_default.c. */\n"
            '#include "popopx_presets.h"',
            c_bytes("popopx_presets_cipher", bytes(cipher)),
            c_bytes("popopx_presets_keystream", bytes(stream)),
            f"const unsigned short popopx_presets_seg_len[POPOPX_PRESET_KIND_COUNT] = {{ {lengths} }};",
            f"const unsigned short popopx_presets_seg_off[POPOPX_PRESET_KIND_COUNT] = {{ {offs} }};",
        ]
    )

    out_dir = os.path.dirname(os.path.abspath(args.out))
    os.makedirs(out_dir, exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as handle:
        handle.write(body + "\n")

    non_empty = sum(1 for segment in plain if segment)
    print(f"presets: encoded {len(KINDS)} entries ({non_empty} non-empty), cipher {len(cipher)} bytes -> {args.out}")


if __name__ == "__main__":
    main()
