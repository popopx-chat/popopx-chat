# Hardware interop test procedure and evidence matrix

Nothing in this file has run yet. **Every row is NOT RUN.** [unverified]

A host simulation, a desktopTest, a compiled APK, or a dex-literal probe is **not** hardware
verification. Only a real Android phone talking to a real PECS peripheral, with the evidence files
below, can turn a row into PASS/FAIL.

## Equipment matrix (fill per run)

| Field | Value |
| --- | --- |
| Phone model / Android build | _required_ |
| Phone BLE adapter (chip, supported MTU range) | _required_ |
| App commit (Android repo) / APK sha256 (arm64-v8a) | _required_ |
| PECS firmware version + source commit | _required_ |
| Board (ESP32-S3 NimBLE / nRF52840 Zephyr) | _required_ |
| Peripheral antenna / enclosure | _required_ |
| Distance, RF environment | _required_ |
| Negotiated `ATT MTU` observed | _required_ |
| Date / operator | _required_ |

## Procedure (13 steps)

1. Flash the PECS firmware build under test; record its commit and version.
2. Verify the GATT profile: service `5ec50001-706f-4f70-8a2b-706f706f7821` with characteristics
   `5ec50002`..`5ec50006` present (nRF Connect / equivalent).
3. Launch the app, open Discover → embedded device flow, scan, connect. Record the negotiated MTU
   and the derived write capacity.
4. Pair: read the 121-byte offer; the app shows the offer only after its signature verifies.
5. Grant: rewrite the authorization. The app must show **Applied** only after the device's status
   header says APPLIED; capture the resulting logcat diagnostic events.
6. Status: observe the 500 ms poll; confirm the terminal state and the device text rendering.
7. CRL legacy: push a CRL that fits one write (e.g. a few revocations at MTU 517); confirm the
   device log shows the legacy `'P'` write path.
8. CRL fragmented: force a small MTU (23) or a large CRL; confirm the BEGIN/CHUNK/COMPLETE frames
   arrive in order, every frame ≤ capacity, and the device mailbox applies the new CRL.
9. Interrupt: kill the link mid-CRL (walk away / power-cycle the peripheral). Confirm the device
   drops the reassembly (10 s idle / disconnect) and the app reports the disconnect without a fake
   success.
10. Reconnect: reconnect and confirm stale callbacks from the old generation are ignored
    (`STALE_CALLBACK_IGNORED` in logcat) and the Auth status header survives.
11. Revoke: revoke a device, push the CRL with the next epoch; confirm the device persists the new
    list across reboot.
12. Repeat step 8 with the two other MTU rungs (247, 41); record each capacity.
13. Export evidence and mark every row PASS or FAIL. Anything not run stays NOT RUN.

## Evidence files (per run)

- `logcat` capture of the app for the whole session (diagnostic events, no secrets);
- peripheral firmware log (mailbox pop, Ed25519 verdict, persistence slot, epoch);
- BLE sniffer capture or nRF Connect log for the CRL push (frame sizes prove ≤ capacity);
- `sha256sum` of the installed APK;
- screenshots of the Applied status and the revoked-device CRL view;
- the filled equipment matrix.

## Evidence matrix

| # | Claim | Status | Reason |
| --- | --- | --- | --- |
| 1 | Profile service/characteristics discoverable | **NOT RUN** | no PECS firmware peripheral available |
| 2 | MTU negotiation → capacity ladder (23/41/247/517) | **NOT RUN** | same |
| 3 | Pairing over the 121-byte offer | **NOT RUN** | same |
| 4 | Credential provision end-to-end (write → APPLIED) | **NOT RUN** | same |
| 5 | Auth status poll over the air (settle/timeout/disconnect) | **NOT RUN** | same |
| 6 | Legacy whole-CRL write | **NOT RUN** | same |
| 7 | Fragmented CRL push at MTU 23 | **NOT RUN** | same |
| 8 | Fragmented CRL push at MTU 247 / 517 | **NOT RUN** | same |
| 9 | Mid-push disconnect drops reassembly | **NOT RUN** | same |
| 10 | Reconnect: stale-generation isolation | **NOT RUN** | same |
| 11 | CRL epoch bump + persistence across reboot | **NOT RUN** | same |
| 12 | Entitlement/revocation visible to firmware | **NOT RUN** | same |

What *is* verified (do not confuse with the above): the pure encoders/parsers and the state
machines are **[code]**/**[sim]** as labelled in the sibling documents. The hardware column in this
matrix is empty until a run happens.
