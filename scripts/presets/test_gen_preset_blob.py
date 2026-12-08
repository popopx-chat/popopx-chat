#!/usr/bin/env python3
"""Tests for scripts/presets/gen_preset_blob.py and the C decoder it feeds.

Run directly (``python3 scripts/presets/test_gen_preset_blob.py``) or through unittest discovery.
The suite never reads ``local/private-servers/preset-nodes.env``: private-mode cases use an
explicit ``fixture.invalid`` config in a temporary directory, and the only default-path test
asserts the generator neither creates nor deletes that file.
"""

from __future__ import annotations

import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
GEN = REPO / "scripts" / "presets" / "gen_preset_blob.py"
CPP_DIR = REPO / "apps" / "multiplatform" / "common" / "src" / "commonMain" / "cpp"
DECODER_C = CPP_DIR / "popopx_presets.c"
GUARD_C = CPP_DIR / "popopx_guard.c"
DEFAULT_C = CPP_DIR / "popopx_presets_default.c"
DEFAULT_CONFIG = REPO / "local" / "private-servers" / "preset-nodes.env"
ENV_KEY_NAME = "PRESET_OBFUSCATION_KEY"

KIND_SMP = 0
KIND_XFTP = 1

FIXTURE_SMP = (
    "smp://FIXTUREKEYAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA@smp1.fixture.invalid:443",
    "smp://FIXTUREKEYBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB@smp2.fixture.invalid:443",
)
FIXTURE_XFTP = (
    "xftp://FIXTUREKEYCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC@sftp.fixture.invalid:443",
)

PLACEHOLDER_SMP = (
    "smp://AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA@smp1.example.invalid:443",
    "smp://BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB@smp2.example.invalid:443",
)
PLACEHOLDER_XFTP = (
    "xftp://CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC@xftp1.example.invalid:443",
)

HARNESS_C = """\
#include <stdio.h>
#include "popopx_presets.h"

static void dump(int kind) {
    char *nodes = popopx_preset_nodes(kind);
    if (nodes == NULL) {
        printf("KIND %d NULL\\n", kind);
        return;
    }
    printf("KIND %d BEGIN\\n%s\\nKIND %d END\\n", kind, nodes, kind);
    popopx_preset_nodes_free(nodes);
}

int main(void) {
    dump(POPOPX_PRESET_SMP);
    dump(POPOPX_PRESET_XFTP);
    printf("UNKNOWN %s\\n", popopx_preset_nodes(7) == NULL ? "REJECTED" : "ACCEPTED");
    return 0;
}
"""


def base_env() -> dict[str, str]:
    """The inherited environment minus the build key, so a developer shell cannot skew a test."""
    return {name: value for name, value in os.environ.items() if name != ENV_KEY_NAME}


def run_generator(out: Path, *args: str,
                  env: dict[str, str] | None = None) -> subprocess.CompletedProcess:
    return subprocess.run(
        [sys.executable, str(GEN), "--out", str(out), *args],
        capture_output=True,
        text=True,
        env=base_env() if env is None else env,
    )


def fixture_config(directory: Path) -> Path:
    config = directory / "preset-nodes.env"
    config.write_text(
        "NODE_SMP_SERVERS=" + ",".join(FIXTURE_SMP) + "\n"
        "NODE_XFTP_SERVERS=" + ",".join(FIXTURE_XFTP) + "\n",
        encoding="utf-8",
    )
    return config


def expected_dump(smp: tuple[str, ...], xftp: tuple[str, ...]) -> str:
    return (
        f"KIND {KIND_SMP} BEGIN\n" + "\n".join(smp) + f"\nKIND {KIND_SMP} END\n"
        f"KIND {KIND_XFTP} BEGIN\n" + "\n".join(xftp) + f"\nKIND {KIND_XFTP} END\n"
        "UNKNOWN REJECTED\n"
    )


class GeneratorTest(unittest.TestCase):
    def test_placeholder_output_is_deterministic_and_matches_the_tracked_default(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            first = Path(tmp) / "one.c"
            second = Path(tmp) / "two.c"
            self.assertEqual(0, run_generator(first, "--placeholder").returncode)
            self.assertEqual(0, run_generator(second, "--placeholder").returncode)
            self.assertEqual(first.read_bytes(), second.read_bytes(),
                             "placeholder mode must be byte-identical across runs")
            self.assertEqual(DEFAULT_C.read_bytes(), first.read_bytes(),
                             "popopx_presets_default.c must equal fresh placeholder output")
        text = DEFAULT_C.read_text(encoding="utf-8")
        self.assertIn("mode: placeholder", text)
        # The hostnames live as hex bytes, not as a literal — the positive control is asserted on
        # the compiled binary in DecoderTest, where `strings` is the instrument the ruling names.

    def test_private_mode_is_random_per_build_and_hides_the_hosts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            config = fixture_config(Path(tmp))
            first = Path(tmp) / "one.c"
            second = Path(tmp) / "two.c"
            self.assertEqual(0, run_generator(first, "--config", str(config)).returncode)
            self.assertEqual(0, run_generator(second, "--config", str(config)).returncode)
            self.assertNotEqual(first.read_bytes(), second.read_bytes(),
                                "each private build must get its own key and shuffle")
            for output in (first, second):
                data = output.read_bytes()
                self.assertIn(b"mode: private", data)
                self.assertNotIn(b"fixture.invalid", data,
                                 "the generated source must never contain the real hostnames")
                self.assertNotIn(b"FIXTUREKEY", data)
                self.assertNotIn(b"example.invalid", data)

    def test_seeded_private_mode_is_reproducible(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            config = fixture_config(Path(tmp))
            first = Path(tmp) / "one.c"
            second = Path(tmp) / "two.c"
            third = Path(tmp) / "three.c"
            self.assertEqual(0, run_generator(first, "--config", str(config), "--seed", "7").returncode)
            self.assertEqual(0, run_generator(second, "--config", str(config), "--seed", "7").returncode)
            self.assertEqual(0, run_generator(third, "--config", str(config), "--seed", "8").returncode)
            self.assertEqual(first.read_bytes(), second.read_bytes())
            self.assertNotEqual(first.read_bytes(), third.read_bytes())

    def test_the_environment_key_pins_the_build_deterministically(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            config = fixture_config(directory)
            key = "5a" * 32
            env = {**base_env(), ENV_KEY_NAME: key}
            first = directory / "one.c"
            second = directory / "two.c"
            first_run = run_generator(first, "--config", str(config), env=env)
            second_run = run_generator(second, "--config", str(config), env=env)
            self.assertEqual(0, first_run.returncode, first_run.stderr)
            self.assertEqual(0, second_run.returncode, second_run.stderr)
            self.assertIn(ENV_KEY_NAME, first_run.stderr, "the notice must name the key source")
            self.assertEqual(first.read_bytes(), second.read_bytes(),
                             "the same environment key must reproduce the same blob")
            data = first.read_bytes()
            self.assertIn(b"mode: private", data)
            self.assertNotIn(b"fixture.invalid", data)
            self.assertNotIn(bytes.fromhex(key), data,
                             "the key material itself must never appear in the generated source")
            third = directory / "three.c"
            other_env = {**base_env(), ENV_KEY_NAME: "3c" * 32}
            self.assertEqual(0, run_generator(third, "--config", str(config), env=other_env).returncode)
            self.assertNotEqual(first.read_bytes(), third.read_bytes())

    def test_a_missing_environment_key_falls_back_to_random_with_a_notice(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            config = fixture_config(directory)
            first = directory / "one.c"
            second = directory / "two.c"
            first_run = run_generator(first, "--config", str(config))
            second_run = run_generator(second, "--config", str(config))
            self.assertEqual(0, first_run.returncode, first_run.stderr)
            self.assertEqual(0, second_run.returncode, second_run.stderr)
            self.assertIn(ENV_KEY_NAME, first_run.stderr, "an unset key must be announced")
            self.assertNotEqual(first.read_bytes(), second.read_bytes())
            third = directory / "three.c"
            empty_env = {**base_env(), ENV_KEY_NAME: "  "}
            empty_run = run_generator(third, "--config", str(config), env=empty_env)
            self.assertEqual(0, empty_run.returncode, empty_run.stderr)
            self.assertIn("not set", empty_run.stderr, "a blank variable behaves like an unset one")

    def test_a_broken_environment_key_fails_loudly(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            config = fixture_config(directory)
            out = directory / "out.c"
            for bad in ("5a" * 31, "5a" * 33, "zz" * 32, "00" * 32):
                env = {**base_env(), ENV_KEY_NAME: bad}
                result = run_generator(out, "--config", str(config), env=env)
                self.assertNotEqual(0, result.returncode, f"{bad!r} must be rejected")
                self.assertIn(ENV_KEY_NAME, result.stderr)
                self.assertFalse(out.exists(), f"{bad!r} must not leave an output behind")

    def test_the_default_config_is_never_created_or_removed(self) -> None:
        existed = DEFAULT_CONFIG.exists()
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "out.c"
            result = run_generator(out)  # default config path, whatever its state
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(existed, DEFAULT_CONFIG.exists(),
                             "the generator must not create or delete the private config")
            if not existed:
                self.assertIn(b"mode: placeholder", out.read_bytes())

    def test_broken_configs_fail_loudly(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            empty = Path(tmp) / "empty.env"
            empty.write_text("NODE_SMP_SERVERS=\n", encoding="utf-8")
            wrong_scheme = Path(tmp) / "scheme.env"
            wrong_scheme.write_text("NODE_SMP_SERVERS=xftp://a@b.fixture.invalid:443\n", encoding="utf-8")
            nothing = Path(tmp) / "nothing.env"
            nothing.write_text("SOMETHING_ELSE=1\n", encoding="utf-8")
            missing = Path(tmp) / "missing.env"
            out = Path(tmp) / "out.c"
            for config in (empty, wrong_scheme, nothing, missing):
                result = run_generator(out, "--config", str(config))
                self.assertNotEqual(0, result.returncode, f"{config.name} must fail")
                self.assertIn("gen_preset_blob:", result.stderr)
                self.assertFalse(out.exists(), f"{config.name} must not leave an output behind")


@unittest.skipUnless(subprocess.run(["sh", "-c", "command -v cc >/dev/null"]).returncode == 0,
                     "a C compiler is required")
class DecoderTest(unittest.TestCase):
    def compile_and_dump(self, blob_c: Path, directory: Path) -> tuple[Path, str]:
        binary = directory / "harness"
        harness = directory / "harness.c"
        harness.write_text(HARNESS_C, encoding="utf-8")
        compile_result = subprocess.run(
            ["cc", "-std=c11", "-O2", "-I", str(CPP_DIR), "-o", str(binary),
             str(harness), str(DECODER_C), str(GUARD_C), str(blob_c)],
            capture_output=True, text=True,
        )
        self.assertEqual(0, compile_result.returncode, compile_result.stderr)
        run = subprocess.run([str(binary)], capture_output=True, text=True)
        self.assertEqual(0, run.returncode, run.stderr)
        return binary, run.stdout

    def strings_of(self, binary: Path) -> str:
        # GNU and BSD strings both accept -a; fall back to the bare form just in case.
        result = subprocess.run(["strings", "-a", str(binary)], capture_output=True, text=True)
        if result.returncode != 0:
            result = subprocess.run(["strings", str(binary)], capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout

    def test_placeholder_blob_roundtrips_and_stays_strings_visible(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            blob = directory / "blob.c"
            self.assertEqual(0, run_generator(blob, "--placeholder").returncode)
            binary, output = self.compile_and_dump(blob, directory)
            self.assertEqual(expected_dump(PLACEHOLDER_SMP, PLACEHOLDER_XFTP), output)
            self.assertGreaterEqual(self.strings_of(binary).count("example.invalid"), 2,
                                    "placeholder hostnames are the positive control")
            self.assertIn(b"example.invalid", binary.read_bytes())

    def test_fixture_blob_roundtrips_and_leaks_no_hostname(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            config = fixture_config(directory)
            blob = directory / "blob.c"
            self.assertEqual(0, run_generator(blob, "--config", str(config), "--seed", "13").returncode)
            binary, output = self.compile_and_dump(blob, directory)
            self.assertEqual(expected_dump(FIXTURE_SMP, FIXTURE_XFTP), output,
                             "the decoder must restore order, lengths and bytes exactly")
            strings = self.strings_of(binary)
            self.assertNotIn("fixture.invalid", strings,
                             "the fixture hostnames must not survive into the binary")
            self.assertNotIn("FIXTUREKEY", strings)
            self.assertNotIn(b"fixture.invalid", binary.read_bytes(),
                             "a raw byte scan is stronger than strings and must agree")

    def test_a_forced_traced_build_refuses_decode_until_the_env_opt_out(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            blob = directory / "blob.c"
            self.assertEqual(0, run_generator(blob, "--placeholder").returncode)
            binary = directory / "harness_traced"
            harness = directory / "harness.c"
            harness.write_text(HARNESS_C, encoding="utf-8")
            compile_result = subprocess.run(
                ["cc", "-std=c11", "-O2",
                 "-DPOPOPX_ANTIDEBUG_TEST_TRACED", "-DPOPOPX_ANTIDEBUG_ENFORCE",
                 "-I", str(CPP_DIR), "-o", str(binary),
                 str(harness), str(DECODER_C), str(GUARD_C), str(blob)],
                capture_output=True, text=True,
            )
            self.assertEqual(0, compile_result.returncode, compile_result.stderr)
            denied = subprocess.run([str(binary)], capture_output=True, text=True, env=base_env())
            self.assertEqual(0, denied.returncode, denied.stderr)
            self.assertEqual(
                f"KIND {KIND_SMP} NULL\nKIND {KIND_XFTP} NULL\nUNKNOWN REJECTED\n",
                denied.stdout,
                "a debugger (simulated) must get no plaintext at all",
            )
            allowed = subprocess.run([str(binary)], capture_output=True, text=True,
                                     env={**base_env(), "POPOPX_PRESETS_ALLOW_DEBUG": "1"})
            self.assertEqual(0, allowed.returncode, allowed.stderr)
            self.assertEqual(expected_dump(PLACEHOLDER_SMP, PLACEHOLDER_XFTP), allowed.stdout,
                             "the development opt-out must restore decoding at runtime")


GUARD_HARNESS_C = """\
#include <stdio.h>
#include <string.h>
#include "popopx_guard.h"

int main(void) {
    printf("GATE %d %d %d %d %d\\n",
           popopx_guard_gate(0, 0, 0), popopx_guard_gate(1, 0, 0),
           popopx_guard_gate(0, 1, 0), popopx_guard_gate(1, 1, 0),
           popopx_guard_gate(1, 1, 1));
    printf("ENV %d\\n", popopx_guard_environment_ok());
    char buffer[16];
    memset(buffer, 'S', sizeof(buffer));
    popopx_secure_wipe(buffer, sizeof(buffer));
    int zeroed = 1;
    for (int i = 0; i < 16; i++) if (buffer[i] != 0) zeroed = 0;
    printf("WIPE %s\\n", zeroed ? "OK" : "FAIL");
    return 0;
}
"""


@unittest.skipUnless(subprocess.run(["sh", "-c", "command -v cc >/dev/null"]).returncode == 0,
                     "a C compiler is required")
class GuardTest(unittest.TestCase):
    def run_guard(self, directory: Path, *defines: str) -> str:
        binary = directory / "guard_harness"
        harness = directory / "guard_harness.c"
        harness.write_text(GUARD_HARNESS_C, encoding="utf-8")
        compile_result = subprocess.run(
            ["cc", "-std=c11", "-O2", *defines, "-I", str(CPP_DIR), "-o", str(binary),
             str(harness), str(GUARD_C)],
            capture_output=True, text=True,
        )
        self.assertEqual(0, compile_result.returncode, compile_result.stderr)
        run = subprocess.run([str(binary)], capture_output=True, text=True, env=base_env())
        self.assertEqual(0, run.returncode, run.stderr)
        return run.stdout

    def test_the_gate_table_and_secure_wipe(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            output = self.run_guard(Path(tmp))
            self.assertIn("GATE 1 1 1 0 1\n", output)
            self.assertIn("ENV 1\n", output, "an untraced developer run must stay allowed")
            self.assertIn("WIPE OK\n", output, "the wipe must survive -O2")

    def test_enforcement_alone_never_denies_an_untraced_process(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            output = self.run_guard(Path(tmp), "-DPOPOPX_ANTIDEBUG_ENFORCE")
            self.assertIn("ENV 1\n", output,
                          "only an attached debugger denies; enforcement must not trip on its own")


if __name__ == "__main__":
    unittest.main(verbosity=2)
