# ROUND I-C4 — iOS on-device auto-reply & MNN memory gate

- Date: 2026-12-08
- Branch: `feat/ios-dev` (worktree `popopx-chat-ios`), base HEAD `01687bb2a`
- Status: implementation complete, on-device crash fix verified; **not committed / not pushed — awaiting explicit release**
- Red lines observed: `master`/`stable` = `7e8ce3726`, tag `v1.2.0` = `36b3a2e` untouched; the three historical untracked reports untouched; no credentials printed.

## 1. Delivered

### 1.1 Three-tier hybrid auto-reply (new `PopopxAutoReply.swift`, 840 lines)

- **Tier 1 — draft only (default ON).** `PopopxAutoReplySettings.Mode = .draft` is the launch
  default; an incoming direct message on a non-whitelisted conversation produces a suggestion card
  in that conversation's whisper bar, and nothing is sent without a tap.
- **Tier 2 — whitelist auto-send.** Auto-send exists only through the per-contact whitelist
  (there is deliberately no `.autoSend` override case: a per-chat switch cannot smuggle a contact
  past the whitelist). Auto-sent text carries the `[本机助理·自动应答]` marker.
- **Tier 3 — hard downgrade to draft.** `PopopxAutoReplyPolicy.decide` is a pure function; a
  would-be auto-send becomes a draft when (a) `PopopxAutoReplyRisk.classify` hits the risk ladder
  (credentials / money / …), (b) quiet hours are on (default 22:00–08:00, wrap-around), or (c) the
  per-conversation `PopopxAutoReplyLoopLedger` has tripped (persisted timestamps — a relaunch
  cannot hand a looping peer a fresh budget).
- **Loop breaker & marker.** Incoming text containing the marker is never answered by another
  assistant; the persisted loop ledger caps auto-sends at 3 per conversation per 30-minute window
  (`PopopxAutoReplyLoopLedger.window = 30 min`, `limit = 3`).
- **Composition.** Every sentence is composed by the local inference ladder (`PopopxLocalAIFreeChat`
  → `PopopxLocalAIRouter`), which never touches the network. Roles (professional / friend /
  support), custom prompt, and norms live in one JSON settings blob with field-by-field decode
  fallback.
- **Mount point.** `POPOPXAPI.processReceivedMsg` calls
  `PopopxAutoReplyCoordinator.shared.observeIncoming` for incoming direct text only — sent echoes
  and group traffic never reach the coordinator; the coordinator re-checks every gate.

### 1.2 Whisper-bar / chat UI (`PopopxInputBar.swift`)

- Suggestion card per conversation (`PopopxAutoReplyCardView`), scoped by contact id — a draft
  produced for one chat is never drawn under another conversation.
- Manual send taps of an auto draft run the same membership `.sendMessage` gate as the composer;
  a refusal restores the suggestion because the card is the only place the text lives.
- Per-chat override picker (`PopopxAutoReplyChatOverridePicker`) inside the assistant sheet.
- Assistant free-chat silence now explains itself: when the local ladder returns nothing because
  the MNN tier refused a model load, the footnote shows `PopopxMNNEngine.memoryRefusalReason()`.

### 1.3 Entries

- 设置 → 端侧 AI 引擎 → 自动应答 (`PopopxSettingsViews.swift`, engines view card
  `autoReplyCard`).
- Discover assistant shortcut; the official shelf rows now carry a busy state and eat double-taps
  (`PopopxDiscoverView.swift`: one connect flow at a time, row disabled while a handoff is
  pending).

### 1.4 Localization

37 new keys × 20 locales (ar, bg, cs, de, es, fi, fr, hu, it, ja, ko, nl, pl, pt-BR, ru, th, tr,
uk, zh-Hans, zh-Hant) + 1 memory-gate key × 20 locales. `check-i18n-complete.py` green.

### 1.5 The send-arrow crash fix — MNN memory gate

**Symptom (user):** @助理 → sheet → type → tap send arrow → app exits abnormally.

**Root cause, measured on the device (iPhone 15 Pro, iPhone16,1, iOS 27.2).** No `.ips` exists —
the kill is jetsam (per-process memory limit), which reports as signal 9 and leaves no crash
report. Reproduced with a temporary in-app self-test harness (launch env `POPOPX_MNN_SELFTEST=1`):

```
begin  installed=qwen3-4b-4bit:2463961383 avail=3,460,495,496
step=mnn-load avail=3,453,384,792
tick=1 avail=2,440,983,536
tick=2 avail=1,222,389,616
App terminated due to signal 9.
```

Apple Intelligence is unavailable on this device ("This device does not support Apple
Intelligence."), so MNN was the only responder; loading the installed Qwen3 4B (2.46 GB weights)
collapses the gauge below the per-process limit within ~4 s and jetsam kills the app.

**Fix.** `PopopxMNNMemoryGate` (pure, unit-pinned): a load is admitted only when
`os_proc_available_memory ≥ weights × 1.6 + 256 MiB` (4B requires ≈4.21 GB > 3.46 GB available →
refuse; 1.7B requires ≈2.07 GB → admit). Wired:

- `PopopxMNNEngine.state()` — engines page shows the honest refusal reason instead of “ready”;
- `PopopxMNNEngine.complete()` — refuses the **load**, not the turn (an already-resident model can
  still answer with small KV growth);
- `memoryRefusalReason()` — consumed by the whisper bar / assistant sheet footnote
  (1 localized key × 20 locales);
- same gate protects auto-reply composition and the Discover assistant (both ride the router).

**Verification on device after the fix** (same harness, then removed):

```
tier=mnn_on_device ready=0 reason=Not enough free memory for Qwen3 4B · 4-bit:
  about 3.92 GB needed, about 3.22 GB available. Install the smaller model.
done secs=0.0 avail=3,453,384,792 answer=<nil>      (no signal 9; process alive)
```

(3.92 GB / 3.22 GB is the binary-unit rendering of 4,210,773,669 B required vs 3,460,806,792 B
available.) The final package was rebuilt without the harness, then installed and launched on the
device (`devicectl … install app` ok, launch ok).

## 2. Tests

- Build-for-testing on sim `F6B0E8CE` (MNN Mirror QA): `** TEST BUILD SUCCEEDED **`.
- Unit suite (POPOPX Snapshots): **Executed 512 tests, with 0 failures (0 unexpected) in
  451.170 s** — count identity = earlier same-tree baseline 506 + `PopopxMNNMemoryGateTests` (+6).
- New-test coverage: gate arithmetic (formula / 4B refused at the measured gauge / 1.7B admitted /
  boundary inclusive / negative clamp / refusal string names model and is nil when safe); the
  auto-reply round's policy, risk ladder, loop breaker, quiet hours, marker, and override tests
  ride the same suite.

### Suite rerun

The first timed run was stopped by its 15-minute cap while `SnapshotTests.testPreviews` (the
224-render snapshot pass) was still executing — not a product defect. Isolated probe on the same
sim: `testPreviews` **passed (428.3 s)**; the rerun then completed **512/0/0 in 451.2 s**
(`testPreviews` 425.6 s of it; the other ~505 tests run in ~10 s). No code change was made between
the two runs.

## 3. Compliance gates (from repo root)

`check-smp-links.sh` 0 · `check-brand-clean.sh` 0 · `check-i18n-complete.py` 0 ·
`check-no-prod-servers.sh` 0 · `preset-domain-invariant.py HEAD` 0 → **5/5 rc=0**.

## 4. Deviations / not verified

- The physical-device UI path (@助理 → sheet → send arrow) was not driven headlessly; the user's
  retest is the acceptance step. What IS device-verified is the exact string the footnote
  surfaces (tier report) and the absence of the kill.
- 1.7B admit path: unit-tested today; on-device generation with 1.7B was measured in an earlier
  round — not re-run (1.7B is not installed on the device now).
- Real incoming-message auto-reply E2E against a live contact was not run this round; the
  coordinator/policy are unit-covered.
- The first timed full-suite run was stopped by its 15-minute command cap while
  `SnapshotTests.testPreviews` was still rendering (224 scenes); the isolated probe and the clean
  rerun show the test is merely slow (~7 min), not wedged. Nothing was changed between runs.
- No commit, no push: awaiting explicit release. When released: fix/feat split, push only
  `feat/ios-dev`, never `--tags`, never force; re-verify frozen refs first.
