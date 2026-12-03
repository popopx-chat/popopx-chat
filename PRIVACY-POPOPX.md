# POPOPX Chat — the record behind the policy

> This file is the companion to **[PRIVACY.md](./PRIVACY.md)**, which is **POPOPX's own policy** for this
> application and the relays it presets. It is no longer a mirror of upstream's text: until 2026-11 the
> policy file here was SimpleX Chat Ltd's, kept unmodified because this fork had no servers of its own to
> describe. That premise is gone, so the policy was written for the reality and this file records who
> operates what, which texts remain upstream's, and the measurement each claim rests on. Upstream's own
> policy continues to exist in upstream's repository, for the servers upstream operates.

## Who operates what

**POPOPX** — the distributor of this fork — operates the entire cluster the app presets. Security
contact: **security@popopx.chat**; privacy contact: **chat@popopx.chat**.

Hostnames and ports are deployment details: they are visible to a client that dials the cluster, but they
are not published as an inventory in this repository. The operator statement does not depend on them —
each row below says what the component is and where in the source its preset lives.

| Component | Operator | Evidence |
|---|---|---|
| SMP queue relays (eight hosts) | POPOPX | `src/Popopx/Chat/Operators/Presets.hs:69-76` |
| Chat relay (one host) | POPOPX | `Presets.hs:105,115` |
| File relays (three hosts) | POPOPX | `Presets.hs:91-93` |
| Notification relays (three hosts) | POPOPX | `src/Popopx/Chat/Library/Commands.hs:164-169` |
| STUN endpoint (one host) | POPOPX | `apps/ios/Shared/Views/Call/WebRTCClient.swift:93` |
| TURN relay (one host) | POPOPX | the host is a build-time constant (`apps/ios/Shared/Views/Call/WebRTCClient.swift:98`); the credentials are injected at build time from `apps/ios/Local.xcconfig`, which this repository ignores, so **no credential is shipped here** and a build without that file resolves to STUN only (`WebRTCClient.swift:113-130`) — the ICE parser has always accepted `turn:`/`turns:` (`Shared/Views/Call/WebRTC.swift:469-487`) |
| Apple App Store, APNs, StoreKit 2 | Apple | platform services, outside this fork's control |
| Google Play | Google | distribution only — Android has no Firebase/FCM in the message path |

The operator entry the app shows on the consent screen is POPOPX's own, written in `Presets.hs:17-29`:
`tradeName = "POPOPX Chat"`, `legalName = Just "POPOPX"`, `serverDomains = ["example.invalid"]`,
`conditionsAcceptance = CARequired Nothing`, `enabled = True`. Upstream's and third-party relays are not
presets of this build: `grep simplex.im Presets.hs` and `grep simplexonflux.com Presets.hs` both return
nothing. The Flux operator, which was a second preset upstream, is **not** an operator here — it is not
offered, not described, not linked, and no traffic goes to it; its host-and-key pairs were removed from
the source with the other non-POPOPX servers, which is a deliberate break with previously issued short
links rather than an oversight.

What that costs, stated once and plainly: because a relay address is part of an SMP connection, a POPOPX
relay learns the metadata described in [PRIVACY.md §2](./PRIVACY.md) — the dialing IP unless you route
elsewhere, queue identifiers, polling times, message sizes. It never learns plaintext, a profile, or a
contact graph.

## Infrastructure measurements

Re-measurable with the commands in the right-hand column; recorded 2026-11-25 and **re-measured the same
day** after the site's redirect rules were added (the earlier reading of this row said the policy paths
answered `404`; that is superseded below, and the `404`s that remain are the ones that still hold).

| Claim | Measurement |
|---|---|
| `popopx.chat` and the three portal hosts resolve | `dig +short A popopx.chat node.popopx.chat mp.popopx.chat bot.popopx.chat` → `43.129.40.33` for all four |
| The sites answer | `curl -o /dev/null -w '%{http_code}'` → `200` at each site root; `https://node.popopx.chat/badge` → `200` |
| Policy pages are **redirects into this repository**, not site content | `curl -s -o /dev/null --noproxy '*' -w '%{http_code} -> %{redirect_url}' https://popopx.chat<path>` measured 2026-11-25: `/privacy`, `/privacy/`, `/security`, `/security/` → **301 → `https://github.com/popopx-chat/popopx-chat/blob/master/PRIVACY.md`**; `/terms`, `/terms/` → **301 → `https://github.com/`** (the GitHub front page — no terms text is served anywhere, so the license is this repository's `LICENSE`); `/node`, `/docs/simplex.html`, `/docs/upstream-disclaimer.html`, `/docs`, `/.well-known/security.txt` → **404**. The policies are the files in this repository |
| No mail is accepted for the domain | `dig +short MX popopx.chat` → empty, while the domain resolves and the site answers `200` |
| "Dual-stack" means public host + onion, not IPv6 | the `.onion` half of each preset address is the second channel (`Presets.hs:69-76,91-93,115`, `Commands.hs:164-169`); relay hostnames and A records are deployment details and are not published |

The earlier version of this file recorded relay-host DNS readings and a superseded site address, and
marked the `/security/` and `/docs/…` pages `200`. Those readings are withdrawn with the hostname
inventory; the rows above are the measurements that remain, and the policy-page redirects they cite
were re-measured on 2026-11-25.

## Reporting: what exists and what does not

A security report has to reach an operator confidentially. The disclosure process is written down in
[SECURITY.md](./SECURITY.md): supported versions, the private channel, what a report should contain,
and the 48-hour acknowledgement / 7-day assessment targets. Two pieces of infrastructure behind it are
still being stood up, and this file says so rather than implying otherwise:

- **No MX record** is published for `popopx.chat` (re-measured empty on 2026-12-01), so delivery to
  **security@popopx.chat** is unverified — mail may never arrive, with no bounce to tell the sender.
  If no acknowledgement arrives within 48 hours, assume the message was lost and retry.
- **No OpenPGP key** is published yet, so a report travels unencrypted unless the reporter brings a key
  from elsewhere; SECURITY.md explains how to ask for an encrypted channel before sending details.
- **`security.txt` is not deployed**: `popopx.chat/.well-known/security.txt` answered `404` when
  re-measured on 2026-12-01. A ready-to-publish RFC 9116 template lives in
  [`docs/security.txt`](./docs/security.txt); it goes live with the site, not with this file.

Closing the gap is **a working mail route, a published key and a deployed `security.txt`** — three
pieces of infrastructure, not more wording. Until then: send to security@popopx.chat, and if nothing
comes back and the matter is not a vulnerability, the
[issue tracker](https://github.com/popopx-chat/popopx-chat/issues) is the fallback.
`chat@simplex.chat`, which upstream's texts name, must never be presented as this fork's contact: it
reaches SimpleX Chat Ltd, a company that does not distribute these builds.

## What remains upstream's

- **The protocol, the cryptography and the core implementation** are SimpleX Chat's design. The
  assessments of them are upstream's process, and should be read as that rather than as a POPOPX claim
  about these builds: an implementation security assessment of the cryptography and networking by
  Trail of Bits in October 2022, and a cryptographic review of the protocols by Trail of Bits in July
  2024.
- **Attribution** is recorded in [NOTICE](./NOTICE), and the fork's relationship to upstream — what was
  renamed, what was rebuilt, what licence terms apply to whose artwork — is recorded in
  [FORK.md](./FORK.md). Neither is a privacy document; both are where a claim about provenance is checked.
- **Upstream's privacy policy** continues to describe upstream's services and is published there. It is
  not mirrored in this repository, and this fork's app does not use upstream's relays, so mirroring it
  would be describing a service nobody here operates.

## Telemetry

The iOS and Android builds bundle no analytics or crash-reporting SDK — no Firebase, Sentry, Segment or
equivalent appears in the app dependency manifests (`apps/ios/POPOPX.xcodeproj/project.pbxproj:3241-3297`
is the complete remote-package list) — and no push service is used **for message delivery**: on Android
there is no FCM in the path at all (`apps/multiplatform/spec/services/notifications.md:27`), and on iOS a
push only wakes the app to fetch, carrying encrypted metadata that is decrypted on the device
(`apps/ios/POPOPX NSE/NotificationService.swift:381-386,414-430`). If a future release adds either, it
belongs in [PRIVACY.md](./PRIVACY.md) before it ships, not after.

## What this fork holds

No user database, no directory, no contact graph, no analytics store, no update server, no link-unfurling
proxy, no push gateway of its own beyond the notification relays above — the badge, calculator,
broadcast-bot and directory services that once lived in this repository were deleted, not hidden. What
this fork *does* run is the relay cluster in the table at the top: queue storage, file storage and
notification delivery, all holding ciphertext and the metadata that ciphertext movement unavoidably
creates.

If POPOPX later operates a proxy, a distribution endpoint or any other service that receives a user
identifier, each one needs a section here describing what it stores and for how long — before it is
enabled in the app.

## Age rating

The App Store listing for this app carries a **16+** age rating, set in App Store Connect and mirrored
in [PRIVACY.md](./PRIVACY.md) section 13. No other age figure appears in either document.
