# POPOPX Embedded — Android provisioning lane (Mobile Profile v0.3)

This directory documents the Android app's side of the PECS Mobile Profile v0.3 wire formats: the
BLE GATT provisioning transport, the CRL fragmentation push, the Auth status state machine, and the
Kotlin ↔ C core interop recipe. The device-side authority is the POPOPX Embedded SDK
(`popopx-embedded`): its `examples/interop/pecs_ble_profile.h` reassembler and the profile text in
`docs/en/mobile-profile.md` are normative; this app implements a client of that profile and never
redefines it.

## Verification legend

Every statement in these documents carries one of these labels:

| Label | Meaning |
| --- | --- |
| **[code]** | Verified by reading/compiling code and by desktop tests (pure functions, committed vectors, fake-link state machines). |
| **[sim]** | Exercised only through simulated transport — fakes, desktopTest clocks, committed interop vectors. Never a radio. |
| **[hw]** | Verified on real hardware (a real Android phone talking to a real PECS peripheral). |
| **[unverified]** | Not verified at all. |

There is no `[hw]` claim in this directory today: no PECS-capable firmware peripheral was available
while this round was built. Everything a phone + peripheral would have to prove lives in
[hardware-test.md](hardware-test.md) as **NOT RUN**. Do not read "APK builds" or "desktopTest green"
as hardware verification.

## Documents

| Document | Covers |
| --- | --- |
| [ble-transport.md](ble-transport.md) | GATT service/characteristic map, connect sequence, MTU negotiation, write serialization, diagnostics event catalogue, reconnect/generation isolation. |
| [crl-fragmentation.md](crl-fragmentation.md) | `5ec50006`: legacy whole-CRL writes vs `BEGIN`/`CHUNK`/`COMPLETE`, per-frame sizing, the C core's acceptance rules, the committed interop vectors. |
| [auth-status.md](auth-status.md) | `5ec50005`: the six-state wire header, the presented labels, poll window/timeout semantics, the 0005 write-capacity limit. |
| [interop-vectors.md](interop-vectors.md) | The shared Kotlin ↔ C vector file: format, generator, what each side asserts, how to regenerate. |
| [identity-eligibility.md](identity-eligibility.md) | Strategy 2 Ed25519 identity eligibility: JNI bridge contract, gate order in offer/credential/CRL/owner-key paths, fail-closed behavior, build wiring, vector parity. |
| [hardware-test.md](hardware-test.md) | The hardware interop procedure, the evidence matrix (all NOT RUN), PASS/FAIL/NOT RUN rules. |
| [known-limitations.md](known-limitations.md) | What this round cannot claim and the interface gaps the firmware team must confirm. |

## Summary of what is proven today

- The Kotlin CRL fragmenter reproduces, byte for byte, frames the C core's own decoder accepted:
  one committed vector file, both sides read it (**[code]**, [interop-vectors.md](interop-vectors.md)).
- The Auth status decode/label mapping and the 20 s poll (settle / neutral timeout / unreadable /
  cancellation) are pinned by desktop tests with a fake link (**[sim]**, [auth-status.md](auth-status.md)).
- The RX unit is split to `min(ATT MTU − 3, 512)` before every write, the write path queues at most
  one in-flight write per link, and a link whose write timed out can no longer be used (**[code]**,
  [ble-transport.md](ble-transport.md)).
- Missing: everything [hardware-test.md](hardware-test.md) lists. The phone has never talked to a
  PECS peripheral.
