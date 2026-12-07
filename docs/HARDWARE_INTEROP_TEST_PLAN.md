# PECS Hardware Interop Test Plan

Purpose: upgrade the phone↔device evidence from HOST_SIMULATED to HARDWARE_VERIFIED
against a real MCU peripheral. Until every row in §6 is executed and recorded on this
host and device pair, the repository must not claim HARDWARE_VERIFIED anywhere.

## 1. Prerequisites

| Item | Requirement |
|---|---|
| Firmware | Embedded C Core @ `d3d5c78362d8c6e15f3b8d80cfb8ebd0b7459e11` or newer, built for the board |
| Hardware | ESP32-S3 or nRF52840 board running the Mobile Profile v0.3 GATT server |
| Phone | iPhone on iOS 17+ with a `feat/ios-dev` build (unsigned device build is fine for bench testing) |
| Owner identity | A PECS owner key on the phone, exported as the QR/share the device trusts |
| Desk | BLE range < 1 m, serial console attached to the board, phone logging via Console.app or `devicectl` |
| Baseline | `tests/interop/` regenerated from the same firmware commit (`verify-fixtures.sh` green) |

Safety: never print or export private keys, full credentials, or replayable session
artifacts in logs or the test record. Record SHA-256 digests and lengths instead.
For negative tests, use a scratch owner identity, never the production one.

## 2. Pairing and offer

1. Flash the firmware, open the serial console, confirm the offer characteristic
   (`5ec50004`) advertises a pairing id + nonce.
2. On the phone: Discover → My Devices → scan; confirm the device appears and the
   offer shows the expected pairing id.
3. Accept the offer; the phone arms a Noise initiator session and writes msg1 as a
   CONTROL frame on RX (`5ec50002`).
4. PASS: serial console shows the responder consuming msg1 and replying msg2; phone
   reaches the credential stage without a `bindInvalid`/`credentialRejected` error.
   Record: handshake hash (hex), both node ids, frame sizes.

## 3. Authorization (Binary `'PC'`)

1. From the device detail page, authorize. The phone writes the canonical `'PC'`
   credential raw to `5ec50005` (whole in one write at the bench MTU; multiple
   `.withResponse` writes only if the credential exceeds the write window).
2. Poll the status read. PASS requires the state walk to end at APPLIED (4) with the
   firmware's own text, and the phone UI to show APPLIED/authorized.
3. Negative: authorize a credential signed by a scratch key not in the device's
   anchor set. PASS = device reports FAILED (5) or stays RECEIVED/VERIFYING →
   FAILED, the phone never shows APPLIED, and the UI shows the failure state.
4. Negative: truncate the credential by one byte in a scratch build; PASS = device
   rejects (FAILED), phone shows FAILED.
5. Record: credential length, status bytes per poll (state|reason|text), final state.

## 4. Revocation (Binary `'PR'` and B/K/E)

1. Push a CRL that fits one write (≤ write window, ≥ 120 bytes). PASS: the device
   consumes the whole `'P'`-leading payload; serial console shows the parsed epoch
   and entries; a subsequent authorization attempt by a revoked subject is refused
   by the device (policy check is firmware-side; record the device's response).
2. Push a CRL of 400..760 bytes so the B/K/E path engages (at MTU 23, capacity 20 →
   BEGIN parts 17/17/4, then CHUNKs and COMPLETE, all `.withResponse`). PASS: serial
   console shows the reassembly completing, digest matching, and the epoch bump;
   the phone writes exactly `PopopxPECSBLEFraming.crlFragments` output.
3. Negative: flip one CHUNK byte in a scratch build (or inject a duplicate frame).
   PASS = device drops the reassembly and does not bump the epoch.
4. Record: MTU, capacity, part sizes, frame count, tx id, digest.

## 5. D2D data plane

1. With a session ACTIVE, publish a message from the phone (topic ≤ 32 bytes).
   PASS: the device opens the sealed DATA frame (RX) and the phone receives the
   device's sealed reply on TX with the expected topic/payload.
2. Replay: re-send a previously captured DATA frame byte-for-byte from a debug hook.
   PASS = silent drop on both ends, no plaintext surfacing, no session poisoning.
3. Tamper: flip one byte of a DATA frame ciphertext or of the AAD/TTL byte. PASS =
   the receiver poisons the session and the UI reports the failure; no plaintext.
4. MTU sweep: run steps 1–2 at MTU 23, 247, and 517 (iOS negotiates the MTU; verify
   the actual value on the console). PASS at each = the same plaintext semantics,
   correct ATT slicing on RX/TX, and unchanged CRL fragment math.
5. Record: MTU per leg, frame seq numbers, topics, payload SHA-256s.

## 6. Evidence record template

For each row: date, phone model/iOS, board/firmware commit, MTU, artifact digests,
serial-console excerpt (redacted), phone log excerpt (redacted), verdict.

| # | Case | Status (currently) |
|---|---|---|
| 1 | Offer + Noise handshake over the air | NOT_RUN — BLOCKED (no peripheral) |
| 2 | Owner credential APPLIED | NOT_RUN — BLOCKED |
| 3 | Foreign/truncated credential refused | NOT_RUN — BLOCKED |
| 4 | Whole-CRL write, epoch bump | NOT_RUN — BLOCKED |
| 5 | B/K/E reassembly 400..760 B @ MTU 23 | NOT_RUN — BLOCKED |
| 6 | Corrupt CHUNK rejected | NOT_RUN — BLOCKED |
| 7 | Sealed DATA both directions | NOT_RUN — BLOCKED |
| 8 | Replay drop | NOT_RUN — BLOCKED |
| 9 | Tamper poisons session | NOT_RUN — BLOCKED |
| 10 | MTU 23 / 247 / 517 sweep | NOT_RUN — BLOCKED |

## 7. Exit criteria

HARDWARE_VERIFIED is earned only when rows 1–10 all pass on one recorded
phone+board pair with the firmware commit named above the C Core baseline, the
`tests/interop/` manifest still verifies, and no test issued a private key or
replayable secret into logs. Any one failing row downgrades the whole set to
BLOCKED with the failing evidence attached.

Intermediate statuses used before that: CODE_VERIFIED (logic pinned by unit tests),
HOST_SIMULATED (C-authored fixtures / fake BLE transport), COMPILE_VERIFIED
(device build only). None of these may be reported as hardware success.
