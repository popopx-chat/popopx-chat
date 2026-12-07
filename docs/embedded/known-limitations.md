# Known limitations (Mobile Profile v0.3, Android lane)

Honest list of what this round does **not** cover. Nothing here is a promise that a later round
will silently fix it — each item names what evidence would close it.

## Hardware

- **No PECS firmware peripheral was available.** All 12 hardware claims in
  [hardware-test.md](hardware-test.md) are NOT RUN. Pairing, the credential write, the status poll,
  and the CRL push have never crossed a real GATT link. [unverified]
- **No UI run against the status header.** The Auth outcome rendering compiles and its state logic
  is unit-tested, but no screen has shown a real APPLIED/FAILED/timeout from a device. [unverified]

## Interface gaps for the firmware team

1. **`5ec50005` has no defined split.** The credential is one complete attribute write; the client
   throws when `credential bytes > write capacity` (`min(ATT MTU − 3, 512)`) instead of inventing a
   fragmentation. Provisioning a credential larger than the negotiated capacity therefore cannot
   proceed. Either the credential profile guarantees a small size, or firmware must define a
   document-less split (e.g. GATT long write) for this characteristic. **Do not guess a wire format
   here.**
2. **Server/client epoch agreement.** The CRL `epoch` carried in BEGIN is the app's revocation
   epoch; the device treats it as declared metadata. Replay/ordering policy across epochs is
   firmware-side and was not exercised (no peripheral).
3. **CRL size ceiling vs. ledger cap.** The app's in-memory ledger holds up to 64 entries but one
   GATT push carries at most 16 (760 bytes). Larger ledgers need multiple pushes or a profile
   extension; the client currently refuses instead of truncating.

## Verification-boundary reminders

- desktopTest green, APK builds, and dex-literal probes are **code** evidence; they must never be
  reported as "BLE works".
- The committed interop vectors prove encoder/decoder agreement, not radio behaviour.
- The diagnostics events are transport facts; authorization success is only ever the device's
  APPLIED header.
