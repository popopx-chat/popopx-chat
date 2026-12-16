#!/usr/bin/env python3
"""Tests for the ICE (STUN/TURN) obfuscator (scripts/preset-nodes/generate_ice.py).

Run: python3 scripts/preset-nodes/test_generate_ice.py
"""

import os
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import generate_ice as ice  # noqa: E402
import generate as wire  # noqa: E402

VALID_XCCONFIG = """
// fixture-only relay table; never used for a real build
POPOPX_STUN_URI=stun:stun1.example.test:3478, stun:stun2.example.test:443
POPOPX_TURN_URI=turn:turn1.example.test:3478, https://turn2.example.test
POPOPX_TURN_USERNAME=fixtureuser
POPOPX_TURN_CREDENTIAL=fixturecredential
"""


class IceConfigContractTests(unittest.TestCase):
    def test_valid_fixture_builds_expected_records(self):
        config = ice.parse_xcconfig_text(VALID_XCCONFIG)
        payload, counts = ice.build_payload(config)
        self.assertEqual(counts, {"stun_urls": 2, "turn_groups": 1, "turn_urls": 4})
        lines = payload.splitlines()
        self.assertEqual(lines[0], "\t\tstun:stun1.example.test:3478 stun:stun2.example.test:443")
        self.assertEqual(
            lines[1],
            "fixtureuser\tfixturecredential\t"
            "turn:turn1.example.test:3478?transport=tcp turns:turn1.example.test:3478?transport=tcp "
            "turn:turn2.example.test:443?transport=tcp turns:turn2.example.test:443?transport=tcp",
        )

    def test_inline_turn_credentials_group_separately(self):
        config = ice.parse_xcconfig_text(
            "POPOPX_STUN_URI=stun:stun.example.test:3478\n"
            "POPOPX_TURN_URI=turn:user1:pass1@turn1.example.test:3478, "
            "turn:user2:pass2@turn2.example.test:3478\n"
        )
        payload, counts = ice.build_payload(config)
        self.assertEqual(counts, {"stun_urls": 1, "turn_groups": 2, "turn_urls": 4})
        self.assertIn("user1\tpass1\tturn:turn1.example.test:3478?transport=tcp", payload)
        self.assertIn("user2\tpass2\tturn:turn2.example.test:3478?transport=tcp", payload)

    def test_placeholder_host_rejected(self):
        with self.assertRaises(ValueError):
            ice.parse_endpoint("stun:stun.example.invalid:3478")
        config = ice.parse_xcconfig_text(
            "POPOPX_STUN_URI=stun:stun.example.test:3478\n"
            "POPOPX_TURN_URI=turn:turn.example.invalid:3478\n"
            "POPOPX_TURN_USERNAME=u\nPOPOPX_TURN_CREDENTIAL=p\n"
        )
        with self.assertRaises(ValueError):
            ice.build_payload(config)

    def test_missing_or_incomplete_credentials_rejected(self):
        with self.assertRaises(ValueError):
            ice.parse_endpoint("turn:onlyuser@turn.example.test:3478")
        config = ice.parse_xcconfig_text(
            "POPOPX_STUN_URI=stun:stun.example.test:3478\n"
            "POPOPX_TURN_URI=turn:turn.example.test:3478\n"
        )
        with self.assertRaises(ValueError):
            ice.build_payload(config)
        config = ice.parse_xcconfig_text(
            "POPOPX_STUN_URI=stun:stun.example.test:3478\n"
            "POPOPX_TURN_URI=turn:turn.example.test:3478\n"
            "POPOPX_TURN_USERNAME=onlyuser\n"
        )
        with self.assertRaises(ValueError):
            ice.build_payload(config)
        config = ice.parse_xcconfig_text(
            "POPOPX_STUN_URI=stun:stun.example.test:3478\n"
            "POPOPX_TURN_URI=turn:turn.example.test:3478\n"
            "POPOPX_TURN_CREDENTIAL=onlycred\n"
        )
        with self.assertRaises(ValueError):
            ice.build_payload(config)

    def test_duplicate_and_unexpanded_vars_rejected(self):
        with self.assertRaises(ValueError):
            ice.parse_xcconfig_text(
                "POPOPX_STUN_URI=stun:a.example.test:3478\n"
                "POPOPX_STUN_URI=stun:b.example.test:3478\n"
            )
        with self.assertRaises(ValueError):
            ice.split_endpoints("stun:$(RELAY_HOST):3478", "POPOPX_STUN_URI")
        with self.assertRaises(ValueError):
            ice.split_endpoints("stun:${RELAY_HOST}:3478", "POPOPX_STUN_URI")

    def test_invalid_schemes_and_ports_rejected(self):
        for raw in (
            "http:host.example.test:80",
            "stun:host.example.test",
            "stun:host.example.test:0",
            "stun:host.example.test:70000",
            "stun:bad_host.example.test:3478",
        ):
            with self.assertRaises(ValueError, msg=raw):
                ice.parse_endpoint(raw)

    def test_https_comment_stripping_keeps_url(self):
        config = ice.parse_xcconfig_text(
            "POPOPX_STUN_URI=stun:stun.example.test:3478 // trailing comment\n"
            "POPOPX_TURN_URI=https://turn.example.test\n"
            "POPOPX_TURN_USERNAME=u\nPOPOPX_TURN_CREDENTIAL=p\n"
        )
        self.assertEqual(config["POPOPX_TURN_URI"], "https://turn.example.test")


class IceRenderAndCliTests(unittest.TestCase):
    def test_fallback_marker_zero_and_empty_payload(self):
        payload, injected, label, counts = ice.load_payload("/nonexistent/Local.xcconfig", False, False)
        self.assertFalse(injected)
        self.assertEqual(label, "fallback")
        self.assertEqual(payload, "\n")
        self.assertEqual(counts, {"stun_urls": 0, "turn_groups": 0, "turn_urls": 0})
        text = ice.render_c(wire.encode(payload, ice.KIND), label, injected)
        landed = ice.parse_rendered(text)
        self.assertEqual(landed["injected"], 0)
        self.assertEqual(wire.decode_reference(landed), "\n")

    def test_require_env_aborts_when_missing(self):
        with self.assertRaises(SystemExit):
            ice.load_payload("/nonexistent/Local.xcconfig", True, False)

    def test_cli_injected_roundtrip_hides_plaintext(self):
        tmp = tempfile.mkdtemp()
        try:
            xcconfig = os.path.join(tmp, "Local.xcconfig")
            out_path = os.path.join(tmp, "out.c")
            with open(xcconfig, "w", encoding="utf-8") as f:
                f.write(VALID_XCCONFIG)
            self.assertEqual(ice.main(["--xcconfig", xcconfig, "--out", out_path, "--require-env"]), 0)
            with open(out_path, encoding="utf-8") as f:
                rendered = f.read()
            for secret in (
                "fixtureuser",
                "fixturecredential",
                "stun1.example.test",
                "turn1.example.test",
                "turn2.example.test",
            ):
                self.assertNotIn(secret, rendered)
            landed = ice.parse_rendered(rendered)
            self.assertEqual(landed["injected"], 1)
            self.assertEqual(
                wire.decode_reference(landed),
                ice.build_payload(ice.parse_xcconfig_text(VALID_XCCONFIG))[0],
            )
        finally:
            shutil.rmtree(tmp)

    def test_cli_fallback_forces_marker_zero_even_with_config(self):
        tmp = tempfile.mkdtemp()
        try:
            xcconfig = os.path.join(tmp, "Local.xcconfig")
            out_path = os.path.join(tmp, "out.c")
            with open(xcconfig, "w", encoding="utf-8") as f:
                f.write(VALID_XCCONFIG)
            self.assertEqual(ice.main(["--xcconfig", xcconfig, "--out", out_path, "--fallback"]), 0)
            with open(out_path, encoding="utf-8") as f:
                landed = ice.parse_rendered(f.read())
            self.assertEqual(landed["injected"], 0)
            self.assertEqual(wire.decode_reference(landed), "\n")
        finally:
            shutil.rmtree(tmp)

    def test_cli_require_env_missing_fails(self):
        tmp = tempfile.mkdtemp()
        try:
            out_path = os.path.join(tmp, "out.c")
            with self.assertRaises(SystemExit):
                ice.main(["--xcconfig", os.path.join(tmp, "missing.xcconfig"), "--out", out_path, "--require-env"])
        finally:
            shutil.rmtree(tmp)

    def test_candidate_path_matches_shell_resolver_order(self):
        repo = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
        shell = os.path.join(repo, "scripts", "android", "preset-core-gate.sh")
        parent = tempfile.mkdtemp()
        try:
            tmp = os.path.join(parent, "worktree")
            overrides = os.path.join(tmp, "local", "private-servers", "overrides", "apps", "ios")
            local = os.path.join(tmp, "apps", "ios")
            sibling = os.path.join(parent, "popopx-chat", "apps", "ios")
            os.makedirs(overrides)
            os.makedirs(local)
            os.makedirs(sibling)
            cmd = 'source "$1"; REPO_ROOT="$2"; popopx_ice_config_path'
            env = {k: v for k, v in os.environ.items() if k != "POPOPX_ICE_XCCONFIG"}
            run = lambda: subprocess.check_output(
                ["bash", "-c", cmd, "_", shell, tmp], text=True, env=env
            ).strip()
            self.assertEqual(run(), "")
            with open(os.path.join(sibling, "Local.xcconfig"), "w", encoding="utf-8"):
                pass
            self.assertEqual(os.path.normpath(run()), os.path.join(sibling, "Local.xcconfig"))
            with open(os.path.join(local, "Local.xcconfig"), "w", encoding="utf-8"):
                pass
            self.assertEqual(run(), os.path.join(local, "Local.xcconfig"))
            with open(os.path.join(overrides, "Local.xcconfig"), "w", encoding="utf-8"):
                pass
            self.assertEqual(run(), os.path.join(overrides, "Local.xcconfig"))
            env["POPOPX_ICE_XCCONFIG"] = os.path.join(tmp, "explicit.xcconfig")
            env_run = subprocess.check_output(
                ["bash", "-c", cmd, "_", shell, tmp], text=True, env=env
            ).strip()
            self.assertEqual(env_run, env["POPOPX_ICE_XCCONFIG"])
        finally:
            shutil.rmtree(parent)


if __name__ == "__main__":
    unittest.main()
