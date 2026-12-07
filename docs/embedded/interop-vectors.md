# Kotlin ↔ C core interop vectors

**[code]** — generated, committed, and asserted by tests on both sides this round.

The CRL fragmentation lane has exactly one authoritative decoder: the C core's
`pecs_ble_crl_write` in `popopx-embedded/examples/interop/pecs_ble_profile.h`. The Android encoder
(`PopopxPecsCrlFragmenter`) must produce frames that decoder accepts. To prove that without two
hand-written sample sets, one committed file carries the frames the C core itself accepted, and the
Kotlin test must reproduce them byte for byte.

## The file

`apps/multiplatform/common/src/desktopTest/resources/pecs-v03-interop-vectors.txt`

```
# popopx-pecs-ble-vectors v1
auth_states=0,1,2,3,4,5
vector capacity=20 epoch=1760000000 tx_id=7 crl_len=120 legacy=0 crl_sha256=<64 hex>
crl=<hex>
frame=<hex>
…
end
```

- Line 1 is the format version; both readers assert it.
- `auth_states` is the C core's `PECS_BLE_AUTH_*` ladder; the Kotlin test asserts its own
  `PopopxPecsAuthState` wires equal this string and the literal `0,1,2,3,4,5`.
- Each vector: the write capacity fed to the fragmenter, epoch, transaction id, CRL length, legacy
  flag, SHA-256 over the CRL, the CRL bytes, and every physical write. On a real link the client's
  capacity is `min(negotiated ATT MTU − 3, 512)`; the `capacity=514` rungs below are
  decoder-shape inputs only (see [Capacity has three different meanings](#capacity-has-three-different-meanings)).

## The generator

`tools/pecs-interop/pecs_vectors.c` + `tools/pecs-interop/run.sh`. The harness:

1. Builds a deterministic 'P'-led CRL per vector.
2. Encodes BEGIN/CHUNK/COMPLETE (or the legacy whole write) with the profile rules.
3. Feeds **every frame** through the C core's `pecs_ble_crl_write`.
4. Records the vector only if every frame returns `POPOPX_OK`, every frame fits the declared
   capacity, and the mailbox pop returns the exact CRL bytes.
5. Exits non-zero without writing the file on any failure.

Regenerate (needs the built C core):

```
EMBEDDED=~/popopx-chat/popopx-embedded BUILD=build-v11 tools/pecs-interop/run.sh
```

CI does not need the C toolchain: the committed file is what the Kotlin tests read.

## What each side pins

C side (harness exit code, at generation time): frames accepted in order, digest checked, mailbox
bytes identical, per-frame capacity respected.

Kotlin side (`PopopxPecsInteropVectorTest`, 3 tests):

- format version and the auth wire ladder;
- Kotlin `sha256(crl)` equals the C-recorded digest (so the digest the Kotlin encoder embeds in
  BEGIN is the one the C decoder compares against);
- `PopopxPecsCrlFragmenter.frames(...)` equals the recorded frames frame-for-frame, every frame
  within capacity;
- legacy iff `crl_len ≤ capacity`, the legacy frame IS the CRL;
- fragmented form starts with BEGIN, ends with a 2-byte COMPLETE carrying the same `tx_id`;
- coverage: capacities 20/38/244/514 (514 decoder-shape only), sizes 120/200/300/760, both forms,
  and the MTU-23 worst case pinned at 3 + 55 + 1 writes.

## Capacity has three different meanings

The word "capacity" names three unrelated sizes; conflating them is the easiest way to misread
these vectors:

| Layer | Value | What it bounds |
| --- | --- | --- |
| ATT write capacity | `min(negotiated MTU − 3, 512)` — 23→20, 41→38, 247→244, 517→**512** | One plain GATT write. Never 514: one attribute value cannot exceed 512 bytes. |
| PECS unit | 34..1024-byte frame behind a 2-byte prefix (`PopopxPecsBleFraming`) | One D2D frame on RX/TX, split across writes when longer than the ATT capacity. |
| CRL document | 120..760 bytes (`PECS_CRL_MIN_SIZE`..`PECS_CRL_MAX_SIZE`) | The whole signed revocation list; 760 bytes exceeds any single 512-byte write, which is exactly why B/K/E fragmentation exists. |

So a 760-byte CRL at a 517 MTU is carried as B/K/E frames of at most 512 bytes each — the 512 is
the transport ceiling, the 760 is the document ceiling, and neither is the 1024-byte PECS unit
ceiling.

## Coverage today

| capacity (MTU) | crl sizes | form |
| --- | --- | --- |
| 20 (23) | 120, 760 | fragmented |
| 38 (41) | 200 | fragmented |
| 244 (247) | 200, 760 | legacy, fragmented |
| 514 (517) | 120, 300 | legacy (both; decoder-shape capacity) |

Epoch values are distinct per vector; `tx_id` varies. Adding a vector means editing `SPECS` in the
harness, regenerating, and committing the file — never hand-editing the file.

## Scope of this vector set

- **7 vectors, 91 frames**, per-vector frame counts 13 / 59 / 10 / 6 / 1 / 1 / 1.
- **Positive-only.** Every committed frame is one the C decoder accepts; the file contains no
  malformed or out-of-order frames by construction (the generator records a vector only after the
  decoder accepted all of it).
- The negative/out-of-order branches (skipped BEGIN part, duplicate CHUNK, stale-tx CHUNK) are
  covered separately, C-side, by `tools/pecs-interop/negative_tests.c` via
  `tools/pecs-interop/run-negative-tests.sh` — they are not in this file.
- This set covers **only the CRL fragmentation encode/decode lane**. It is **not** a complete
  Mobile Profile v0.3 conformance suite: the PC credential encoding, the Auth characteristic
  writes/reads, the 121-byte Offer, and the D2D session frames are pinned by their own tests
  ([auth-status.md](auth-status.md), `PopopxPecsBinaryTest`) and are out of scope here.

## Status

- The committed file was regenerated this round from the C core at `popopx-embedded/build-v11`
  (harness exit 0; 7 vectors, 91 frames). **[code]**
- The same frames over a real GATT link: **[unverified]** — see [hardware-test.md](hardware-test.md).
