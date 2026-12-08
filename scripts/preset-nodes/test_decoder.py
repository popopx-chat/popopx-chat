#!/usr/bin/env python3
"""Native half of the preset-node contract: compiles ``cpp/PopopxPresetNodes.c`` against the
tracked ``PopopxPresetNodesData.generated.c`` and pins the return-code contract, the buffer
boundaries, the placeholder roundtrip, the per-kind ``injected`` provenance markers and the
tracked-file golden.

Run: python3 scripts/preset-nodes/test_decoder.py
"""

import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
CPP = REPO / "apps" / "multiplatform" / "common" / "src" / "commonMain" / "cpp"
DECODER = CPP / "PopopxPresetNodes.c"
DATA = CPP / "PopopxPresetNodesData.generated.c"
GEN = HERE / "generate.py"

sys.path.insert(0, str(HERE))
import generate  # noqa: E402

HARNESS_C = """\
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "PopopxPresetNodes.h"

int main(int argc, char **argv) {
    if (argc < 3) return 2;
    int kind = atoi(argv[1]);
    unsigned long requested = strtoul(argv[2], NULL, 10);
    printf("INJECTED %d %d\\n", popopx_preset_nodes_smp_injected,
           popopx_preset_nodes_xftp_injected);
    char *buf = requested ? (char *)malloc(requested) : NULL;
    if (buf != NULL) memset(buf, 'S', requested);
    int rc = popopx_preset_nodes_copy(kind, buf, requested);
    printf("RC %d\\n", rc);
    if (rc == 0 && buf != NULL) {
        size_t length = strlen(buf);
        printf("LEN %zu\\n", length);
        printf("HEX ");
        for (size_t i = 0; i < length; i++) printf("%02x", (unsigned char)buf[i]);
        printf("\\n");
    }
    if (buf != NULL) {
        int intact = 1;
        for (unsigned long i = 0; i < requested; i++) {
            if (buf[i] != 'S') { intact = 0; break; }
        }
        printf("SENTINEL %s\\n", intact ? "INTACT" : "CHANGED");
        memset(buf, 0, requested);
        free(buf);
    }
    return 0;
}
"""

EMPTY_DATA_C = """\
#include <stdint.h>
const int popopx_preset_nodes_smp_injected = 0;
const uint32_t popopx_preset_nodes_smp_length = 0;
const uint8_t popopx_preset_nodes_smp_order[1] = { 0 };
const unsigned char popopx_preset_nodes_smp_stream[1] = { 0 };
const unsigned char popopx_preset_nodes_smp_data[1] = { 0 };
const int popopx_preset_nodes_xftp_injected = 0;
const uint32_t popopx_preset_nodes_xftp_length = 0;
const uint8_t popopx_preset_nodes_xftp_order[1] = { 0 };
const unsigned char popopx_preset_nodes_xftp_stream[1] = { 0 };
const unsigned char popopx_preset_nodes_xftp_data[1] = { 0 };
"""

CC_AVAILABLE = subprocess.run(["sh", "-c", "command -v cc >/dev/null"]).returncode == 0


def compile_harness(directory: Path, data_sources: tuple[Path, ...]) -> Path:
    binary = directory / "preset_nodes_harness"
    harness = directory / "harness.c"
    harness.write_text(HARNESS_C, encoding="utf-8")
    result = subprocess.run(
        ["cc", "-std=c11", "-O2", "-I", str(CPP), "-o", str(binary),
         str(harness), str(DECODER), *[str(path) for path in data_sources]],
        capture_output=True, text=True,
    )
    if result.returncode != 0:
        raise AssertionError(result.stderr)
    return binary


def run_harness(binary: Path, kind: int, cap: int) -> dict[str, str]:
    result = subprocess.run([str(binary), str(kind), str(cap)], capture_output=True, text=True)
    if result.returncode != 0:
        raise AssertionError(result.stderr)
    fields = {}
    for line in result.stdout.splitlines():
        name, _, value = line.partition(" ")
        fields[name] = value
    return fields


@unittest.skipUnless(CC_AVAILABLE, "a C compiler is required")
class DecoderContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tmp = tempfile.TemporaryDirectory()
        cls.binary = compile_harness(Path(cls.tmp.name), (DATA,))

    @classmethod
    def tearDownClass(cls) -> None:
        cls.tmp.cleanup()

    def test_the_tracked_tables_decode_to_the_placeholder_lists(self) -> None:
        for kind, name in ((0, "smp"), (1, "xftp")):
            payload = "\n".join(generate.FALLBACK[name])
            fields = run_harness(self.binary, kind, 8192)
            self.assertEqual("0", fields["RC"])
            self.assertEqual(str(len(payload.encode())), fields["LEN"])
            self.assertEqual(payload.encode(), bytes.fromhex(fields["HEX"].strip()),
                             f"kind {kind} roundtrip")

    def test_small_buffers_return_minus_two_and_stay_untouched(self) -> None:
        fields = run_harness(self.binary, 0, 8)
        self.assertEqual("-2", fields["RC"], "one byte short of length+1 must refuse")
        self.assertEqual("INTACT", fields["SENTINEL"])
        exact = len("\n".join(generate.FALLBACK["smp"]).encode())
        short = run_harness(self.binary, 0, exact)
        self.assertEqual("-2", short["RC"], "cap == length leaves no room for the NUL")
        self.assertEqual("INTACT", short["SENTINEL"])
        fits = run_harness(self.binary, 0, exact + 1)
        self.assertEqual("0", fits["RC"])
        self.assertEqual(str(exact), fits["LEN"])

    def test_null_buffer_and_unknown_kind(self) -> None:
        self.assertEqual("-2", run_harness(self.binary, 0, 0)["RC"], "NULL buffer")
        unknown = run_harness(self.binary, 99, 64)
        self.assertEqual("-1", unknown["RC"], "unknown kind")
        self.assertEqual("INTACT", unknown["SENTINEL"], "unknown kind must not write")

    def test_zero_length_tables_report_minus_three(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            empty = directory / "empty_data.c"
            empty.write_text(EMPTY_DATA_C, encoding="utf-8")
            binary = compile_harness(directory, (empty,))
            self.assertEqual("-3", run_harness(binary, 0, 64)["RC"])

    def test_tracked_placeholder_markers_are_zero(self) -> None:
        for kind in (0, 1):
            fields = run_harness(self.binary, kind, 64)
            self.assertEqual("0 0", fields["INJECTED"], f"kind {kind}: placeholder must not claim injection")

    def test_injected_marker_flips_per_kind(self) -> None:
        cases = (
            ("smp", "NODE_SMP_SERVERS=smp9.example.org,smp10.example.org\n",
             ["smp9.example.org", "smp10.example.org"], "1 0"),
            ("xftp", "NODE_XFTP_SERVERS=xftp9.example.org\n",
             ["xftp9.example.org"], "0 1"),
        )
        for kind_name, env_line, hosts, markers in cases:
            with self.subTest(kind=kind_name), tempfile.TemporaryDirectory() as tmp:
                directory = Path(tmp)
                env_path = directory / "preset.env"
                env_path.write_text(env_line, encoding="utf-8")
                fresh = directory / "fresh.c"
                result = subprocess.run(
                    [sys.executable, str(GEN), "--env", str(env_path), "--out", str(fresh)],
                    capture_output=True, text=True,
                )
                self.assertEqual(0, result.returncode, result.stderr)
                binary = compile_harness(directory, (fresh,))
                fields = run_harness(binary, 0, 64)
                self.assertEqual(markers, fields["INJECTED"],
                                 f"{kind_name}-only env must flip exactly one marker")
                for kind, name in ((0, "smp"), (1, "xftp")):
                    decoded = run_harness(binary, kind, 8192)
                    self.assertEqual("0", decoded["RC"])
                    expected = "\n".join(hosts if name == kind_name else generate.FALLBACK[name])
                    self.assertEqual(expected.encode(), bytes.fromhex(decoded["HEX"].strip()),
                                     f"{kind_name} env, decode {name}")

    def test_the_tracked_file_matches_fresh_fallback_generation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            fresh = Path(tmp) / "fresh.c"
            result = subprocess.run(
                [sys.executable, str(GEN), "--env", str(Path(tmp) / "absent.env"), "--out", str(fresh)],
                capture_output=True, text=True,
            )
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(DATA.read_bytes(), fresh.read_bytes(),
                             "the tracked tables must equal a fresh fallback build")


if __name__ == "__main__":
    unittest.main(verbosity=2)
