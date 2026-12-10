# Round: the desktop wallet and gift cards become a 100% read-only phone mirror (macOS)

Date: 2026-12-10. Branch `feat/macos-client`. Base `f1e59ef6b`;
shipped as `ebd43a968` (16 files, +587/−118).

## Directive

「权益、算力钱包与礼品卡」 on macOS must be a pure read-only mirror: remove every desktop write
entry (mint gift card, redeem code, top-up), keep the read-only display (badge state/days, credit
balance, ledger, synced gift cards) plus ONE neutral five-locale guidance line, and make the
phone → Mac entitlement/gift sync repaint the Mac's status bar, Me page and wallet detail live
without a relaunch.

## What the desktop lost (write entries)

| Surface | Before | Now |
|---|---|---|
| Wallet page redeem panel | paste-code field + Redeem button | gone (phone-only) |
| Wallet page mint panel | monthly/annual badge cards + credit cards | gone (phone-only) |
| Wallet page right column | — | read-only gift-card mirror (title · date · state) + one guidance line |
| Badge shop (support page) | `RedeemCodeButton` on desktop | hint only, no button |
| Chat "+" panel | gift card + credits gift card cells | both cells hidden on desktop (red packet and schedule untouched — not part of this ruling) |
| Me assets card | top-up row already gated; wallet row read a snapshot | wallet row reads `credits.revision`; redeem-code row relabelled to 「Gift cards」 on desktop |
| Me space card | vouchers-available count read once per modal open | count keyed on `vault.revision` too |

The write functions (`mintBadge`, `mintCredit`, `redeemCurrentInput`, `purchase`) remain defined in
the shared entitlement file — they are the phones' code, and Android keeps the full flow. On
desktop no UI trigger reaches them: the panels sit behind `entPlanPurchaseAllowed()`
(`= !appPlatform.isDesktop`), the same named predicate the plan section already used.

## Why the balance used to look stale — and the fix

`PopopxBadgeManager.phase/record/inherited` were already Compose state, but
`PopopxCreditsManager.balance/entries` and `PopopxP2PVoucherVault.vouchers()` were plain getters,
and the entitlement page captured them via a local `remember(creditsVersion)` bumped only by local
actions — so an `ENTITLEMENT_SNAPSHOT` from the phone changed the managers without repainting the
open page.

- `PopopxCreditsManager`: new `var revision by mutableStateOf(0)` bumped in `appendEntry()` (all
  committed balance/ledger changes, including the snapshot's delta booking) and in the
  `reconcileOnLoad()` rewrite. A stale frame, a refused frame or a same-balance frame books
  nothing and does not bump — a no-op must not repaint.
- `PopopxP2PVoucherVault`: new `var revision by mutableStateOf(0)` bumped when `importInherited`
  changed rows (`changed > 0`, after the watermark write) and when `clearInherited` actually
  dropped imported rows and persisted.
- Views read the revisions: `remember(credits.revision) { credits.balance }` and
  `remember(revision) { vault.vouchers()… }`.
- `PopopxDeviceSync.applyEntitlement` now adopts badge + credits inside one
  `withContext(Dispatchers.Main)` block, in acceptance order (badge gates credits);
  `applyGiftCards` became `suspend` and imports the vault under `Dispatchers.Main`. The three
  arrival paths covered by the existing gate are unchanged: phase-two held replay on session
  connect, live 1.5 s mirror-diff frames, and post-reconnect catch-up.

## Copy (5 locales, moko-resources)

New keys `ent_mobile_only_guidance`, `ent_giftcards_empty`, `ent_giftcards_state_{unused,
redeemed,consumed}` in base/zh-rCN/ar/ko/pt-rBR. Placeholder-free, link-free, no trial wording.
zh-rCN: 「算力点充值、礼品卡铸造与兑换码核销请在 iOS 或 Android 手机端操作。」 The gift-card
mirror rows reuse the existing `gift_credit_card_title_format` / `gift_voucher_title_format`.

## Tests

- `:common:desktopTest` **1242 / 0 / 0 / 5** (= baseline 1236 + 6 new:
  `theWalletWritePanelsAreMobileOnly`, `theWalletAndLedgerAreObservableState`,
  `theChatPlusPanelHidesGiftCardsOnDesktop`, `theProfileCentreKeepsTheMirrorReadOnly`,
  `onlyAFrameThatMovesTheBalanceBumpsTheObservableRevision`,
  `onlyAFrameThatChangesRowsBumpsTheObservableRevision`; `badgeShopOnDesktopIsRedeemOnly` →
  `badgeShopOnDesktopIsHintOnly` flipped its `RedeemCodeButton` assertion).
- `:desktop:jvmTest` **195 / 0 / 0 / 3** (= baseline 192 + 3 in the new
  `DesktopEntitlementSnapshotSeamTest`: the phone JSON is decoded by the real
  `parseInheritedEntitlement`, adopted badge→credits over an isolated in-memory store, asserts
  balance/badge days move on a newer frame, a stale frame repaints nothing, and the source keeps
  the Main-thread adoption order; plus a gift-side Main-thread tripwire).
- Forced full recompile of both modules: 166 warnings, all pre-existing in the toolchain
  (expect/actual Beta, clipboard deprecations, serializer class use); **zero warning lines in
  this round's changed files** — the only hit under `PopopxMeView.kt` is the pre-existing
  `LocalClipboardManager` deprecation in `MeIdentityCard` (HEAD has the same import and call).

## Gates

- Five CI gates 5/5: brand clean (1336 references, all excluded), no prod servers (57 literals,
  0 leaked), no bare `example.invalid` (proper subdomains only), preset-domain invariant
  (13 offered hosts, all `example.invalid`, outside=[]), i18n complete.
- Keychain regression gate: `mdat` of `popopx.commerce.wallet` = `20261210043332Z` and
  `popopx.commerce.signing-key` = `20261210043333Z`, **byte-identical before and after** the
  suite run — the suites stayed inside the in-memory stores.

## Rebuild and safe restart

- Commit `ebd43a968` at 13:58:09 +0800; rebuilt with the local git-ignored
  `preset-nodes.env` via `scripts/macos/with-prod-overrides.sh … :desktop:createDistributable`
  (BUILD SUCCESSFUL in 18s, incremental after the forced full recompile).
- Bundle `apps/multiplatform/release/main/app/POPOPX.app`: `libapp-lib.dylib` 13:58:40,
  `desktop-jvm-1.2.0-*.jar` 13:58:38 — both after the commit. Injected markers read from the
  shipped dylib: `smp_injected=1 length=774`, `xftp_injected=1 length=300`.
- Packaged-jar bytecode probe: `PopopxDeviceSync$applyEntitlement$accepted$1` calls
  `inheritEntitlement` then `reconcileInheritedBalance`; `PopopxDeviceSync$applyGiftCards$changed$1`
  calls `importInherited` — the shipped desktop jar carries this round's adoption code;
  `common-desktop-1.2.0-*.jar` carries `ent_mobile_only_guidance`.
- Placeholder restore: `PopopxPresetNodesData.generated.c` blob `552dece9` = HEAD blob
  `552dece9`; `git status` shows only untracked `docs/reports/`.
- PID replacement: old instance 60305 (started 13:35:55, pre-rebuild) killed by exact PID;
  relaunched, new PID 72943 (14:00:52), alive and stable.
- Crash log: the only line the new instance wrote is the informational
  `main: relaunch re-locks the phone session; the gate opens at the account step`; no stack
  trace after 14:00:52 (the trace in the log predates 13:37 and belongs to the old instance).
- `~/.config/popopx/settings.properties` unchanged after restart: 4×`:443`, 0×`:5349`,
  0×`:3478` (`grep -o | wc -l`).
- Remaining manual check (user): relink the phone through the gate, then change balance / badge
  days on the phone and watch the desktop status bar, Me page and wallet repaint without a
  relaunch; desktop write entries must be absent (no mint panel, no redeem field, hint-only
  badge shop, gift-card mirror + one guidance line).
