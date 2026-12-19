# Auth status state machine (`5ec50005`)

**[code]** for the wire decode, labels, poll semantics and capacity guard; **[sim]** for the
fake-link state-machine tests; the UI rendering is **[unverified]** beyond compilation; the
characteristic on a real peripheral is **[unverified]**.

## The read value

`state (1) | reason (1) | UTF-8 text`, no terminator. `reason` is the **signed** low byte of the
applying `POPOPX_ERR_*` code: the C core stores it as `int8_t`, so wire byte `0xF4` decodes to −12
(`POPOPX_ERR_CREDENTIAL`), never to 244. The decode table is pinned by
`PopopxPecsProvisioningTest.authStatusReasonIsTheSignedLowByteOfTheErrorCode`
(0x00→0, 0x01→1, 0x7F→127, 0x80→−128, 0xFF→−1, and every 0x80..0xFF wire byte lands in −128..−1).
`text` is decoded lossily — damaged UTF-8 can never crash the read.

## Six wire states, six presented labels

| Wire | C core name | Presented label | Terminal |
| --- | --- | --- | --- |
| 0 | `PECS_BLE_AUTH_IDLE` | Idle | no |
| 1 | `PECS_BLE_AUTH_RECEIVED` | Receiving | no |
| 2 | `PECS_BLE_AUTH_VERIFYING` | Verifying | no |
| 3 | `PECS_BLE_AUTH_STORED` | Committing | no |
| 4 | `PECS_BLE_AUTH_APPLIED` | Applied | yes |
| 5 | `PECS_BLE_AUTH_FAILED` | Failed | yes |

The hand-off brief names states 1 and 3 RECEIVING and COMMITTING; the C core's wire names are
RECEIVED and STORED. **Same bytes** — only the presentation differs. An unknown future state byte
decodes to a `null` state and presents as **Unknown state**, never as Applied
(`PopopxPecsAuthPollingTest` pins this, including that unknown is non-terminal so the poll keeps
its window).

## Write then poll

1. `writeAuthorization(credential)` — **one complete attribute write**. The profile defines no
   split for `5ec50005`; if the credential exceeds the write capacity the client throws an explicit
   exception naming both sizes instead of attempting anything undefined. Provisioning therefore
   requires `MTU ≥ credential + 3`; see [known-limitations.md](known-limitations.md).
2. A successful GATT write only means *queued*. The client then polls the same characteristic every
   **500 ms** for up to **20 s** (`PopopxPecsAuthPolling`).
3. Outcomes:
   - `Settled(APPLIED)` — the device applied the credential. The only success.
   - `Settled(FAILED)` — the device rejected it; the reason byte and text come from the device.
   - `TimedOut(last)` — the window ended without a terminal state. The UI says "No final status from
     the device yet (last: X)" — neutral: not a rejection, not a success.
   - `ReadFailed(last, cause)` — a disconnect or unreadable characteristic ended the poll. The UI
     says the authorization was written but the status is unreadable — again neither verdict.
4. Disconnect ends the poll immediately (`ReadFailed`). Closing the page cancels the polling
   coroutine (the delay is cancellable and cancellation propagates instead of masquerading as a
   read failure). The rewrite action behind a busy latch prevents two concurrent polls from the
   same sheet.
5. When a diagnostics sink is attached, a timeout emits exactly one
   `AUTH_POLL_TIMEOUT` event with `detail = "last=<wire byte>"` — no credential bytes.

## UI behaviour table

| Outcome | Shown | Colour | Meaning |
| --- | --- | --- | --- |
| Settled APPLIED | Applied — device text | success | credential applied by the device |
| Settled FAILED | Failed — device text | error | device rejected; device text verbatim |
| TimedOut | "No final status from the device yet (last: …)" | neutral | window ended; device may still apply |
| ReadFailed | "Authorization written, but the device status could not be read." | neutral | transport fact, no device verdict |
| Unknown state byte | Unknown state (text if any) | neutral | newer firmware; never success |

Only APPLIED and FAILED are terminal, so a poll can only settle on those two; the other rows are
the non-success outcomes the sheet renders without inventing a verdict.

GATT write success alone never displays success: `rewriteOk` becomes true only for
`Settled(APPLIED)`.

## Status

- Decode, label mapping, poll outcomes, cancellation, event emission: **[code]** + **[sim]**
  (`PopopxPecsAuthPollingTest`, 6/6, fake link with a real clock; signed-reason decode and the
  512-byte write-capacity wire sizes pinned by `PopopxPecsProvisioningTest` and
  `PopopxBleWriteCapacityTest`).
- The composed sheet flow (write → poll → render) compiles; its on-device rendering is
  **[unverified]** until [hardware-test.md](hardware-test.md) runs.
