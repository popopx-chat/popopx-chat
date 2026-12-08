# ROUND I-C2-A — iOS Offer Compatibility Audit (read-only)

Status: **IOS_I_C2_AUDIT_PASS**

Date: 2026-12-08. This phase modified no production code, no tests, no
build configuration, no Embedded/Android worktree. The only writes were this
report and one probe binary under `/tmp`.

Authority order used throughout: **Embedded published contract at the pinned
tag > Embedded reference code at the pinned tag > Android implementation
(reference only)**. No behaviour was invented; every client rule below is
traced to a file:line at the pinned commit.

---

## 1. Git baseline

iOS worktree (`/Users/elliot/popopx-chat/popopx-chat-ios`, branch `feat/ios-dev`):

```text
HEAD    f4cc670c7605933c6e6295ecd8ccde343ba1a8eb
        feat(ios): integrate shared identity core
remote  origin/feat/ios-dev = f4cc670c7  (ls-remote, this audit)
frozen  origin/master = origin/stable = 7e8ce37260b4f0ff00da8708846fdb76dee58a17
tag     v1.2.0 = 36b3a2ee7cfe92b3ca80b51f312d87d2642b7956 (peeled b0f3202df…)
status  only pre-existing untracked reports:
          docs/reports/IOS_OFFER_COMPATIBILITY_FIX_REPORT.md
          docs/reports/ROUND_I_C1_A_IOS_XCFRAMEWORK_INTEGRATION_SCOPING.md
          docs/reports/ROUND_I_C1_B_LOCAL_COMMIT_AUDIT.md
```

The three untracked reports predate this round and were preserved byte-for-byte.
master/stable/v1.2.0 were not touched.

Embedded worktree (`/Users/elliot/popopx-chat/popopx-embedded`):

```text
HEAD    31ed6e5b4caa82ef756908c2b6186c5bba4f91bb
tag     round-i-b1-identity-eligibility -> tag object b44698167f07bf5eae9b274146147b3c93beccdc
        -> commit 31ed6e5b4caa82ef756908c2b6186c5bba4f91bb   (rev-parse, re-measured)
status  modified docs/hardware-matrix (other lane's in-flight work) + untracked
        tests/interop/offer/ package, docs/en/offer-contract-v0.3.md,
        docs/reports/EMBEDDED_OFFER_CONTRACT_AUDIT.md — read only, nothing written.
```

Android worktree (`/Users/elliot/popopx-chat/popopx-chat-android`):

```text
HEAD    abc78db31a508369c5d84dc752b8851939864379
branch  feat/android-parity
state   PopopxPecsOfferContract.kt, the four offer desktopTests and the two
        vectors JSON files are UNTRACKED (uncommitted lane work); two unrelated
        embedded tests are modified. Read only, nothing written.
```

Identity corpus digests, re-measured this audit:

```text
Embedded  tests/interop/ed25519-identity-eligibility/vectors.tsv
iOS copy  tests/interop/ed25519-identity-eligibility/vectors.tsv
          both sha256 09b1ca03a04cc34fa8f71900502a31086c090c9a16aa44cc94a58aeecd4b1418
          23 lines = header + 22 data rows
```

---

## 2. Embedded Contract source (pinned tag)

### 2.1 Where the contract actually lives

The pinned tag contains the Offer contract in four committed places, and
nowhere else:

| Artefact | Path @ 31ed6e5 | Role |
|---|---|---|
| Wire format + URI forms + state machine | `docs/en/pairing.md` (lines 11–46 wire table, 50–56 URI grammar, 91–107 expiry semantics, 159–162 transport-agnostic carriage) | normative prose |
| Constants, structs, API | `include/popopx/pecs_pairing.h` (13–52 constants incl. `PECS_PAIR_URI_PREFIX` :49; 63–106 structs/API) | normative interface |
| Behaviour (authority) | `core/pairing.c` — `b64url_value` :21, `b64url_decode` :77, `offer_payload` :133, `offer_signature_msg` :140, binding :148, decode :287–355, uri/from_uri :357–399, cred decode :5xx | normative implementation |
| Official tests | `tests/test_pairing.c` (roundtrip URI :79–94, expiry 2000/1500/2001/0 :138–154, tampered/truncated :159–167, from_uri :171–174) | normative behaviour pin |
| BLE transport | `docs/en/mobile-profile.md` :44–50 UUID table, :58–59 MTU, :72–78 Offer characteristic | normative transport |

Not part of any commit (untracked WIP in the Embedded worktree, used here as
supplementary reference only, precedence subordinate to the four artefacts
above): `docs/en/offer-contract-v0.3.md` (sections A–S), the 47-vector corpus
under `tests/interop/offer/`, and `docs/reports/EMBEDDED_OFFER_CONTRACT_AUDIT.md`.
The doc itself states that where it and the code disagree, the code wins; this
audit verified every rule against the code, not the doc.

### 2.2 §2.4 table — verified row by row against the pinned source

| §2.4 item | Verdict | Evidence |
|---|---|---|
| Scheme `popopx` | confirmed, case-sensitive | `PECS_PAIR_URI_PREFIX "popopx://pair?v=1&d="` (`pecs_pairing.h`:49); exact `strncmp` (`pairing.c`:392) |
| Host `pair` | confirmed, part of the literal prefix | same; `device-pair` is **not** a valid v0.3 Offer host — it belongs to the legacy phone-side codes only |
| Version `v=1` only | confirmed | literal in prefix; `v=2`/missing → prefix mismatch → `POPOPX_ERR_ARG` |
| Data parameter `d` | confirmed | literal `d=` is the last prefix byte |
| Unpadded Base64URL | confirmed | alphabet A–Z a–z 0–9 `-` `_` (`pairing.c`:21–35); `=` is not in the alphabet → `ERR_ARG`; `pairing.md`:50–51 “no `=` padding” |
| Prefix case-sensitive | confirmed | `strncmp`, not `strncasecmp` (`pairing.c`:392) |
| No implicit percent decoding | confirmed | `%` not in alphabet → `ERR_ARG`; no decoding step exists |
| `+` never a space | confirmed | `+` not in alphabet → `ERR_ARG` |
| No extra padding | confirmed | as “Unpadded Base64URL” |
| Invalid Base64URL strictly rejected | confirmed | non-alphabet byte anywhere → `POPOPX_ERR_ARG` (`pairing.c`:95–96, 103–104, 111–112) |
| Length mod 4 = 1 rejected | confirmed | `in_len % 4 == 1` → `ERR_ARG` (`pairing.c`:81) |
| Decoded payload exactly 121 B | confirmed | `len != PECS_PAIR_OFFER_LEN` → `POPOPX_ERR_CREDENTIAL` (`pairing.c`:396–397) |
| Magic `0xB8` | confirmed | `PECS_PAIR_MAGIC` (`pecs_pairing.h`); decode check (`pairing.c`:287–310 region) |
| Body 57 B | confirmed | `PECS_PAIR_SIGNED_LEN 57`; layout `pairing.md`:28–46 |
| Signature 64 B | confirmed | `offer_payload`/verify (`pairing.c`:133–138, 349–351) |
| Signed preimage `label[32] ‖ body` | confirmed | `pair_label "POPOPX-PECS-PAIR-v1"` (`pairing.c`:13) zero-padded to 32 (`:140–147`); 89-byte message |
| `not_after` int64 little-endian | confirmed | write `px_st64le` (`pairing.c`:137); read `px_ld64le` (`:339`) |
| `not_after = 0` = no expiry | confirmed | condition `now_s != 0 && not_after != 0 && now_s > not_after` (`:353–354`); official test now=0 → OK (`test_pairing.c`:151–154) |
| Unsupported version rejected | confirmed | prefix mismatch → `ERR_ARG` |
| v2 rejected | confirmed | same |
| Parameter ordering | no choice exists | exactly one parameter inside the literal prefix; any other order/extra text breaks the base64url alphabet |
| Duplicate parameters | rejected by construction | `&`/`=` outside alphabet → `ERR_ARG`; corpus pins rc −1 (e.g. duplicate-`d` vector) |
| Unknown parameters | rejected by construction | same mechanism; corpus pins rc −1 |

No row of the §2.4 summary conflicts with the pinned source. One boundary
detail the summary does not state and the code defines: the decoder performs
no canonical pad-bit check on the final quantum (trailing bits of the last
character are ignored, as permitted by RFC 4648 §3.5 decoders). See §18.1.

### 2.3 Wire format (normative, `pairing.md`:28–46 / `pairing.c`:129–147)

```text
offset  size  field
0       1     magic 0xB8
1       32    peer_pub (Ed25519 device identity)
33      16    nonce (one-time, regenerated per boot and per phone connection)
49      8     not_after (i64 LE unix seconds, 0 = no expiry)
57      64    Ed25519 signature over label32("POPOPX-PECS-PAIR-v1") ‖ bytes[0,57)
total   121
URI: "popopx://pair?v=1&d=" + unpadded base64url(121 B)   -> 182 chars
PECS_PAIR_URI_MAX = 288 (covers the credential form)
```

Binding (used by the pairing grant, unchanged this round):
`pairing_id = SHA-256(89-byte message)`;
`offer_nonce_hash = SHA-256(label32("POPOPX-PECS-PAIR-NONCE-v1") ‖ nonce)`
(`pairing.c`:148–165; header :80).

### 2.4 Decode order (the client must mirror this order)

`popopx_pair_offer_from_uri` (`pairing.c`:382–399):

1. exact 20-byte prefix `strncmp` → else `ERR_ARG` (−1);
2. `b64url_decode` with `cap = 121` on the remainder (NUL-terminated `strlen`):
   mod-4-1 → `ERR_ARG`; **need > 121 before the alphabet scan** → `ERR_BUFFER`
   (−5); non-alphabet byte → `ERR_ARG`;
3. decoded length ≠ 121 → `ERR_CREDENTIAL` (−12);
4. `popopx_pair_offer_decode` (`pairing.c`:287–355): length/magic → `ERR_CREDENTIAL`;
   **Strategy 2 eligibility gate first** (`:345–347`);
   Ed25519 verify (`:349–351`) → `ERR_CREDENTIAL`;
   expiry (`:353–354`) → `ERR_TIME` (−7); else OK.

C rc vocabulary: `OK 0, ERR_ARG −1, ERR_BUFFER −5, ERR_TIME −7, ERR_CREDENTIAL −12`.

### 2.5 Corpus provenance and execution (brief §5.7 re-find)

Re-found at `tests/interop/offer/` (untracked Embedded WIP, never committed):

```text
offer-vectors.json   sha256 278e014ae24984a6322a86106679cc135759a555258fb8b2911fece1e761f6c1
manifest.json        pins embedded_commit d3d5c78362d8c6e15f3b8d80cfb8ebd0b7459e11,
                     counts 47/8/39/44/3, trusted key ed54a59f…c279
inventory            47 vectors = 8 positive + 39 negative
                     44 core-executable + 3 transport-declared
                     (negative_trailing_nul, negative_gatt_read_failed,
                      negative_gatt_disconnected — declarations, not core tests)
```

Executed this audit, read-only, entirely outside the repos:

```text
probe     /tmp/offer_probe_ic2  (cc -std=c11 -O1 -Wall -Wextra -Werror,
          offer_probe.c + build-i-b1-rel/libpecs.a + libpecs_pal_posix.a)
command   python3 tests/interop/offer/verify_offer_vectors.py \
            --probe /tmp/offer_probe_ic2 --build-dir …/build-i-b1-rel
output    "47 total (8 positive, 39 negative), 44 core-executable, 3 transport-declared"
          "44 passed, 1 failed"
failure   the only failure is the metadata commit gate:
          manifest embedded_commit 'd3d5c78…' != HEAD '31ed6e5…'
VERIFIER_RC=1
```

Interpretation: all 44 executable vectors pass against the pinned build.
The single failure is provenance drift, not behaviour: the corpus manifest was
generated at `d3d5c78`, whose child `31ed6e5` adds the Strategy 2 gate
(+12 lines in `core/pairing.c`, +109 in `core/ed25519.c`, new corpus/tests — the
only behavioural change to the offer path is the eligibility gate at
`pairing.c`:345). The corpus trusted key passes that gate, so execution is
unaffected. The iOS copy in Phase B will pin the file digest (not the
commit-equality check) and record this drift.

---

## 3. Android comparison source (reference only)

All Android Offer files are UNTRACKED lane work at `abc78db31`; they were read
as an implementation cross-check, never as protocol authority.

| Concern | Android file:line |
|---|---|
| Strict pipeline (GATT framing → prefix → need → alphabet → decode → magic → eligibility → verify → expiry → pin) | `PopopxPecsOfferContract.kt`:187–300 (`popopxPecsOfferValidate` :187, need arithmetic :83, parseUri :306, eligibility :251, verify :268, expiry :278, pin :286) |
| GATT layer rules | `:195–216` — empty → `OFFER_URI_INVALID/NOT_READY`; any NUL → `OFFER_VALUE_INVALID`; >288 → `OFFER_INPUT_TOO_LONG` |
| BLE read (no parsing in transport) | `PopopxPecsBleClient.kt`:481–484 (`readOfferValue` returns bytes exactly, “never trimmed”) |
| Production call site | `PopopxEmbeddedDevicesView.kt`:207 (`popopxPecsOfferValidate(GATT_CHARACTERISTIC_BYTES, now, pinnedKey)`) |
| Sheet conversion | `PopopxPecs.kt`:462–497 (`deviceId` derived, `nonceHex`, `notAfterSeconds`, binding, `rawUri=""` for GATT) |
| Legacy disposition in Android | `PopopxPecs.kt`:508–514 — binary branch first (`PopopxPecsPairOffer.fromUri`), then the legacy JSON query parser as fallback. This is *the Android choice*; the iOS brief requires explicit isolation instead (§4.8 / §17 below) |
| Vector execution | `PopopxPecsOfferVectorTest.kt`:106–233 asserts the same corpus (`278e014a…` byte-identical copy under desktopTest resources, untracked) and 44 core-executable passes |

Android vs Embedded divergences found: none at the byte level (same prefix,
same need-before-alphabet order, same alphabet, same eligibility-before-
signature order, same strict `>` expiry; same acceptance of pad-bit aliases).
Android's extra legacy fallback is a compatibility decision outside the v0.3
contract — iOS will not copy the silent fallback (see §17).

---

## 4. iOS current call chain (before changes)

```text
PopopxPECSBLEScanView (header comment :8; connect on tap :220)
  -> PopopxPECSBLECentral.connect
  -> GATT discover, readValue(offer 5ec50004)                 BLECentral:961
  -> didUpdateValueFor -> handleOffer(data)                    BLECentral:971–991 (:984–985)
  -> String(data:utf8)?.trimmingCharacters(in:.whitespacesAndNewlines)  :721–722
  -> PopopxPECSPairRequest(text:)   (LEGACY pk/n query parser)  :723, Wire.swift:312–469
  -> expectedDeviceID != request.deviceID -> .offerMismatch      :727–728
  -> @Published offer + phase .offerReady                        :731–732, :377
  -> ScanView .onReceive(central.$offer) -> sheet                ScanView:100–109
  -> PopopxDeviceAuthorizeSheet(request:ble:)                    Views.swift:459

QR / deep link funnel (second entry):
  scanner text  NewChatView:739 -> PopopxPECSPairInbox.handleScanned   Views.swift:57–61
  URL           ContentView:506 -> PopopxPECSPairInbox.handleURLOpen   Views.swift:63–71
  sheet hosts   POPOPXApp:27/:188, NewChatView:635/:675
  all of them also land in PopopxPECSPairRequest(text:)
```

Current parser facts (`PopopxPECSWire.swift`):

- `URLComponents(string:)` at :353, scheme/host lowercased :354–355, raw query
  split on `&` :360, `removingPercentEncoding` on keys and values :367–368,
  `allowedKeys` whitelist :346/:369, duplicate rejection. Hosts
  `["device-pair", "pair"]` (:41); key material `pk`, nonce `n` (hex 4…64 B),
  declared `id`, `caps/scopes/name/chip/lan/port` metadata.
- Final Strategy-2 gate `PopopxPECSIdentityGate.isEligible(publicKey)`
  (`Wire.swift`:437; shim `PopopxPECSIdentityCore.swift`:78–108, fail-closed
  `.unavailable`; restore paths :576/:580).
- Conclusion: a genuine v0.3 `d=` URI has no `pk`/`n`/`id` and is rejected →
  `.offerInvalid`. The BLE path is functionally incompatible with v0.3
  firmware today; the QR funnel equally.

Shared-core boundary already in place (Round I-C1-B):

- `apps/ios/Vendor/PopopxPECSCore` — vendored 6-source slice at 31ed6e5;
  static XCFramework built by `scripts/ios/build-pecs-identity-xcframework.sh`
  (deterministic, `ZERO_AR_DATE=1`); exported symbols asserted at script
  :107 (`_popopx_ed25519_public_key_eligible`) and the smoke link :112–131.
- `popopx_ed25519_verify(pk[32], msg, len, sig[64])` is declared in the
  vendored `pecs_crypto.h`:58–59 and exported by both slices (nm evidence in
  `build-info.json` `slices.*.global_text_symbols`, produced by script :148–158).
  **No interface gap**: Phase B needs no new C surface.

---

## 5. URI parser differences

| Aspect | Embedded v0.3 | iOS today | Required iOS target |
|---|---|---|---|
| Scheme case | exact lowercase bytes | lowercased compare (accepts `POPOPX://`) | exact bytes, case-sensitive |
| Host | literal `pair` in prefix | `device-pair` or `pair`, lowercased | v0.3 path: literal `pair` only |
| Version | literal `v=1` in prefix | `v == "1"` query value | literal prefix |
| Data | literal `d=` | not recognised (unknown key → reject) | literal prefix, remainder is base64url |
| Ordering/duplicates/unknown | impossible by construction | per-key whitelist + explicit duplicate reject | alphabet-level rejection (a `&`/`=` is `ERR_ARG`) |
| Percent decoding | none (`%` → `ERR_ARG`) | `removingPercentEncoding` applied | none (no URL APIs at all) |
| `+` | `ERR_ARG` | not space-converted, but any `+` fails later | `ERR_ARG` at alphabet check |
| Padding `=` | `ERR_ARG` | `decodeKey` tolerant path exists only for pk | `ERR_ARG` |
| mod 4 = 1 | `ERR_ARG` before anything else | n/a | `ERR_ARG` first |
| Length | need > 121 → `ERR_BUFFER` **before** alphabet; ≠121 after decode → `ERR_CREDENTIAL` | n/a | identical order |
| Trailing NUL | invisible to C (`strlen`); transport must reject | trim() strips whitespace, not NUL; NUL breaks UTF-8 decode → nil | transport layer rejects any NUL explicitly (parity with Android `:203–209`) |
| Trailing whitespace/newline | `ERR_ARG` (not in alphabet) | **trimmed away today** (`:721–722`) | no trimming; `ERR_ARG` |

The target order is fixed by `pairing.c`:382–399 and is byte-for-byte
reproducible in Swift without any Foundation URL type. The iOS parser will
operate on the raw `Data` bytes first (transport layer), then on a strict
UTF-8 decode, then on raw ASCII base64url bytes — never on `URLComponents`.

## 6. Binary layout differences

iOS has no 121-byte decoder today. Required target = §2.3 exactly:
offsets 0/1/33/49/57, sizes 1/32/16/8/64, i64 LE via explicit byte assembly
(no `load(as:)` unaligned reads, no host-endian assumptions), magic and length
checked before any field is read. The existing grant/challenge code already
pins the same 89-byte preimage for `pairing_id` (`PopopxPECSTests` :364
Python-cross-checked), so the layout is not new to the codebase; only the
offer decoder is.

## 7. Signature verification differences

- Embedded authority: `popopx_ed25519_verify` over the 89-byte message
  (`pairing.c`:349–351; `pecs_crypto.h`:58).
- iOS today: no offer signature verification exists; the legacy path trusts
  the transport and the QR code, gating only on key eligibility
  (`Wire.swift`:437). Owner-key signing (grants/CRL) uses CryptoKit — that is
  a different key and a different message, untouched by this round.
- Target: call the shared C Core `popopx_ed25519_verify` through a thin Swift
  shim next to `PopopxPECSIdentityCore.swift`. **No CryptoKit on this path.**
  A verification failure maps to `INVALID_SIGNATURE` with rc −12 preserved.

## 8. Identity eligibility integration differences

- Embedded order: eligibility **before** signature (`pairing.c`:345–349), so
  an ineligible key never reaches verify; rc is `POPOPX_ERR_CREDENTIAL`.
- Android: same order (`PopopxPecsOfferContract.kt`:251 before :268).
- iOS today: eligibility exists and is shared-core-backed
  (`PopopxPECSIdentityGate`, fail-closed) but is only used for the legacy
  `pk` field and stored-record restore — there is no offer path.
- Target: reuse `PopopxPECSIdentityGate.verdict(for:)` unchanged (same
  reason mapping :18–30, same `.unavailable` = reject). No second verdict
  source, no CryptoKit fallback, no relaxed predicate.

## 9. Expiration differences

- Embedded: `now_s != 0 && not_after != 0 && now_s > not_after` → `ERR_TIME`
  (`pairing.c`:353–354); official test pins 2000/1500 OK, 2001 ERR_TIME,
  now=0 OK (`test_pairing.c`:138–154). `now_s = 0` is the deliberate
  “no clock” mode of the C API — clients always pass a real clock; the
  client-side zero-means-no-expiry applies to `not_after`, not `now_s`.
- iOS today: no offer expiry concept; the sheet shows a derived validity for
  the grant, not the offer.
- Target (state ladder, never one boolean):

```text
PARSE_VALID      bytes decode, magic/length ok
SIGNATURE_VALID  C-core verify passes           (rc 0)
IDENTITY_ELIGIBLE shared-core predicate passes  (checked before signature, per contract)
TIME_VALID       not_after == 0 || now <= not_after (strict '>' refuses)
OFFER_ACCEPTED   all four, plus the caller's key pin
```

`Date().timeIntervalSince1970` clamped into Int64; `not_after == Int64.max`
must not overflow (sheet conversion saturating, same as Android
`PopopxPecs.kt`:620–630).

## 10. BLE transport differences

Published contract (`mobile-profile.md`:72–78): characteristic 0004 is
**Read**, returns the UTF-8 pair URI **without terminator**, produced by
`popopx_pair_offer_create()`+`popopx_pair_offer_uri()`; regenerated after
boot and after each phone connection; **may be empty before initialisation**.
Single connection: the server permits one phone connection at a time
(“exactly one owner”; connection-scoped regeneration). Nothing in the
transport transforms the URI — the bytes on 0004 are the URI text.

iOS today: `readValue(for: offer)` once after characteristic discovery
(`BLECentral`:961); CoreBluetooth delivers the complete attribute value
(reassembly of long reads is performed by the platform; no client Read-Blob
loop exists or is needed, unlike Android where `PopopxPecsGattReadCorrelator`
disambiguates stack callbacks). `handleOffer` then **trims** the string
(`:721–722`) — a transport-layer transform the contract forbids — and the
stale header comment in `PopopxPECSBLEFraming.swift`:11 still claims “raw
bytes (121-byte 0xB8 offer)”, which contradicts the published URI-text
transport. Target layering (mandatory, brief §2.7/§4.2):

```text
Data (characteristic value)
 -> transport validation: empty -> notReady; contains 0x00 -> invalid;
    count > 288 -> tooLong; strict UTF-8 decode (no trim, no BOM strip)
 -> URI byte parser (prefix)      -> (separate unit)
 -> base64url / 121-byte / preimage / C-core verify / C-core eligibility / expiry
```

Transport tests and parser tests stay in separate test methods (§5.6).

## 11. Production call sites (what Phase B must touch)

| # | Site | File:line | Change class |
|---|---|---|---|
| 1 | `handleOffer` | `PopopxPECSBLECentral.swift`:718–733 | replace internals with transport validation + strict pipeline; no trimming; `.offerInvalid`/`.offerMismatch` preserved |
| 2 | offer read | `PopopxPECSBLECentral.swift`:961, :984–985 | unchanged |
| 3 | stale comment | `PopopxPECSBLEFraming.swift`:11 | comment-only correction |
| 4 | inbox funnel | `PopopxPECSViews.swift`:35–72 | strict parser first; legacy parser isolated to this funnel only |
| 5 | legacy initializer | `PopopxPECSWire.swift`:312–469 | mark legacy-only (`init?(legacyText:)`), keep behaviour for the funnel, unreachable from BLE transport |
| 6 | single gate | `PopopxPECSWire.swift`:437 | unchanged (legacy path keeps its gate) |
| 7 | derived ID | `PopopxPECSWire.swift`:271–294 | reuse for binary offers (`POPX-…` from SHA-256(pubkey)) — this is also what the pin compares |
| 8 | sheet | `PopopxPECSViews.swift`:459, ScanView:100–109 | feed a `PopopxPECSPairRequest` built by a factory from the validated offer (no parser reuse) |
| 9 | store authorize | `PopopxPECSDeviceStore.swift`:198–270 | unchanged (consumes the request model) |

No other producer of pairing codes exists in the repo (grep for `&pk=`,
`device-pair` finds only comments and the Wire constants; the app never
*renders* a pk/n QR — it only consumes codes). There is no server, no cloud,
no second transport that could bypass the parser.

## 12. Required source files

New:

- `apps/ios/Shared/Features/PECSDevices/PopopxPECSOffer.swift` — transport
  validation, strict URI/base64url/record decoder, preimage builder, C-core
  verify + eligibility calls, expiry, `PopopxPECSOfferError` (15-case
  taxonomy, rc preserved), `PopopxPECSOffer` model, factory to
  `PopopxPECSPairRequest` (deviceID derived, nonce hex, transports=["ble"],
  raw URI preserved).
- Shim addition (same file or `Embedded/`) for `popopx_ed25519_verify` with
  `POPOPX_ERR_*` → taxonomy mapping; identity via existing
  `PopopxPECSIdentityGate`.

Modified:

- `PopopxPECSBLECentral.swift` (handleOffer; new `.offerNotReady`-class
  outcome optional — see §17 step 3),
- `PopopxPECSWire.swift` (legacy initializer renamed/marked; no behavioural
  change inside it),
- `PopopxPECSViews.swift` (funnel: strict first, legacy second),
- `PopopxPECSBLEFraming.swift` (comment),
- `apps/ios/POPOPX.xcodeproj/project.pbxproj` (new test file + fixtures wiring,
  four-insertion rule).

Untouched: `PopopxPECSIdentityCore.swift`, `Vendor/PopopxPECSCore/**`,
`PopopxPECSDeviceStore.swift`, grant/CRL/Noise code, all UUIDs, pbxproj
version lines.

## 13. Required test files

- New `PopopxPECSOfferTests.swift` (bundle target “POPOPX Snapshots”):
  URI positives/negatives, base64url negatives, binary negatives, expiry,
  signature/identity separation, transport layering, golden-vector execution,
  funnel routing, BLE-call-path simulation (transport bytes → handleOffer
  seam → validated request).
- New fixture copies (byte-identical, digest-pinned):
  `tests/interop/offer/offer-vectors.json` +
  `tests/interop/offer/manifest.json` (repo root, same convention as the
  identity corpus), plus a small checked-in README note of provenance/drift.
- Existing, must stay green and unchanged in intent:
  `PopopxPECSTests.swift` (18 tests; legacy parser + binding pins — legacy
  tests stay, they now exercise the isolated legacy initializer),
  `PopopxPECSIdentityTests.swift` (14 tests; identity gate untouched),
  identity corpus replay 22/22 (its 14 tests read the vendored TSV).

## 14. Regression risks

1. **Legacy funnel behaviour** — the scanner/deep-link path must keep
   accepting shipped v1.2.0 `device-pair` codes; isolation (strict-first,
   legacy-second, both unit-tested) prevents silent mixing while preserving
   user flows. Any copy change is out of scope.
2. **Reconnect pinning** — the BLE reconnect path passes
   `expectedDeviceID` from the stored record (`ScanView`:481). For binary
   offers the pin becomes `PopopxPECSDeviceID.make(peer_pub)` equality; this
   matches the documented derivation (`Wire.swift`:269–270) that firmware
   provisioning uses. Boundary noted in §18.4.
3. **i18n gate** — if a distinct “device not ready” phase string is added it
   must land in all shipped locales; the default plan reuses existing failure
   copy and needs no new strings (see §17 note).
4. **Snapshot bundle size** — suite grows by the new test class; the tally
   baseline is 360 (I-C1-B). Judge by `Executed N tests` lines.
5. **MeshKit** — unchanged; local macOS-27 write-protection skips stay
   CI-authoritative.
6. **pbxproj** — strictly the four-insertion protocol, `plutil -lint` after.
7. **Gates** — five repo gates + i18n script rerun; brand word count uses
   pinned literal, do not re-pin silently.

## 15. Compatibility matrix

Legend: E = Embedded at 31ed6e5 (normative), A = Android (reference,
untracked WIP), I = iOS today, T = iOS target (Phase B).

| # | Checkpoint | E | A | I today | T (target) | Delta |
|---|---|---|---|---|---|---|
| 1 | URI scheme | exact `popopx` (pairing.c:392) | byte-prefix (OfferContract:306+) | lowercased compare (Wire:354) | byte-exact | I loose → T strict |
| 2 | URI host | literal `pair` | same | `device-pair`+`pair` | v0.3: `pair`; legacy funnel keeps both | split by layer |
| 3 | version | literal `v=1` | same | `v=="1"` query | literal | — |
| 4 | data parameter | literal `d=` | same | absent (reject) | literal | I incompatible |
| 5 | parameter ordering | impossible to vary | same | key whitelist | alphabet-level | — |
| 6 | duplicate params | `ERR_ARG` | same | explicit reject | `ERR_ARG` | — |
| 7 | unknown params | `ERR_ARG` | same | reject | `ERR_ARG` | — |
| 8 | percent encoding | never decoded | never | decoded (:367–368) | never | I loose → T strict |
| 9 | `+` handling | `ERR_ARG` | same | fails later | `ERR_ARG` | — |
| 10 | Base64URL alphabet | `A-Za-z0-9-_` (:21) | same byte map | tolerant decode for pk only | strict byte map | I loose → T strict |
| 11 | padding | `=` rejected; mod4=1 `ERR_ARG` (:81) | same | n/a | same | — |
| 12 | decoded length | need>121 `-5` before alphabet; ≠121 `-12` (:396) | same | n/a | same order | — |
| 13 | magic | `0xB8` checked before fields | same | n/a | same | — |
| 14 | body layout | 1/32/16/8 LE (:133–138) | same | n/a | same | — |
| 15 | signature layout | 64 B @57 (verify :349) | same | n/a | same | — |
| 16 | signed preimage | label32 ‖ 89 B (:13,:140) | same (PecsPairing.kt:56 `popopxPecsPairSignedMessage`) | same preimage only for grant binding (Wire:339 region, tests:364) | same, reused | — |
| 17 | expiration | strict `>`; 0 = none; now=0 disables (pairing.c:353, tests:138–154) | same | n/a | same | — |
| 18 | Ed25519 verification | C core verify | ed25519Verify (crypto module) | absent for offers | C core `popopx_ed25519_verify` | I gap |
| 19 | identity eligibility | C core, before verify (:345) | same order (:251) | shared-core gate for legacy pk/stores only (Wire:437) | shared core, before verify | I gap bridged by existing shim |
| 20 | error mapping | rc {0,−1,−5,−7,−12} | 15-case taxonomy + rc (Contract:31–38) | nil → single `offerInvalid` | taxonomy + rc preserved | I coarse → T layered |
| 21 | BLE transport | 0004 Read, URI text, no terminator, per-connection, may be empty (mobile-profile:72–78) | raw bytes, framing checks (BleClient:481–493; Contract:195–216) | reads, then trims text (BLECentral:721) | raw bytes, no trim, framing checks, CoreBluetooth whole-value | I transforms → T strict |
| 22 | production integration | firmware side | view validate :207 → sheet (Pecs.kt:462) | handleOffer → legacy parser → sheet | handleOffer → strict pipeline → factory → same sheet; legacy isolated to funnel | I wrong format → T v0.3 |

## 16. Proposed implementation architecture

```text
PopopxPECSOffer.swift
├── enum PopopxPECSOfferError: Error, Equatable
│     notReady, valueInvalid, inputTooLong,          (transport)
│     uriInvalid, unsupportedVersion, invalidParameter, duplicateParameter,
│     invalidBase64URL, payloadLengthInvalid, magicInvalid, payloadInvalid
│     signatureInvalid, publicKeyInvalid, identityNotEligible,
│     expired, coreUnavailable                     + coreRc: Int32?
├── struct PopopxPECSOffer  (peerPublicKey, nonce, notAfter, record121, binding inputs)
├── struct PopopxPECSOfferTransport.validate(_ data: Data, now: Date) throws
├── strict pipeline (internal, one entry):
│     validateTransport -> strictURI -> b64url -> record121 ->
│     preimage -> C-core eligible -> C-core verify -> expiry
├── C-core shim calls (verify; eligibility via PopopxPECSIdentityGate)
└── factory PopopxPECSPairRequest.from(validatedOffer:text:)   [BLE + funnel]
```

Order is fixed by `pairing.c`:382–399: prefix → need/length →
alphabet/decode → 121/magic → eligibility → verify → expiry. Failure at any
stage throws; no partial model exists. `PopopxPECSIdentityGate` keeps its
injection seam; the verify shim mirrors its type discipline
(`Int(rc)` switch against the imported anonymous enum; unparsable rc →
`coreUnavailable`, never success).

Legacy disposition (explicit, per brief §4.8 option “isolated legacy-only
path”): `PopopxPECSPairRequest(text:)` is renamed to a legacy-labelled
initializer and is reachable only from `PopopxPECSPairInbox` (scanner/
deep-link). The BLE 0004 path uses only the strict pipeline; a legacy string
arriving on 0004 now fails with `uriInvalid` — deliberately. The funnel tries
the strict parser first (v0.3 QR codes work from the camera), then the legacy
initializer (shipped v1.2.0 codes keep working). No code path can see both;
each has its own tests.

## 17. Exact implementation plan (Phase B, after this PASS)

1. Vendor the corpus byte-identically (`tests/interop/offer/`), record both
   digests and the d3d5c78→31ed6e5 drift note.
2. Add `PopopxPECSOffer.swift` (+ verify shim) with the §16 pipeline; unit
   tests first for transport/URI/base64/record layers; pin each negative
   vector's rc.
3. Rewire `PopopxPECSBLECentral.handleOffer`: validate transport bytes; call
   the pipeline; pin `expectedDeviceID` via derived ID; publish only the
   validated factory model; map empty→existing `.offerTimeout` copy,
   pin→`.offerMismatch`, every parser reject→`.offerInvalid` (taxonomy kept
   on the error object; no new localized strings required — alternative
   distinct `.offerNotReady` copy noted as an owner option).
4. Funnel: strict-first routing in `PopopxPECSPairInbox`; rename the legacy
   initializer; legacy tests retained and re-aimed at the isolated entry.
5. Tests: new `PopopxPECSOfferTests.swift` covering brief §5.1–§5.6 plus:
   - 44 executable vectors executed from the vendored corpus (assert count =
     44 executed, 0 failed; the 3 transport declarations asserted as
     declared-only, never counted as passes);
   - signature/identity separation: (a) identity corpus D1/G1/G3 rows
     re-verified through the shared API (sig verifies / eligible=false),
     (b) offer layer with a D1/G1/G3 peer_pub and arbitrary signature bytes
     rejects with `identityNotEligible` — never `signatureInvalid` — proving
     the contract's eligibility-before-signature order and that adoption
     never rests on signature failure; a torsion-key offer signature cannot
     be minted without the torsion private scalar (by design; no corpus
     vector exists);
   - expiry boundary triple (2000/1500/2001, now=0, Int64.max saturation);
   - transport suite separate from parser suite, incl. NUL, empty, 289 B,
     invalid UTF-8, and “no trimming”.
6. Run the full matrix: build-for-testing + test-without-building (bundle),
   device build, identity 22/22 + 14 tests, PECS class, MeshKit, five gates
   + i18n script; log real commands and rc; hardware stays
   `HARDWARE_INTEROP = NOT_RUN`.
7. Write `ROUND_I_C2_B_IOS_OFFER_COMPATIBILITY_IMPLEMENTATION.md` (24
   mandated sections). No commit, no push.

## 18. Remaining ambiguities (with rulings and evidence)

1. **Base64URL pad-bit aliases.** `b64url_decode` ignores non-zero trailing
   bits of the final quantum (`pairing.c`:104–126 tail switch) — as RFC 4648 §3.5
   permits. Published docs define alphabet + no padding and are silent on
   pad bits; official tests and the 47-vector corpus contain no such case.
   Ruling: the pinned code is the authority (the contract doc itself says the
   code wins); iOS mirrors it exactly — no stricter, no looser. Security
   impact nil: the decoded bytes are identical and still face magic +
   eligibility + signature + expiry. A stricter iOS-only rejection would
   create cross-platform divergence the brief did not ask for. If the owner
   prefers canonical-only, it is a one-line check in one place, behind an
   explicit ruling.
2. **Corpus commit-pin drift** (d3d5c78 vs HEAD 31ed6e5) — metadata only;
   44/44 execution green at HEAD build; regeneration would mutate the
   read-only Embedded worktree and is forbidden. iOS pins file digests.
3. **Untracked provenance** — the contract doc, audit and vector package have
   never been committed anywhere. This audit treats them as reference; all
   normative claims above cite committed tag files. Disclosed here so no
   later round mistakes them for published artefacts.
4. **Derived device ID for binary offers** — v0.3 offers carry no ID string;
   iOS derives `POPX-…` from SHA-256(peer_pub) (existing derivation). If a
   legacy-era record declared an ID that was not derived, reconnect pinning
   would refuse with `.offerMismatch` (fail-closed, no protocol change).
   Firmware provisioning defines the ID as derived, so risk is nominal.
5. **`device-pair` host** — valid only for the legacy phone-side codes; the
   v0.3 Offer URI only ever uses `pair`. The isolation plan keeps this
   distinction visible in code and tests.

None of these touches the six blocking questions (URI rules, payload layout,
preimage, signature authority, eligibility authority, production chain) — all
six are fully determined by the pinned sources.

## 19. Phase B readiness decision

```text
IOS_I_C2_AUDIT_PASS
```

- Contract source: published tag `round-i-b1-identity-eligibility`
  (31ed6e5), committed files named in §2.1; every §2.4 row verified; no
  doc-vs-code conflict.
- Corpus re-found and executed: 47 = 8/39, 44 executable (44/44 pass),
  3 transport declarations (declared, not executed).
- Shared C core exports both authorities (`popopx_ed25519_verify`,
  `popopx_ed25519_public_key_eligible`); no interface gap.
- Production entry and full call chain mapped (§4, §11); no bypass entry
  exists beyond the two funnels named.
- Phase B may proceed under §17, honouring: no push/commit, no protocol
  changes, no legacy mixing on the BLE transport, identity corpus and
  eligibility untouched, hardware `NOT_RUN`.
