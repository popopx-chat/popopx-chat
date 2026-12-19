#!/usr/bin/env python3
"""Canonical build-time obfuscator for the POPOPX preset SMP / XFTP node lists.

This script is the cross-platform contract (iOS, macOS, Android): every platform
reads the same git-ignored env file, derives the same key, and ships the same
segmented-XOR / shuffled-segment C tables. Only the consumer differs per platform.

Input contract -- `local/private-servers/preset-nodes.env` (git-ignored):

    # bare hostnames, comma or whitespace separated
    NODE_SMP_SERVERS=smp1.example.org,smp2.example.org
    NODE_XFTP_SERVERS="xftp1.example.org, xftp2.example.org"

* Keys: exactly `NODE_SMP_SERVERS` and `NODE_XFTP_SERVERS`; unknown keys are an
  error so a typo cannot silently ship a fallback build.
* Values: hostnames only (no scheme, port, path, key hash). Lowercase RFC 1123
  label syntax, at least two labels. Empty value = fallback for that kind.
* A missing file (CI / open-source builds) = deterministic fallback to the
  `example.invalid` placeholders that mirror `src/Popopx/Chat/Operators/Presets.hs`.

Wire format of one kind:
* payload   = hosts joined with "\n" (UTF-8, no trailing newline)
* key       = SHA-256("popopx-preset-nodes-v1|" + kind + "|" + payload)
* segments  = ceil(len(payload) / 16), zero-padded; at most 255 segments
* stream[i] = SHA-256("stream|" + key + u32le(i))[:16]      (per-segment keystream)
* order[i]  = slot of logical segment i in a key-derived permutation of 0..n-1
* data[order[i]*16 .. +16] = plaintext_segment[i] XOR stream[i]

The C decoder (`apps/ios/POPOPXChat/PopopxPresetNodes.c`) only reorders and
XORs -- no crypto code in C -- and wipes its scratch buffer before returning.

Provenance markers: for each kind the generated C also carries
`const int popopx_preset_nodes_<kind>_injected = 0|1`, 1 only when that kind's
payload came from the env file. The Haskell core reads these through
`src/Popopx/Chat/Operators/PresetNodes.hs` and substitutes its static lists
only for injected kinds, so a stale placeholder table compiled into a static
library can never shadow freshly injected data (and vice versa).

Usage:
    python3 scripts/preset-nodes/generate.py [--env PATH] [--out PATH]
                                             [--require-env] [--source-label TEXT]

`--env` defaults to `local/private-servers/preset-nodes.env` (environment
override: POPOPX_PRESET_NODES_ENV). With --require-env a missing file aborts
instead of falling back (prod builds use this so a lost file cannot ship
placeholder nodes silently).
"""

import argparse
import hashlib
import os
import re
import struct
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
DEFAULT_ENV = os.path.join(ROOT, "local", "private-servers", "preset-nodes.env")
DEFAULT_OUT = os.path.join(ROOT, "apps", "ios", "POPOPXChat", "PopopxPresetNodesData.generated.c")

KIND_KEYS = {"smp": "NODE_SMP_SERVERS", "xftp": "NODE_XFTP_SERVERS"}
KINDS = ("smp", "xftp")

# Mirrors the static placeholder lists in Presets.hs (preset-domain gate keeps
# that file authoritative for the example.invalid cluster).
FALLBACK = {
    "smp": [
        "smp1.example.invalid", "smp2.example.invalid", "smp3.example.invalid",
        "smp4.example.invalid", "smp5.example.invalid", "smp6.example.invalid",
        "smp7.example.invalid", "smp8.example.invalid",
        "s1.example.invalid", "s2.example.invalid", "s3.example.invalid",
        "s4.example.invalid", "s5.example.invalid",
    ],
    "xftp": [
        "xftp1.example.invalid", "xftp6.example.invalid", "xftp8.example.invalid",
        "x1.example.invalid", "x2.example.invalid",
    ],
}

SEGMENT = 16
MAX_SEGMENTS = 255
HOST_RE = re.compile(r"^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$")


def parse_env_text(text):
    """Parses the preset-nodes.env contract. Returns {kind: [hosts] or None}."""
    found = {}
    for lineno, raw in enumerate(text.splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if "=" not in line:
            raise ValueError(f"line {lineno}: expected KEY=VALUE, got {line!r}")
        key, _, value = line.partition("=")
        key = key.strip()
        value = value.strip()
        if key not in KIND_KEYS.values():
            raise ValueError(f"line {lineno}: unknown key {key!r} (expected {sorted(KIND_KEYS.values())})")
        if len(value) >= 2 and value[0] == value[-1] == '"':
            value = value[1:-1]
        hosts = [h for h in re.split(r"[,\s]+", value) if h]
        for host in hosts:
            if not HOST_RE.match(host):
                raise ValueError(f"line {lineno}: {host!r} is not a bare lowercase hostname")
        kind = next(k for k, v in KIND_KEYS.items() if v == key)
        found[kind] = hosts
    return found


def load_payloads(env_path, require_env):
    """Returns ({kind: payload str}, {kind: injected bool}, source label)."""
    hosts_by_kind = {}
    if env_path and os.path.exists(env_path):
        with open(env_path, "r", encoding="utf-8") as f:
            found = parse_env_text(f.read())
        for kind in KINDS:
            hosts = found.get(kind)
            if hosts:
                hosts_by_kind[kind] = hosts
        label = "preset-nodes.env"
    elif require_env:
        raise SystemExit(f"generate.py: --require-env but {env_path} does not exist")
    else:
        label = "fallback"
    payloads = {}
    injected = {}
    for kind in KINDS:
        hosts = hosts_by_kind.get(kind)
        injected[kind] = hosts is not None
        payload = "\n".join(hosts if hosts is not None else FALLBACK[kind])
        if not (1 <= len(payload.encode("utf-8")) <= MAX_SEGMENTS * SEGMENT):
            raise SystemExit(f"generate.py: {kind} payload is {len(payload)} bytes, must be 1..{MAX_SEGMENTS * SEGMENT}")
        payloads[kind] = payload
    return payloads, injected, label


def encode(payload, kind):
    """Encodes one payload into the C table arrays."""
    data = payload.encode("utf-8")
    n = (len(data) + SEGMENT - 1) // SEGMENT
    key = hashlib.sha256(b"popopx-preset-nodes-v1|" + kind.encode() + b"|" + data).digest()
    ranks = sorted(range(n), key=lambda i: hashlib.sha256(b"order|" + key + struct.pack("<I", i)).digest())
    order = [0] * n
    for slot, i in enumerate(ranks):
        order[i] = slot
    stored = bytearray(n * SEGMENT)
    stream = bytearray()
    for i in range(n):
        ks = hashlib.sha256(b"stream|" + key + struct.pack("<I", i)).digest()[:SEGMENT]
        stream.extend(ks)
        chunk = data[i * SEGMENT:(i + 1) * SEGMENT].ljust(SEGMENT, b"\x00")
        stored[order[i] * SEGMENT:(order[i] + 1) * SEGMENT] = bytes(a ^ b for a, b in zip(chunk, ks))
    return {"length": len(data), "order": order, "stream": bytes(stream), "data": bytes(stored)}


def decode_reference(tables):
    """Independent decoder used by tests and by the post-write self-check."""
    n = len(tables["order"])
    out = bytearray()
    for i in range(n):
        base = tables["order"][i] * SEGMENT
        out.extend(tables["data"][base + j] ^ tables["stream"][i * SEGMENT + j] for j in range(SEGMENT))
    return bytes(out[:tables["length"]]).decode("utf-8")


def _c_array(name, values, ctype):
    body = ", ".join(f"0x{v:02x}" for v in values)
    return f"const {ctype} {name}[{len(values)}] = {{ {body} }};\n"


def render_c(encoded, label, injected):
    lines = [
        "/* Generated by scripts/preset-nodes/generate.py -- do not edit. */\n",
        f"/* source: {label} */\n",
        "#include <stdint.h>\n\n",
    ]
    for kind in KINDS:
        t = encoded[kind]
        prefix = f"popopx_preset_nodes_{kind}"
        lines.append(f"const int {prefix}_injected = {1 if injected[kind] else 0};\n")
        lines.append(f"const uint32_t {prefix}_length = {t['length']};\n")
        lines.append(_c_array(f"{prefix}_order", t["order"], "uint8_t"))
        lines.append(_c_array(f"{prefix}_stream", t["stream"], "unsigned char"))
        lines.append(_c_array(f"{prefix}_data", t["data"], "unsigned char"))
        lines.append("\n")
    return "".join(lines)


def parse_rendered(text):
    """Reads the emitted C back into table dicts (self-check after write)."""
    tables = {}
    for kind in KINDS:
        prefix = f"popopx_preset_nodes_{kind}"

        def array(name, ctype):
            m = re.search(rf"const {ctype} {prefix}_{name}\[(\d+)\] = {{ ([^}}]*) }};", text)
            if not m:
                raise ValueError(f"{prefix}_{name} missing from rendered C")
            return [int(x, 16) for x in m.group(2).split(", ")]

        length = re.search(rf"const uint32_t {prefix}_length = (\d+);", text)
        if not length:
            raise ValueError(f"{prefix}_length missing from rendered C")
        injected = re.search(rf"const int {prefix}_injected = ([01]);", text)
        if not injected:
            raise ValueError(f"{prefix}_injected missing from rendered C")
        tables[kind] = {
            "length": int(length.group(1)),
            "injected": int(injected.group(1)),
            "order": array("order", "uint8_t"),
            "stream": bytes(array("stream", "unsigned char")),
            "data": bytes(array("data", "unsigned char")),
        }
    return tables


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--env", default=os.environ.get("POPOPX_PRESET_NODES_ENV", DEFAULT_ENV))
    parser.add_argument("--out", default=DEFAULT_OUT)
    parser.add_argument("--require-env", action="store_true")
    parser.add_argument("--source-label", default=None)
    args = parser.parse_args(argv)

    payloads, injected, label = load_payloads(args.env, args.require_env)
    if args.source_label:
        label = args.source_label
    encoded = {kind: encode(payloads[kind], kind) for kind in KINDS}
    for kind in KINDS:
        if decode_reference(encoded[kind]) != payloads[kind]:
            raise SystemExit(f"generate.py: {kind} roundtrip failed before write")
    text = render_c(encoded, label, injected)
    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    tmp = args.out + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(text)
    os.replace(tmp, args.out)
    # Verify what actually landed on disk, not what we computed.
    with open(args.out, "r", encoding="utf-8") as f:
        written = f.read()
    if written != text:
        raise SystemExit("generate.py: written file differs from rendered text")
    landed = parse_rendered(written)
    for kind in KINDS:
        if decode_reference(landed[kind]) != payloads[kind]:
            raise SystemExit(f"generate.py: {kind} roundtrip failed after write")
    print(f"generate.py: wrote {args.out} (source: {label}; "
          + ", ".join(f"{k}={len(payloads[k].encode())}B" for k in KINDS) + ")", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
