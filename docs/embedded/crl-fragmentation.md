# CRL fragmentation on `5ec50006`

**[code]** for the wire rules and the Kotlin encoder (verified against the C core's own decoder via
the committed vectors). **[unverified]** on hardware — see [hardware-test.md](hardware-test.md).

Normative profile: `popopx-embedded/docs/en/mobile-profile.md` (CRL fragmentation) and
`popopx-embedded/examples/interop/pecs_ble_profile.h` (`pecs_ble_crl_write`).

## Window

- A signed CRL is 120..760 bytes (`POPOPX_PECS_CRL_MIN_SIZE` / `POPOPX_PECS_CRL_MAX_SIZE`); the
  760-byte ceiling admits **16 entries** of 40 bytes in a 56-byte header + 64-byte signature
  (`POPOPX_PECS_CRL_MAX_ENTRIES`). The Android ledger cap of 64 entries is larger than what one
  GATT push can carry — a larger CRL is refused with an explicit exception, never truncated.
- A CRL that fits **one** write (`size ≤ write capacity`) goes out as the legacy whole-CRL form: the
  bytes verbatim, first byte `'P'` (`PPX-CRL 1 …`). Firmware predating v0.3 keeps working.

## Fragmented form

```
BEGIN    'B' | tx_id | part u8 | payload slice   payload: total u16 LE | epoch u32 LE | SHA-256(crl)  (38 B)
CHUNK    'K' | tx_id | seq u16 LE | offset u16 LE | data
COMPLETE 'E' | tx_id                                                     (2 B)
```

- One frame per physical GATT write; every frame ≤ write capacity (`ATT MTU − 3`, clamped to
  20..512). GATT long writes are not part of the profile — the device rejects a non-zero offset.
- The 38-byte BEGIN payload is sliced in at most **3** parts (`capacity − 3` bytes per part). At
  MTU 23 (capacity 20) that is the profile's worked example: **17 / 17 / 4**.
- CHUNK data is `capacity − 6` bytes; seq and offset are consecutive little-endian counters.
- One random `tx_id` per push.

### Worked example (from the committed vectors)

A 760-byte CRL at capacity 20 (MTU 23): 3 BEGIN frames (17+17+4 payload bytes) + 55 CHUNK frames
(14 data bytes each) + 1 COMPLETE = **59 writes**. The vector file pins the exact frame count and
every byte; see [interop-vectors.md](interop-vectors.md).

Capacities exercised by the committed vectors: 20 (MTU 23), 38 (MTU 41), 244 (MTU 247), 514
(MTU 517); CRL sizes 120, 200, 300, 760; both legacy and fragmented forms. The 514 rung is a
**decoder-shape input only**: a phone caps one write at 512 bytes (`min(ATT MTU − 3, 512)`), so no
client-emitted frame ever exceeds 512 even on a 517-byte MTU. The three capacity layers are spelled
out in [interop-vectors.md](interop-vectors.md#capacity-has-three-different-meanings).

## The C core's acceptance rules (device side, authoritative)

From `pecs_ble_crl_write` — the Kotlin client is built to satisfy these, and the vector harness
proves it frame by frame:

- BEGIN parts must arrive in order 0, 1, 2 and together fill exactly 38 bytes; a violation drops
  the whole reassembly (`POPOPX_ERR_STATE`).
- CHUNK requires `seq == next_seq` **and** `offset == bytes so far`; any mismatch drops everything.
- COMPLETE must be exactly 2 bytes; the reassembled length must equal the declared total and the
  SHA-256 over the whole CRL must match; otherwise the push is dropped (`POPOPX_ERR_AUTH`). The
  digest is an integrity check, **not** a signature — the device still runs Ed25519 verification and
  two-slot persistence after the mailbox pop.
- A reassembly idle for 10 s (`PECS_BLE_CRL_FRAG_TIMEOUT_MS`) is dropped; connect/disconnect clears
  it. A full mailbox keeps the reassembly so a retried COMPLETE can drain it.
- A failed push can never overwrite the stored CRL.
- A wrong `tx_id` (a CHUNK from a superseded transaction) drops the **current** reassembly too — the
  normative profile text lists "a wrong `tx_id`" among the gaps/duplicates that drop it.
- Dedicated negative tests for the skipped-BEGIN-part, duplicate-CHUNK and stale-tx-CHUNK branches:
  `tools/pecs-interop/negative_tests.c` (run with `tools/pecs-interop/run-negative-tests.sh`).

## Status

- Wire format, sizing at every MTU rung, legacy/fragmented split: **[code]** — the C decoder
  accepts every generated frame and returns the exact CRL from its mailbox; the Kotlin fragmenter
  reproduces those frames byte for byte (`PopopxPecsInteropVectorTest`, 3/3).
- The BLE TX path that delivers these frames (split-to-capacity, per-write timeout, queue
  serialization): **[code]** on Android compilation, **[unverified]** over the air.
- Real peripheral end-to-end: **[unverified]** — no PECS firmware peripheral was available.
