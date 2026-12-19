#!/usr/bin/env python3
"""Build-time obfuscator for the POPOPX ICE (STUN/TURN) server records.

Same wire format and key derivation as the preset-node lists (see generate.py, whose
`encode` / `decode_reference` / `_c_array` this script imports): segmented XOR with a
key-derived shuffled segment order, decoded by the C runtime `PopopxIceServers.c` with no
crypto code in C. The Kotlin side reads the decoded record list through
`chat.popopx.common.cfgsec.PopopxIceServers`.

Input contract -- the operator's git-ignored iOS `Local.xcconfig` (the same file the iOS
client injects its call relay configuration from, so both ends of a call agree):

    POPOPX_STUN_URI=stun:stun1.example.org:443, stun:stun2.example.org:443
    POPOPX_TURN_URI=turn:turn1.example.org:443, turn:turn2.example.org:443
    POPOPX_TURN_USERNAME=<shared username>
    POPOPX_TURN_CREDENTIAL=<shared credential>

* Endpoints are comma separated; scheme is stun/stuns/turn/turns (an `https://` prefix is
  accepted as a port-443 shorthand, mirroring the iOS parser). Query strings are dropped.
* A TURN endpoint may carry an inline `user:credential@` pair; otherwise it uses the shared
  POPOPX_TURN_USERNAME / POPOPX_TURN_CREDENTIAL pair. An endpoint with no usable pair fails
  the build -- shipping STUN-only would silently leave calls without a relay.
* Each TURN endpoint contributes BOTH `turn:<host>:<port>?transport=tcp` and
  `turns:<host>:<port>?transport=tcp` urls, grouped per credential pair, exactly like the
  iOS injected list.
* Payload = records joined with "\n", one per line: `<username>\t<credential>\t<url> <url> ...`
  (STUN urls share one credential-less record). Fallback payload (no file) = a single "\n":
  no records, so a build without operator configuration has no ICE servers at all.
* The generated C carries `const int popopx_ice_servers_injected = 0|1`.

Usage:
    python3 scripts/preset-nodes/generate_ice.py [--xcconfig PATH] [--out PATH]
                                                 [--require-env] [--fallback]

Candidate xcconfig locations (first hit wins; override: POPOPX_ICE_XCCONFIG):
    local/private-servers/overrides/apps/ios/Local.xcconfig
    apps/ios/Local.xcconfig
    ../popopx-chat/apps/ios/Local.xcconfig
With --require-env a missing file aborts instead of falling back; --fallback always emits
the committed fallback table (used to regenerate the tracked default).
"""

import argparse
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import generate as wire  # the isomorphic segmented-XOR contract

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
DEFAULT_OUT = os.path.join(
    ROOT, "apps", "multiplatform", "common", "src", "commonMain", "cpp", "presets",
    "PopopxIceServersData.generated.c",
)
CANDIDATE_XCCONFIGS = (
    os.path.join(ROOT, "local", "private-servers", "overrides", "apps", "ios", "Local.xcconfig"),
    os.path.join(ROOT, "apps", "ios", "Local.xcconfig"),
    os.path.join(os.path.dirname(ROOT), "popopx-chat", "apps", "ios", "Local.xcconfig"),
)

KIND = "ice"
FALLBACK_PAYLOAD = "\n"
KEYS = ("POPOPX_STUN_URI", "POPOPX_TURN_URI", "POPOPX_TURN_USERNAME", "POPOPX_TURN_CREDENTIAL")
HOST_RE = re.compile(r"^[a-z0-9]([a-z0-9.-]*[a-z0-9])?$")
CRED_RE = re.compile(r"^[^\s\x00-\x1f@]+$")
URL_TAIL_RE = re.compile(r"^[a-z0-9._:?&=%+-]+$")


def parse_xcconfig_text(text):
    """Reads the ICE keys out of an xcconfig. Returns {key: value}; '//' comments are
    stripped only when not preceded by ':' so `https://` survives."""
    found = {}
    for raw in text.splitlines():
        line = re.sub(r"(?<!:)//.*$", "", raw).strip()
        if not line or line.startswith("#"):
            continue
        if "=" not in line:
            continue
        key, _, value = line.partition("=")
        key = key.strip()
        if key in KEYS:
            if key in found:
                raise ValueError(f"duplicate {key} in xcconfig")
            found[key] = value.strip()
    return found


def split_endpoints(value, key):
    endpoints = [e.strip() for e in value.split(",") if e.strip()]
    for endpoint in endpoints:
        if "$(" in endpoint or "${" in endpoint:
            raise ValueError(f"{key}: unexpanded variable in {endpoint!r}")
    return endpoints


def parse_endpoint(raw):
    """scheme:[user[:credential]@]host[:port][?query] -> dict, mirroring the iOS parser."""
    scheme, sep, rest = raw.partition(":")
    scheme = scheme.strip().lower()
    if not sep or scheme not in ("stun", "stuns", "turn", "turns", "https"):
        raise ValueError(f"unsupported ICE endpoint scheme in {raw!r}")
    rest = rest.split("?", 1)[0].strip()
    username = credential = None
    if "@" in rest:
        creds, rest = rest.rsplit("@", 1)
        if ":" in creds:
            user, _, password = creds.partition(":")
            username, credential = user, password
        else:
            username = creds
        if not username or not credential:
            raise ValueError(f"incomplete inline credential in {raw!r}")
        if not CRED_RE.match(username) or not CRED_RE.match(credential):
            raise ValueError(f"unsupported characters in inline credential of {raw!r}")
    shorthand_port = None
    if rest.lower().startswith("//"):
        rest = rest[2:]
    if scheme == "https":
        shorthand_port = 443
    parts = rest.split(":")
    if len(parts) == 2:
        host, port_text = parts[0], parts[1]
        if not port_text.isdigit() or not 1 <= int(port_text) <= 65535:
            raise ValueError(f"invalid port in {raw!r}")
        port = int(port_text)
    elif len(parts) == 1 and shorthand_port is not None:
        host, port = parts[0], shorthand_port
    else:
        raise ValueError(f"invalid host:port in {raw!r}")
    host = host.strip().lower()
    if not HOST_RE.match(host):
        raise ValueError(f"invalid hostname in {raw!r}")
    if host.endswith(".invalid"):
        raise ValueError(f"placeholder host in {raw!r} -- refusing to inject a non-routable endpoint")
    if scheme == "https":
        return {"scheme": "turn", "host": host, "port": port, "username": username, "credential": credential}
    return {"scheme": scheme, "host": host, "port": port, "username": username, "credential": credential}


def build_payload(config):
    """Turns the xcconfig ICE keys into the record payload. Returns (payload, counts)."""
    if "POPOPX_STUN_URI" not in config:
        raise ValueError("POPOPX_STUN_URI is missing -- a call relay build needs at least one STUN server")
    if "POPOPX_TURN_URI" not in config:
        raise ValueError("POPOPX_TURN_URI is missing -- shipping STUN-only would leave calls without a relay")
    stun = [parse_endpoint(e) for e in split_endpoints(config["POPOPX_STUN_URI"], "POPOPX_STUN_URI")]
    turn = [parse_endpoint(e) for e in split_endpoints(config["POPOPX_TURN_URI"], "POPOPX_TURN_URI")]
    for endpoint in stun:
        if endpoint["scheme"] not in ("stun", "stuns"):
            raise ValueError("POPOPX_STUN_URI entry is not a stun/stuns endpoint")
    for endpoint in turn:
        if endpoint["scheme"] not in ("turn", "turns"):
            raise ValueError("POPOPX_TURN_URI entry is not a turn/turns endpoint")
    if not stun:
        raise ValueError("POPOPX_STUN_URI has no endpoints")
    if not turn:
        raise ValueError("POPOPX_TURN_URI has no endpoints")
    shared_user = config.get("POPOPX_TURN_USERNAME") or None
    shared_cred = config.get("POPOPX_TURN_CREDENTIAL") or None
    if (shared_user is None) != (shared_cred is None):
        raise ValueError("POPOPX_TURN_USERNAME and POPOPX_TURN_CREDENTIAL must be set together")
    if shared_user is not None and (not CRED_RE.match(shared_user) or not CRED_RE.match(shared_cred)):
        raise ValueError("unsupported characters in POPOPX_TURN_USERNAME / POPOPX_TURN_CREDENTIAL")

    stun_urls = []
    for endpoint in stun:
        stun_urls.append(f"{endpoint['scheme']}:{endpoint['host']}:{endpoint['port']}")
    for url in stun_urls:
        if not URL_TAIL_RE.match(url):
            raise ValueError(f"unsupported characters in generated stun url {url!r}")

    groups = {}
    order = []
    turn_urls_total = 0
    for endpoint in turn:
        username, credential = endpoint["username"], endpoint["credential"]
        if username is None or credential is None:
            if shared_user is None:
                raise ValueError(f"TURN endpoint {endpoint['host']}:{endpoint['port']} has no credential pair")
            username, credential = shared_user, shared_cred
        pair = (username, credential)
        if pair not in groups:
            groups[pair] = []
            order.append(pair)
        for scheme in ("turn", "turns"):
            url = f"{scheme}:{endpoint['host']}:{endpoint['port']}?transport=tcp"
            if not URL_TAIL_RE.match(url):
                raise ValueError(f"unsupported characters in generated turn url {url!r}")
            if url not in groups[pair]:
                groups[pair].append(url)
                turn_urls_total += 1

    lines = ["\t\t" + " ".join(stun_urls)]
    for pair in order:
        lines.append(pair[0] + "\t" + pair[1] + "\t" + " ".join(groups[pair]))
    payload = "\n".join(lines)
    if not (1 <= len(payload.encode("utf-8")) <= wire.MAX_SEGMENTS * wire.SEGMENT):
        raise ValueError(f"payload is {len(payload.encode())} bytes, must be 1..{wire.MAX_SEGMENTS * wire.SEGMENT}")
    counts = {"stun_urls": len(stun_urls), "turn_groups": len(order), "turn_urls": turn_urls_total}
    return payload, counts


def render_c(encoded, label, injected):
    lines = [
        "/* Generated by scripts/preset-nodes/generate_ice.py -- do not edit. */\n",
        f"/* source: {label} */\n",
        "#include <stdint.h>\n\n",
        f"const int popopx_ice_servers_injected = {1 if injected else 0};\n",
        f"const uint32_t popopx_ice_servers_length = {encoded['length']};\n",
        wire._c_array("popopx_ice_servers_order", encoded["order"], "uint8_t"),
        wire._c_array("popopx_ice_servers_stream", encoded["stream"], "unsigned char"),
        wire._c_array("popopx_ice_servers_data", encoded["data"], "unsigned char"),
    ]
    return "".join(lines)


def parse_rendered(text):
    """Reads the emitted C back into a table dict (self-check after write)."""

    def array(name, ctype):
        m = re.search(rf"const {ctype} popopx_ice_servers_{name}\[(\d+)\] = {{ ([^}}]*) }};", text)
        if not m:
            raise ValueError(f"popopx_ice_servers_{name} missing from rendered C")
        return [int(x, 16) for x in m.group(2).split(", ")]

    length = re.search(r"const uint32_t popopx_ice_servers_length = (\d+);", text)
    injected = re.search(r"const int popopx_ice_servers_injected = ([01]);", text)
    if not length or not injected:
        raise ValueError("length/injected markers missing from rendered C")
    return {
        "length": int(length.group(1)),
        "injected": int(injected.group(1)),
        "order": array("order", "uint8_t"),
        "stream": bytes(array("stream", "unsigned char")),
        "data": bytes(array("data", "unsigned char")),
    }


def load_payload(xcconfig_path, require_env, force_fallback):
    if force_fallback or not (xcconfig_path and os.path.exists(xcconfig_path)):
        if require_env and not force_fallback:
            raise SystemExit(f"generate_ice.py: --require-env but {xcconfig_path} does not exist")
        return FALLBACK_PAYLOAD, False, "fallback", {"stun_urls": 0, "turn_groups": 0, "turn_urls": 0}
    with open(xcconfig_path, "r", encoding="utf-8") as f:
        config = parse_xcconfig_text(f.read())
    try:
        payload, counts = build_payload(config)
    except ValueError as error:
        raise SystemExit(f"generate_ice.py: {error}")
    return payload, True, "Local.xcconfig", counts


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--xcconfig", default=os.environ.get("POPOPX_ICE_XCCONFIG", ""))
    parser.add_argument("--out", default=DEFAULT_OUT)
    parser.add_argument("--require-env", action="store_true")
    parser.add_argument("--fallback", action="store_true", help="always emit the committed fallback table")
    args = parser.parse_args(argv)

    xcconfig = args.xcconfig or next((p for p in CANDIDATE_XCCONFIGS if os.path.exists(p)), "")
    payload, injected, label, counts = load_payload(xcconfig, args.require_env, args.fallback)
    encoded = wire.encode(payload, KIND)
    if wire.decode_reference(encoded) != payload:
        raise SystemExit("generate_ice.py: roundtrip failed before write")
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
        raise SystemExit("generate_ice.py: written file differs from rendered text")
    if wire.decode_reference(parse_rendered(written)) != payload:
        raise SystemExit("generate_ice.py: roundtrip failed after write")
    print(
        f"generate_ice.py: wrote {args.out} (source: {label}; injected={1 if injected else 0}; "
        f"stun_urls={counts['stun_urls']} turn_groups={counts['turn_groups']} "
        f"turn_urls={counts['turn_urls']} bytes={len(payload.encode())})",
        file=sys.stderr,
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
