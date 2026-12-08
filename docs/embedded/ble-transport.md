# BLE provisioning transport (Android side)

**[code]** for everything described here except where marked otherwise. The GATT calls themselves
are **[unverified]** on hardware — see [hardware-test.md](hardware-test.md).

Source: `apps/multiplatform/common/src/androidMain/kotlin/chat/popopx/common/embedded/PopopxPecsBleClient.kt`
plus the pure framing/diagnostics files in `commonMain/.../embedded/`.

## Service and characteristics

| UUID suffix | Characteristic | Direction | Shape |
| --- | --- | --- | --- |
| `5ec50002` | RX | phone → device | `u16 LE length | D2D frame`; a unit longer than `ATT MTU − 3` is split into consecutive plain writes, each at offset 0. The profile rules out GATT long writes: the Zephyr reference adapter rejects a non-zero offset. Length window 34..1024. |
| `5ec50003` | TX | device → phone | Notifications of the same unit shape; the client reassembles by the leading length prefix. |
| `5ec50004` | Offer | read | The canonical `popopx://pair?v=1&d=…` URI bytes (182 B canonical, no terminator; empty before the device signer exists). The app parses/decodes/verifies it through the strict Offer contract pipeline (`popopxPecsOfferValidate`) before a pairing sheet appears; the 121-byte binary offer is the decoded interior, never the characteristic value. |
| `5ec50005` | Authorization | write + read | The credential as **one complete attribute write** (no split is defined); an encoded credential larger than the write capacity is refused with both sizes named, never fragmented. Read back as `state | reason | UTF-8 text`. See [auth-status.md](auth-status.md). |
| `5ec50006` | CRL | write | Legacy whole-CRL write or the v0.3 fragment sequence. See [crl-fragmentation.md](crl-fragmentation.md). |

## Connect sequence

1. `connectGatt(TRANSPORT_LE)`, wait for the connection callback — 12 s bound.
2. Service discovery — 12 s bound.
3. `requestMtu(517)`; the negotiation result is awaited for 3 s. The write capacity of every later
   operation is recomputed from the stack's **latest reported MTU** as
   `((negotiatedMtu ?: 23) − 3).coerceIn(20, 512)` — the BLE floor of 23 while no negotiation has
   answered, and the ATT attribute-value ceiling of 512 above that. The requested 517 is **never**
   treated as negotiated, so a 517-byte request that negotiates nothing stays at 20 and a real
   517-byte negotiation yields 512, never 514.
4. Characteristic discovery, TX notification subscription, CCCD arm — 5 s bound.
5. Any failure retires the bridge before `disconnect()`/`close()`, so late callbacks from the failed
   attempt are ignored (see generations below).

Resulting capacities for the honest MTU ladder: **MTU 23 → 20, MTU 41 → 38, MTU 247 → 244,
MTU 517 → 512.** The last rung is 512, not 514: one GATT attribute value cannot exceed 512 bytes
(`PECS_BLE_ATT_VALUE_MAX` in the profile, `POPOPX_PECS_BLE_MAX_CHARACTERISTIC_VALUE` on the phone).
514 (`517 − 3`) is decoder-only arithmetic; no phone link can emit it. [code]

## Write serialization and timeouts

- One `Mutex` serializes all writes and a second `Mutex` serializes all reads; no two GATT
  operations of a kind are ever in flight together. Services are used with response
  (`WRITE_TYPE_DEFAULT`).
- A write is submitted and its completion awaited for 5 s. A timeout marks the link **unusable**
  (every later operation throws immediately) and emits `TX_TIMEOUT`. A late completion after a
  timeout cannot pollute the next operation because the link is never used again.
- A submit the stack refuses synchronously (Android: no buffer / controller busy / new
  `BluetoothStatusCodes` ≠ SUCCESS) emits `TX_QUEUE_FULL` and throws. A submit the stack accepted
  but later failed emits `TX_SUBMIT_FAILED` with the GATT status. A read that times out emits
  `READ_TIMEOUT` and poisons the link the same way as a write timeout.
- Read replies are correlated by characteristic UUID (`PopopxPecsGattReadCorrelator`): a callback
  for a sibling characteristic, a duplicated delivery, or one arriving with no outstanding request
  is discarded as `STALE_CALLBACK_IGNORED`, never consumed as the pending read's data. Callbacks
  already queued before a read is issued are drained first for the same reason. A disconnect ends
  the pending read immediately instead of surfacing as a timeout.

## Connection generations and stale callbacks

Each `connect()` gets a fresh bridge tagged with a monotonically increasing generation. Callbacks
carrying a retired bridge's generation are dropped and reported as `STALE_CALLBACK_IGNORED`, so a
callback from a previous link can never touch the new one's state. Retirement (disconnect callback,
failed connect, `close()`) also drops a partially reassembled RX unit and reports
`RX_REASSEMBLY_FAILED "link retired mid-unit"` — the disconnect path cannot silently
leave a fragment that would be completed by the next link.

Reconnect with the same address emits `RECONNECT_STARTED` / `RECONNECT_COMPLETED`. The device's Auth
status header survives a reconnect by design (the profile stores it), so a status poll that outlives
a drop usually ends as `READ_FAILED`, not as a device verdict — the UI says exactly that.

## Diagnostics event catalogue

Fixed set, one event per observable step; **no credential, CRL, key, session or token bytes** ever
enter an event. `detail` is a fixed shape chosen at the emit site (UUID prefix, byte count, stack
status code, generation). The catalogue and its ordering are pinned by
`PopopxBleFramingDiagnosticsTest`. [code]

| Kind | Emitted when |
| --- | --- |
| `TX_QUEUED` | A value is about to be handed to the stack. |
| `TX_COMPLETED` | The stack reported `GATT_SUCCESS` for the write. |
| `TX_QUEUE_FULL` | The stack refused the submit synchronously (nothing was sent). |
| `TX_SUBMIT_FAILED` | The stack accepted the submit but the completion reported a non-success status. |
| `TX_TIMEOUT` | No completion within 5 s; the link is poisoned. |
| `READ_TIMEOUT` | A characteristic read timed out; the link is poisoned. |
| `RX_FRAGMENT_RECEIVED` | One TX notification landed (byte count only). |
| `RX_REASSEMBLY_COMPLETED` | A full frame was reassembled (byte count only). |
| `RX_REASSEMBLY_FAILED` | Bad length prefix, or a retired link dropped a partial unit. |
| `RECONNECT_STARTED` | `connect()` on the address of the previous link. |
| `RECONNECT_COMPLETED` | That reconnect finished the full sequence. |
| `STALE_CALLBACK_IGNORED` | A callback arrived for a retired generation. |
| `AUTH_POLL_TIMEOUT` | The 20 s Auth status window elapsed without a terminal state (`detail = "last=<wire byte>"`). |

These are transport facts. Authorization success is decided only by the device's own status header
([auth-status.md](auth-status.md)); no event kind means "authorized".

## Status

- Connect/MTU/write/read state machines: **[code]** (Android compilation + desktop tests of the
  pure parts).
- Actual GATT behaviour on a phone against a PECS peripheral: **[unverified]** — no such peripheral
  was available. The hardware procedure is [hardware-test.md](hardware-test.md).
