#!/usr/bin/env python3
"""Generate the obfuscated SMP / XFTP bootstrap-node blob compiled into app-lib.

The blob is a C translation unit (untracked; it lives in the CMake build directory) decoded at
runtime by ``cpp/popopx_presets.c``. Given the git-ignored build config
(``local/private-servers/preset-nodes.env``) the generator emits:

  * one key per build, XORed over the plaintext by *logical* byte position — taken from
    ``PRESET_OBFUSCATION_KEY`` (64 hex characters) when the build environment provides it, so
    the key never lives in a tracked file and repeated builds stay byte-identical; unset, a
    fresh random key is generated and a notice is printed to stderr;
  * segments split on line boundaries, stored length-prefixed (LE32) and shuffled, with an
    ``order[]`` array carrying the storage-slot -> logical-segment mapping;
  * two decoy byte arrays so the real blob is not the only high-entropy array in the image.

Config format (strict; keys are the same names as popopx-service-suite)::

    NODE_SMP_SERVERS=smp://<key>@smp1.example:443,smp://<key>@smp2.example:443
    NODE_XFTP_SERVERS=xftp://<key>@sftp1.example:443

Without the config file (the public checkout, CI, every test) the generator emits a deterministic
placeholder: zero key (XOR is the identity), ``example.invalid`` nodes, fixed segment rotation. The
placeholder blob therefore keeps the placeholder hostnames ``strings``-visible — the positive
control the installer test asserts — and no consumer dials these nodes yet: this is the Phase 1
seam, the Haskell core still boots from ``Presets.hs``.

``cpp/popopx_presets_default.c`` is the committed copy of placeholder-mode output, compiled when
CMake cannot find python3; ``test_gen_preset_blob.py`` enforces that the two stay byte-identical.

Regeneration happens at CMake configure time, which Gradle re-runs on every build, so adding,
editing or deleting the config file is picked up without a manual clean. A private build gets a new
random key on every configure, which is intended: the key exists only in that build's binary.
"""

from __future__ import annotations

import argparse
import os
import random
import secrets
import sys
from pathlib import Path

MAGIC = b"PPX1"
VERSION = 1
KEY_SIZE = 32
MAX_SEGMENTS = 16
MAX_PLAINTEXT = 1 << 20  # sanity bound; the config never holds more than a handful of URIs
ENV_KEY_NAME = "PRESET_OBFUSCATION_KEY"

KIND_SMP = 0
KIND_XFTP = 1
KIND_NAMES = {KIND_SMP: "smp", KIND_XFTP: "xftp"}
KIND_SCHEMES = {KIND_SMP: "smp://", KIND_XFTP: "xftp://"}
KIND_CONFIG_KEYS = {KIND_SMP: "NODE_SMP_SERVERS", KIND_XFTP: "NODE_XFTP_SERVERS"}

PLACEHOLDER_NODES = {
    KIND_SMP: (
        "smp://AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA@smp1.example.invalid:443",
        "smp://BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB@smp2.example.invalid:443",
    ),
    KIND_XFTP: (
        "xftp://CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC@xftp1.example.invalid:443",
    ),
}

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_CONFIG = REPO_ROOT / "local" / "private-servers" / "preset-nodes.env"


class PresetError(Exception):
    pass


def parse_config(path: Path) -> dict[int, list[str]]:
    """Read the two node keys. Returns only the kinds the file actually configures."""
    try:
        text = path.read_text(encoding="utf-8")
    except OSError as error:
        raise PresetError(f"cannot read config {path}: {error}") from error
    by_key = {key: kind for kind, key in KIND_CONFIG_KEYS.items()}
    configured: dict[int, list[str]] = {}
    for lineno, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if "=" not in stripped:
            raise PresetError(f"{path}:{lineno}: expected KEY=VALUE")
        key, _, value = stripped.partition("=")
        key = key.strip()
        kind = by_key.get(key)
        if kind is None:
            continue  # the private env file may carry unrelated keys
        if kind in configured:
            raise PresetError(f"{path}:{lineno}: duplicate {key}")
        nodes = [entry.strip() for entry in value.split(",") if entry.strip()]
        if not nodes:
            raise PresetError(f"{path}:{lineno}: {key} is present but empty")
        scheme = KIND_SCHEMES[kind]
        for node in nodes:
            if not node.startswith(scheme):
                raise PresetError(f"{path}:{lineno}: {key} entry does not start with {scheme}")
            if any(ord(char) < 0x20 or ord(char) == 0x7F for char in node):
                raise PresetError(f"{path}:{lineno}: {key} entry contains control characters")
        configured[kind] = nodes
    return configured


def split_lines(nodes: list[str]) -> list[list[str]]:
    """Balanced line-boundary chunks; a hostname is never cut in two."""
    count = min(MAX_SEGMENTS, len(nodes))
    groups = []
    for index in range(count):
        start = index * len(nodes) // count
        end = (index + 1) * len(nodes) // count
        groups.append(nodes[start:end])
    return groups


def payloads(groups: list[list[str]]) -> list[bytes]:
    """Segment payloads whose concatenation is exactly the newline-joined node list."""
    joined = "\n".join("\n".join(group) for group in groups)
    if len(joined.encode("utf-8")) > MAX_PLAINTEXT:
        raise PresetError(f"preset nodes exceed {MAX_PLAINTEXT} bytes")
    return [("\n".join(group) + ("\n" if index < len(groups) - 1 else "")).encode("utf-8")
            for index, group in enumerate(groups)]


def render(kind: int, groups: list[list[str]], key: bytes, storage: list[int], decoys: list[bytes],
           mode: str) -> str:
    segments = payloads(groups)
    offsets = []
    cursor = 0
    for segment in segments:
        offsets.append(cursor)
        cursor += len(segment)
    blob = bytearray(MAGIC + bytes([VERSION, len(segments), kind, 0]))
    for slot in storage:
        segment = segments[slot]
        masked = bytes(byte ^ key[(offsets[slot] + index) & (KEY_SIZE - 1)]
                       for index, byte in enumerate(segment))
        blob += len(masked).to_bytes(4, "little") + masked
    name = KIND_NAMES[kind]
    order = bytes(storage)
    lines = [
        "/* Generated by scripts/presets/gen_preset_blob.py — do not edit.",
        f" * mode: {mode}",
        f" * {name}: {sum(len(group) for group in groups)} nodes in {len(segments)} segment(s).",
        " * Decoded on demand by cpp/popopx_presets.c and released with popopx_preset_nodes_free().",
        " */",
        "#include <stddef.h>",
        "",
        c_array(f"popopx_presets_{name}_key", key),
        c_array(f"popopx_presets_{name}_order", order),
        c_array(f"popopx_presets_{name}_blob", bytes(blob)),
        "",
    ]
    for index, decoy in enumerate(decoys):
        lines.append(c_array(f"popopx_presets_{name}_decoy_{index}", decoy))
        lines.append("")
    return "\n".join(lines)


def c_array(name: str, data: bytes) -> str:
    rows = ["const unsigned char %s[] = {" % name]
    for start in range(0, len(data), 12):
        rows.append("  " + ", ".join("0x%02x" % byte for byte in data[start:start + 12]) + ",")
    rows.append("};")
    rows.append(f"const size_t {name}_len = sizeof({name});")
    return "\n".join(rows)


def placeholder_decoys() -> list[bytes]:
    return [bytes((index * 37 + 11) & 0xFF for index in range(41)),
            bytes((index * 53 + 29) & 0xFF for index in range(33))]


def private_decoys(rng) -> list[bytes]:
    return [bytes(rng.getrandbits(8) for _ in range(rng.randint(17, 64))),
            bytes(rng.getrandbits(8) for _ in range(rng.randint(17, 64)))]


def parse_env_key(environ) -> bytes | None:
    """The build-environment key, or None when the variable is unset or empty."""
    value = environ.get(ENV_KEY_NAME, "").strip()
    if not value:
        return None
    if len(value) != KEY_SIZE * 2 or any(char not in "0123456789abcdefABCDEF" for char in value):
        raise PresetError(f"{ENV_KEY_NAME} must be exactly {KEY_SIZE * 2} hexadecimal characters")
    key = bytes.fromhex(value)
    if not any(key):
        raise PresetError(f"refusing to build a private blob with an all-zero {ENV_KEY_NAME}")
    return key


def generate(config_path: Path | None, force_placeholder: bool, seed: int | None,
             environ=None) -> str:
    if environ is None:
        environ = os.environ
    env_key = parse_env_key(environ)
    configured: dict[int, list[str]] = {}
    if config_path is not None and not force_placeholder:
        if config_path.exists():
            configured = parse_config(config_path)
            if not configured:
                raise PresetError(f"{config_path} configures neither {KIND_CONFIG_KEYS[KIND_SMP]} "
                                  f"nor {KIND_CONFIG_KEYS[KIND_XFTP]}")
        elif config_path != DEFAULT_CONFIG:
            # An explicitly named config that does not exist is a mistake, not a fallback.
            raise PresetError(f"config {config_path} does not exist")
    mode = "private" if configured else "placeholder"
    if mode == "private":
        if seed is not None:
            rng = random.Random(seed)
            key = bytes(rng.getrandbits(8) for _ in range(KEY_SIZE))
            if not any(key):
                raise PresetError("refusing to build a private blob with an all-zero key")
        elif env_key is not None:
            # Deterministic key and shuffle: repeated builds from the same environment are
            # byte-identical, and CI can pin the key without storing it in a tracked file.
            rng = random.Random(int.from_bytes(env_key, "big"))
            key = env_key
            print(f"gen_preset_blob: using {ENV_KEY_NAME} from the environment", file=sys.stderr)
        else:
            rng = secrets.SystemRandom()
            key = bytes(rng.getrandbits(8) for _ in range(KEY_SIZE))
            if not any(key):
                raise PresetError("refusing to build a private blob with an all-zero key")
            print(f"gen_preset_blob: {ENV_KEY_NAME} is not set; generated a fresh random "
                  "build key (controlled local-development fallback)", file=sys.stderr)
    else:
        key = bytes(KEY_SIZE)
    chunks = []
    for kind in (KIND_SMP, KIND_XFTP):
        nodes = configured.get(kind, list(PLACEHOLDER_NODES[kind]))
        groups = split_lines(nodes)
        if mode == "private":
            storage = list(range(len(groups)))
            rng.shuffle(storage)
            # Both kinds share one rng stream and one key: one key per build, as specified.
            decoys = private_decoys(rng)
        else:
            storage = [(index + 1) % len(groups) for index in range(len(groups))]
            decoys = placeholder_decoys()
        chunks.append(render(kind, groups, key, storage, decoys, mode))
    return "\n".join(chunks)


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--out", required=True, help="path of the C file to write")
    parser.add_argument("--config", default=str(DEFAULT_CONFIG),
                        help="node config file (default: the git-ignored local/private-servers path)")
    parser.add_argument("--placeholder", action="store_true",
                        help="force placeholder mode even if a config file exists")
    parser.add_argument("--seed", type=int, default=None,
                        help="deterministic key and shuffle for tests (never used by builds; "
                             "takes precedence over the environment key)")
    args = parser.parse_args(argv)
    try:
        output = generate(Path(args.config), args.placeholder, args.seed)
    except PresetError as error:
        print(f"gen_preset_blob: {error}", file=sys.stderr)
        return 1
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(output, encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
