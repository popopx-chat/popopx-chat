# PECS Binary Contract — iOS ↔ Embedded C Core

Status: implemented on `feat/ios-dev`; every byte-level claim below is pinned by
C-authored fixtures under `tests/interop/` produced from the Embedded tree
(`popopx-embedded` @ `d3d5c78362d8c6e15f3b8d80cfb8ebd0b7459e11`).

Normative sources: `docs/en/mobile-profile.md` (v0.3), `examples/interop/pecs_ble_profile.h`,
`core/credential.c`, `core/revocation.c`, `core/session.c`, `core/identity.c` of the
Embedded C Core. Where this document and those sources disagree, the C Core wins and
this document has a bug.

> JSON envelopes remain valid only for local persistence, UI state, and LAN/debug
> traffic. Nothing on the BLE provisioning path (5ec50005 / 5ec50006) or the D2D
> data plane uses JSON.

## 1. GATT surface (Mobile Profile v0.3)

| Characteristic | UUID | Direction | Payload |
|---|---|---|---|
| Service | `5ec50001-706f-4f70-8a2b-706f706f7821` | — | — |
| RX | `5ec50002-706f-4f70-8a2b-706f706f7821` | phone → device | `u16 LE length \| one D2D frame` (34..1024), optional ATT slicing |
| TX | `5ec50003-706f-4f70-8a2b-706f706f7821` (CCCD) | device → phone | same unit framing |
| Offer | `5ec50004-706f-4f70-8a2b-706f706f7821` | device → phone | device offer (pairing id, nonce, identity, capabilities) |
| Authorization | `5ec50005-706f-4f70-8a2b-706f706f7821` | phone → device | raw bytes, **no length prefix**: canonical Binary `'PC'` credential; read = 3-field status |
| CRL | `5ec50006-706f-4f70-8a2b-706f706f7821` | phone → device | raw bytes, **no length prefix**: whole `'PR'` write or B/K/E fragments |

Write capacity = `min(negotiated MTU − 3, 512)` bytes per physical write
(`PopopxPECSBLEFraming.chunkSize`, clamped to ≥ 1 at MTU 20). The profile has no
GATT long writes; larger *framed* units (RX/TX) go out as consecutive
`.withResponse` writes at offset 0. The provisioning characteristics do not slice
that way — see §2 (refusal above the window on `5ec50005`) and §3 (B/K/E on
`5ec50006`). iOS cannot request an MTU: CoreBluetooth reports the negotiated
`maximumWriteValueLength(for: .withResponse)` (already MTU − 3), the central adds
the 3-byte ATT overhead back to reconstruct the MTU, and `chunkSize` subtracts it
again — one physical write never exceeds the negotiated payload and never
exceeds the 512-byte profile cap.

## 2. Binary `'PC'` credential (core/credential.c)

```
off  size  field
0    2     magic "PC"
2    1     version (1)
3    1     flags (bit0 SELF_ISSUED)
4    2     capabilities (u16 LE)
6    2     reserved (0)
8    8     serial (u64 LE)
16   8     not_before (i64 LE)
24   8     not_after  (i64 LE, 0 = never)
32   32    issuer Ed25519 public key
64   32    subject Ed25519 public key
96   1     label_len
97   N     label (0..32 bytes, UTF-8)
97+N 64    Ed25519 signature over bytes [0, 97+N)
```

Sizes: 161..193 bytes total. The provisioning path writes the whole credential as one ATT
value (`.withResponse`, offset 0). The profile defines no fragmentation on `5ec50005`, so a
credential larger than the write window is refused client-side rather than sliced. Capability
bits (`PECS_CAP_*`): `MESSAGE = 1`, `ROUTE = 2`, `RELAY = 4`; the BLE grant maps app
scopes so MESSAGE is always present and ROUTE/RELAY ride with `d2d.relay`.

Verification mirrors `popopx_credential_verify`: anchor == issuer, Ed25519 valid over
the prefix, validity window contains now, subject/capability checks by the caller.

Serial semantics: on the wire the serial is an opaque u64 LE — the C Core assigns it
no range restriction and reads only serial 0 specially, and only in CRL matching
(wildcard). The iOS store mints non-zero u63 values (Android parity), assigns one
lazily on the first binary push, persists it with the device record and reuses it
for later mints and CRL entries. The u63 ceiling is a store minting policy, not a
protocol rule; a >u63 value would still round-trip through the codec.

## 3. Binary `'PR'` revocation list (core/revocation.c)

```
off  size  field
0    2     magic "PR"
2    1     version (1)
3    1     flags (0)
4    4     epoch (u32 LE)
8    8     issued_at (i64 LE)
16   4     ttl_s (u32 LE)
20   4     count (u32 LE, <= 16)
24   32    issuer Ed25519 public key
56   40n   entries: subject (32) + serial (u64 LE, 0 = revoke all serials)
56+40n 64  Ed25519 signature over [0, 56+40n)
```

Size window sent over BLE: 120..760 bytes (`PECS_BLE_CRL_LEGACY_MIN`,
`PECS_CRL_MAX_SIZE`). A payload that fits one write is sent whole and verbatim —
first byte `'P'` — which is both the legacy form and the v0.3 single-write form.
Larger payloads use the fragment protocol on the same characteristic:

```
BEGIN      'B' | tx_id (1) | part (1) | payload slice
           logical payload = total u16 LE | epoch u32 LE | SHA-256(whole CRL, 32)
           sliced into ceil(38 / (capacity - 3)) ordered parts
CHUNK      'K' | tx_id (1) | seq u16 LE | offset u16 LE | data
           offsets are absolute into the whole CRL
COMPLETE   'E' | tx_id (1)
```

`tx_id` is a non-zero byte chosen per push; the device drops the reassembly on a gap,
a duplicate, a wrong `tx_id`, or a digest mismatch. At the default 20-byte write
window the BEGIN payload splits 17/17/4.

## 4. Authorization status read (5ec50005)

```
state (1) | reason (1, signed int8 — low 8 bits of POPOPX_ERR_*) | UTF-8 text (rest)
```

States: 0 IDLE, 1 RECEIVED, 2 VERIFYING, 3 STORED, 4 APPLIED, 5 FAILED. Only
APPLIED means the credential is live; STORED means persisted, handle reload pending.
A state byte newer than this build is treated as failure for UI purposes while the raw
byte stays readable; the status is not a grant and never marks APPLIED by inference.

Note: the task brief's table named state 1 "RECEIVING" and state 3 "COMMITTING";
the C Core wire values are RECEIVED and STORED. This build implements the C Core
values and reports the naming difference here.

## 5. D2D frame (RX/TX units, core/session.c transport)

```
off  size  field
0    2     magic 'P','X'
2    1     version (1)
3    1     type: 1 DATA, 2 CONTROL
4    1     flags: bit0 ENCRYPTED
5    1     TTL (16 at creation; zeroed in AAD)
6    2     reserved (0)
8    8     src node id (u64 LE)
16   8     dst node id (u64 LE)
24   8     seq (u64 LE)
32   2     payload length (u16 LE)
34   N     payload
```

Frame size 34..1024. CONTROL frames travel unencrypted (`flags = 0`, `seq = 0`) with
`kind (1)` first in the payload: kind 1 handshake, kind 2 credential. DATA frames use
`flags = ENCRYPTED` and payload = `ciphertext ‖ tag(16)`; plaintext is
`topic_len (1) ‖ topic (1..32 UTF-8) ‖ application payload`.

- nonce = `4 zero bytes ‖ u64 LE seq`
- AAD = the 34-byte header with the TTL byte (offset 5) zeroed
- cipher = ChaCha20-Poly1305 (`Noise_XX_25519_ChaChaPoly_SHA256`)

`popopx_node_id(ed_pub)` = first 8 bytes of SHA-256(ed_pub) as a little-endian u64.

## 6. Noise session (phone = initiator, device = responder)

Suite: `Noise_XX_25519_ChaChaPoly_SHA256`, revision 34, with two C-dialect choices
that are observable in `core/session.c` and must not be "fixed":

1. bootstrap hash `h = SHA-256(protocol_name)`, `ck = h` (not the padded name);
2. empty handshake payload fields are omitted (`payload_len == 0` adds no field).

Handshake messages (all payloads empty): msg1 = `e`(32), msg2 = `e ‖ enc(s)`(80),
msg3 = `enc(s)`(48). After msg3, `hkdf2(ck, NULL, 0)` splits transport keys:
initiator tx = k1, rx = k2; responder tx = k2, rx = k1.

Identity bind (both sides): CONTROL kind 1 body `0xB7 ‖ ed_pub(32) ‖ sig(64)` where
sig is Ed25519 over `label32("POPOPX-PECS-BIND-v1") ‖ h ‖ ed_pub`; `label32` is the
label zero-padded to 32 bytes. A bind is accepted only if the signature verifies, the
Ed25519 key is the device key from the QR/offer, and its birational X25519 map equals
the Noise static key seen in the handshake (`popopx_ed25519_to_x25519_pub`).

Credential presentation: the phone self-issues a `'PC'` credential
(caps ⊇ MESSAGE, serial 0, label "owner") in CONTROL kind 2 and accepts the device's
only if it verifies under the owner anchor, names the offered device key as subject,
and carries MESSAGE. Replay: 64-frame window, bit 0 = highest sequence; a replayed
DATA frame is dropped silently (matching `POPOPX_ERR_REPLAY`); an AEAD failure
poisons the session.

Ed25519 → X25519 map (`popopx_identity_to_x25519`): `x_sk = clamp(SHA-512(seed)[0..32))`,
`x_pk` = Montgomery u of the Ed25519 y: `u = (1+y)/(1−y) mod 2^255−19`, sign bit
stripped, non-canonical y and y == 1 rejected.

Rekey (v1.2): the C Core implements a role-locked rekey (`POPOPX-PECS-REKEY-v1`):
only the initiator may start it (`popopx_session_rekey_seal_start` rejects any
other role), the responder replies/finishes, new TX/RX keys derive via HKDF2 from
both current keys and two 32-byte salts, the TX sequence resets, and the old RX
key/window stay usable for a bounded tombstone window. The Swift session does
not implement rekey and no fixture covers it — recorded as an unresolved gap in
the audit report; this is not a license to invent a different variant.

## 7. Swift implementation map

| Contract | Swift |
|---|---|
| `'PC'` codec | `PopopxPECSBinaryCredential` (PopopxPECSBinary.swift) |
| `'PR'` codec | `PopopxPECSCRL` (PopopxPECSBinary.swift) |
| Auth status | `PopopxPECSAuthStatus` (PopopxPECSBLEFraming.swift) |
| Units, B/K/E, raw writes | `PopopxPECSBLEFraming` / `PopopxPECSBLECRLFragment` |
| Field arithmetic, map | `PopopxPECSCurve25519` |
| D2D frames, replay, session | `PopopxPECSD2DWire`, `PopopxPECSReplayWindow`, `PopopxPECSNoiseSession` |
| XX handshake (shared with mesh) | `PopopxMeshKit.PopopxNoiseXXHandshake` with `hashProtocolName: true, omitEmptyPayloadField: true` |

## 8. Fixtures and verification

`scripts/interop/fixture_gen.c` links the host archive of the C Core
(`popopx-embedded/build-local/libpecs.a`) and writes `tests/interop/`:
credential/CRL/auth-status artifacts, B/K/E write sequences at MTU 20/23/247,
negative fixtures, and the full session transcript (`session/`): msg1/msg2/msg3,
both binds, both credentials, sealed records in both directions, three negatives,
and `expected.json` with the deterministic seeds, node ids, and hashes.

```sh
./scripts/interop/gen-pecs-interop-fixtures.sh     # regenerate (needs the Embedded host build)
./scripts/interop/verify-fixtures.sh               # SHA-256 manifest check
```

The Swift tests (`PopopxPECSInteropTests`) consume the same directory: encode/decode
and verify C-authored bytes, reproduce C's exact handshake messages and sealed
records under the same ephemeral seeds, validate Swift-signed artifacts against the
C prefix semantics, and require C-authored negatives to be rejected. Ed25519
signatures are compared by prefix + verification, not bytes — CryptoKit uses
randomized nonces where the C core is deterministic (RFC 8032), and both verifiers
accept either.

## 9. Evidence status

| Area | Status |
|---|---|
| Binary codecs, framing, B/K/E, auth status decode | CODE_VERIFIED + HOST_SIMULATED (C-authored fixtures) |
| Noise XX session, bind, credential, replay | HOST_SIMULATED (C-authored transcript, both roles) |
| BLE transport over CoreBluetooth | CODE_VERIFIED (fake transport); no real stack in tests |
| Real MCU peripheral (ESP32-S3 / nRF52840) | BLOCKED — no hardware on this host; nothing here is HARDWARE_VERIFIED |
