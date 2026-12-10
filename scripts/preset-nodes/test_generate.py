#!/usr/bin/env python3
"""Tests for the canonical preset-node obfuscator (scripts/preset-nodes/generate.py).

Run: python3 scripts/preset-nodes/test_generate.py
"""

import os
import random
import shutil
import string
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import generate  # noqa: E402


def random_payload(rng, min_len=1, max_len=4080):
    n = rng.randint(min_len, max_len)
    # Hostname-shaped lines exercise the newline-joined contract with partial tail segments.
    lines = []
    while sum(len(x) + 1 for x in lines) < n:
        label = "".join(rng.choice(string.ascii_lowercase + string.digits) for _ in range(rng.randint(3, 20)))
        lines.append(f"{label}.example.invalid")
    return "\n".join(lines)[:n].rstrip("\n") or "a.b"


class EncodeRoundtripTests(unittest.TestCase):
    def test_roundtrip_random_payloads(self):
        rng = random.Random(20261208)
        for trial in range(50):
            payload = random_payload(rng)
            for kind in generate.KINDS:
                tables = generate.encode(payload, kind)
                self.assertEqual(generate.decode_reference(tables), payload, f"trial {trial} kind {kind}")

    def test_roundtrip_boundaries(self):
        for length in (2, 15, 16, 17, 31, 32, 4080):
            payload = "a." + "b" * (length - 2)
            self.assertEqual(len(payload.encode()), length)
            for kind in generate.KINDS:
                self.assertEqual(generate.decode_reference(generate.encode(payload, kind)), payload)

    def test_deterministic(self):
        payload = "smp1.example.org\nsmp2.example.org"
        a = generate.encode(payload, "smp")
        b = generate.encode(payload, "smp")
        self.assertEqual(a, b)

    def test_kind_participates_in_key(self):
        payload = "smp1.example.org"
        self.assertNotEqual(generate.encode(payload, "smp")["stream"],
                            generate.encode(payload, "xftp")["stream"])

    def test_obfuscated_bytes_do_not_contain_plaintext(self):
        payload = "smp1.example.org\nsmp2.example.org"
        tables = generate.encode(payload, "smp")
        self.assertNotIn(b"example.org", tables["data"])
        self.assertNotIn(b"example.org", tables["stream"])

    def test_rendered_c_parses_back(self):
        payloads = {kind: "\n".join(generate.FALLBACK[kind]) for kind in generate.KINDS}
        encoded = {kind: generate.encode(payloads[kind], kind) for kind in generate.KINDS}
        text = generate.render_c(encoded, "fallback", {"smp": False, "xftp": False})
        landed = generate.parse_rendered(text)
        for kind in generate.KINDS:
            self.assertEqual(generate.decode_reference(landed[kind]), payloads[kind])
            self.assertEqual(landed[kind]["injected"], 0)
            self.assertEqual(
                {k: v for k, v in landed[kind].items() if k != "injected"}, encoded[kind]
            )

    def test_marker_off_for_entire_fallback(self):
        payloads, injected, label = generate.load_payloads(
            "/nonexistent/preset-nodes.env", require_env=False
        )
        self.assertEqual(label, "fallback")
        self.assertEqual(injected, {"smp": False, "xftp": False})
        text = generate.render_c(
            {kind: generate.encode(payloads[kind], kind) for kind in generate.KINDS},
            label,
            injected,
        )
        landed = generate.parse_rendered(text)
        for kind in generate.KINDS:
            self.assertEqual(landed[kind]["injected"], 0, kind)


class EnvContractTests(unittest.TestCase):
    def test_parses_quoted_and_plain(self):
        found, keyhashes = generate.parse_env_text(
            'NODE_SMP_SERVERS="smp1.example.org, smp2.example.org"\n'
            "NODE_XFTP_SERVERS=xftp1.example.org\n"
        )
        self.assertEqual(found["smp"], ["smp1.example.org", "smp2.example.org"])
        self.assertEqual(found["xftp"], ["xftp1.example.org"])
        self.assertEqual(keyhashes, {})

    def test_comments_and_blank_lines(self):
        found, _ = generate.parse_env_text("# head\n\nNODE_SMP_SERVERS=a.example.org\n")
        self.assertEqual(found["smp"], ["a.example.org"])

    def test_unknown_key_rejected(self):
        with self.assertRaises(ValueError):
            generate.parse_env_text("NODE_SMP_SERVER=a.example.org\n")

    def test_scheme_rejected(self):
        with self.assertRaises(ValueError):
            generate.parse_env_text("NODE_SMP_SERVERS=smp://key@smp1.example.org\n")

    def test_uppercase_rejected(self):
        with self.assertRaises(ValueError):
            generate.parse_env_text("NODE_SMP_SERVERS=SMP1.example.org\n")

    def test_malformed_keyhash_rejected(self):
        with self.assertRaises(ValueError):
            generate.parse_env_text(
                "NODE_SMP_SERVERS=a.example.org\n"
                "NODE_SMP_KEYHASHES=not-base64url!\n"
            )

    def _write_env(self, tmp, text):
        env_path = os.path.join(tmp, "preset-nodes.env")
        with open(env_path, "w") as f:
            f.write(text)
        return env_path

    def test_keyhashes_pair_positionally_and_ride_on_the_same_rows(self):
        khs = [("A" * 43) + "=", ("B" * 43) + "="]
        tmp = tempfile.mkdtemp()
        try:
            env_path = self._write_env(
                tmp,
                "NODE_SMP_SERVERS=a.example.org,b.example.org\n"
                f"NODE_SMP_KEYHASHES={khs[0]},{khs[1]}\n",
            )
            payloads, injected, _ = generate.load_payloads(env_path, require_env=True)
            self.assertEqual(
                payloads["smp"],
                f"a.example.org\x1f{khs[0]}\nb.example.org\x1f{khs[1]}",
            )
            self.assertTrue(injected["smp"])
            self.assertNotIn("\x1f", payloads["xftp"])
        finally:
            shutil.rmtree(tmp)

    def test_hosts_without_keyhashes_keep_the_byte_identical_payload(self):
        tmp = tempfile.mkdtemp()
        try:
            env_path = self._write_env(tmp, "NODE_SMP_SERVERS=a.example.org,b.example.org\n")
            payloads, _, _ = generate.load_payloads(env_path, require_env=True)
            self.assertEqual(payloads["smp"], "a.example.org\nb.example.org")
        finally:
            shutil.rmtree(tmp)

    def test_keyhash_count_mismatch_aborts(self):
        tmp = tempfile.mkdtemp()
        try:
            env_path = self._write_env(
                tmp,
                "NODE_SMP_SERVERS=a.example.org,b.example.org\n"
                f"NODE_SMP_KEYHASHES={('C' * 43)}=\n",
            )
            with self.assertRaises(SystemExit):
                generate.load_payloads(env_path, require_env=True)
        finally:
            shutil.rmtree(tmp)

    def test_keyhashes_without_hosts_abort(self):
        tmp = tempfile.mkdtemp()
        try:
            env_path = self._write_env(tmp, f"NODE_SMP_KEYHASHES={('D' * 43)}=\n")
            with self.assertRaises(SystemExit):
                generate.load_payloads(env_path, require_env=True)
        finally:
            shutil.rmtree(tmp)

    def test_fallback_when_missing(self):
        payloads, injected, label = generate.load_payloads("/nonexistent/preset-nodes.env", require_env=False)
        self.assertEqual(label, "fallback")
        self.assertEqual(injected, {"smp": False, "xftp": False})
        self.assertEqual(payloads["smp"], "\n".join(generate.FALLBACK["smp"]))
        self.assertEqual(payloads["xftp"], "\n".join(generate.FALLBACK["xftp"]))

    def test_require_env_aborts_when_missing(self):
        with self.assertRaises(SystemExit):
            generate.load_payloads("/nonexistent/preset-nodes.env", require_env=True)

    def test_cli_writes_and_self_checks(self):
        tmp = tempfile.mkdtemp()
        try:
            env_path = os.path.join(tmp, "preset-nodes.env")
            out_path = os.path.join(tmp, "out.c")
            with open(env_path, "w") as f:
                f.write("NODE_SMP_SERVERS=smp9.example.org,smp10.example.org\n")
            rc = generate.main(["--env", env_path, "--out", out_path, "--require-env"])
            self.assertEqual(rc, 0)
            with open(out_path) as f:
                landed = generate.parse_rendered(f.read())
            self.assertEqual(generate.decode_reference(landed["smp"]),
                             "smp9.example.org\nsmp10.example.org")
            # XFTP falls back independently when its key is absent from the env file.
            self.assertEqual(generate.decode_reference(landed["xftp"]),
                             "\n".join(generate.FALLBACK["xftp"]))
            # The provenance marker follows per kind: injected SMP only.
            self.assertEqual(landed["smp"]["injected"], 1)
            self.assertEqual(landed["xftp"]["injected"], 0)
        finally:
            shutil.rmtree(tmp)

    def test_marker_per_kind_injection(self):
        tmp = tempfile.mkdtemp()
        try:
            env_path = os.path.join(tmp, "preset-nodes.env")
            out_path = os.path.join(tmp, "out.c")
            with open(env_path, "w") as f:
                f.write("NODE_XFTP_SERVERS=xftp9.example.org\n")
            rc = generate.main(["--env", env_path, "--out", out_path, "--require-env"])
            self.assertEqual(rc, 0)
            with open(out_path) as f:
                landed = generate.parse_rendered(f.read())
            self.assertEqual(landed["smp"]["injected"], 0)
            self.assertEqual(landed["xftp"]["injected"], 1)
            self.assertEqual(generate.decode_reference(landed["xftp"]), "xftp9.example.org")
            self.assertEqual(generate.decode_reference(landed["smp"]),
                             "\n".join(generate.FALLBACK["smp"]))
        finally:
            shutil.rmtree(tmp)


class FallbackMirrorTests(unittest.TestCase):
    """The committed placeholder payloads must mirror Presets.hs."""

    def _list_hosts(self, text, marker, scheme):
        import re
        start = text.index(marker)
        hosts = []
        for line in text[start:].splitlines()[1:]:
            if line.strip() == "]":
                return hosts
            m = re.search(rf'"{scheme}[^@]+@([^,]+),', line)
            if m:
                hosts.append(m.group(1))
        raise AssertionError(f"list for {marker} is not terminated")

    def test_fallback_hosts_match_presets_hs(self):
        presets = os.path.join(generate.ROOT, "src", "Popopx", "Chat", "Operators", "Presets.hs")
        with open(presets, encoding="utf-8") as f:
            text = f.read()
        self.assertEqual(
            self._list_hosts(text, "enabledPopopxChatSMPServers ::", "smp://"),
            generate.FALLBACK["smp"],
        )
        self.assertEqual(
            self._list_hosts(text, "popopxXFTPServers ::", "xftp://"),
            generate.FALLBACK["xftp"],
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)
