# Round: ErrorCan'tOpen cold-start retry (iOS)

Date: 2026-12-11. Worktree `~/popopx-chat/popopx-chat-ios`, branch `feat/ios-dev`.
Baseline `8a8b2a923` → pushed tip `44a332f31` (3 files, +167/−1).
Frozen refs re-verified after push: `master`/`stable` `7e8ce3726`, tag `v1.2.0` `36b3a2ee7`.

## Field report

After an over-install, tapping an old system notification for a cold start occasionally showed
`SQLite3 returned ErrorCan'tOpen` (`AppGroup/.../popopx_v1_chat.db: unable to open database
file`) on the full-screen database error view; force-quit + reopen always recovered.

## Root cause and fix

The store-open choke point is `chatMigrateInit` inside `initializeChat`
(`POPOPXAPI.swift`), shared by `initChatAndMigrate` (cold start / notification wake) and the
restart path. A file-level `Can'tOpen` reaches users as `DBMigrationResult.errorSQL` →
`DatabaseErrorView`'s "Database error" alert.

1. **`PopopxDatabaseOpenRetry`** (new enum next to `initializeChat`):
   - retries exactly three times at `150 / 300 / 600 ms`;
   - `isTransientOpenFailure` accepts only `.errorSQL` / `.unknown` texts naming
     `ErrorCan'tOpen` or `unable to open database file`;
   - `errorNotADatabase` (wrong passphrase) is its own case and is never retried; a text
     carrying `ErrorNotADatabase` inside an unknown envelope is rejected too;
   - `resetChatCtrl()` clears `chatMigrateInit`'s cached migration result before each retry;
   - `protectedDataAvailable` (`UIApplication.shared.isProtectedDataAvailable`) is probed on
     every retry and logged, so field logs show whether file protection was still holding the
     file;
   - `migrate` / `reset` / `protectedDataAvailable` / `sleepMs` are injectable seams.
2. **`initializeChat` wiring**: the single assignment now runs through
   `PopopxDatabaseOpenRetry.open(migrate:reset:)`; on exhaustion the real status flows into the
   unchanged `!= .ok` path, so consecutive failures still reach the existing alert.
3. **Tests** (`PopopxDatabaseOpenRetryTests`, 6 new):
   - transient failure recovers on the second attempt (attempts 2, one reset, sleeps `[150]`,
     probe consulted once);
   - three consecutive failures exhaust the budget (attempts 4, sleeps `[150, 300, 600]`) and
     keep the real error for the caller;
   - `.errorNotADatabase` never retried; non-transient `errorSQL` never retried; an identity
     error inside `.unknown` JSON never retried; a `Can'tOpen` inside `.unknown` retried.

The notification extension's own `chatMigrateInit(backgroundMode: true)` path was left
untouched — it never shows UI, and the report's alert comes from the app process.

## Verification

| check | result |
| --- | --- |
| Syntax oracle (`swiftc -parse`, POPOPXAPI.swift) | rc=0 |
| Sim BFT (dedicated sim `308E7C76`, final bytes) | `** TEST BUILD SUCCEEDED **` |
| Targeted `PopopxDatabaseOpenRetryTests` | 6 tests, 0 failures |
| Full suite (`-only-testing:"POPOPX Snapshots"`) | **683 executed, 2 skipped, 4 failures in 467.4 s** |
| Five gates | 5/5 exit 0 (brand 1243; i18n OK; domain `outside=[]`) |
| Device-SDK build (`generic/platform=iOS`, unsigned) | `** BUILD SUCCEEDED **` |
| Pre-commit purity (`git status` + `git diff`) | 2 modified + 1 new file, zero env overrides, zero server addresses, zero signing changes |

The four full-suite reds are the declared pre-existing `PopopxPresetCoreIntegrationTests`
environment failures (fixtures expect `example.invalid`, the machine env supplies the real
preset hosts) — same two test methods × two assertions as every previous baseline. 683 = 677
baseline + 6 new.

## Deviations / not verified

- **First BFT attempt failed on a Swift escaping-capture**: the `os_log` message autoclosure
  cannot capture the non-escaping `protectedDataAvailable` parameter; fixed by probing into a
  local before logging (test expectations unchanged — the probe still runs once per retry).
- **Signed device build / install / launch — completed 2026-12-11 09:46–09:52 on follow-up**:
  the phone came back online; signed build `** BUILD SUCCEEDED **`, installed
  (container `4FA90317-…`, binary 126,313,328 B @09:46:09, Team PDBA6XRBQT). Cold-start
  verification from a verified-terminated state: SIGKILL of the first launch's pid (SIGTERM was
  caught — same pid persisted and a relaunch merely foregrounded it) left zero processes, then
  `devicectl device process launch` started **new pid 41365**, alive and stable 5 s later in
  the fresh install's container; crash-log inventory still ends at 2026-12-10 12:33, so no new
  crash. A device screenshot was attempted for visual proof; with USB later attached the phone
  is visible to `idevice_id`, but screenshotr still needs a mounted developer disk image this
  Xcode does not ship — see the final verification record below.
- **Real-device reproduction of the notification-tap race not exercised** — the field scenario
  depends on file-protection timing and cannot be forced; the plain cold-start path above ran
  through `PopopxDatabaseOpenRetry` without triggering a retry (no `ErrorCan'tOpen` observed).
- Historical untracked reports were left untouched.

## Final verification record (appended 2026-12-11 ~10:00, follow-up "补跑签名装机与冷启动验证")

Device: Elliot iPhone 15 Pro `00008130-001828283698001C` (CoreDevice-paired; user later attached
USB, which `idevice_id -l` confirms).

1. **Signed device build**: `xcodebuild build … -destination 'platform=iOS,id=00008130-…' -allowProvisioningUpdates` → `** BUILD SUCCEEDED **`; product
   `…/Debug-iphoneos/POPOPX.app`, binary 126,313,328 B @09:46:09, Team `PDBA6XRBQT`.
2. **Install**: `devicectl device install app` → installed into fresh container
   `4FA90317-E9DE-4C2E-A203-BC4B76E09C5F` (install terminates the previous process, so the next
   launch is a genuine cold start).
3. **Cold launch #1**: `devicectl device process launch com.popopxchat.popopx` → "Launched
   application…", pid 41364 alive, stable across a 4 s re-check.
4. **Cold launch #2, terminated-state proof**: `devicectl device process terminate --pid 41364`
   (SIGTERM) did **not** kill the app — the same pid persisted and a following `launch` merely
   foregrounded it. Re-run with `--kill` (SIGKILL): process count dropped to 0, then `launch`
   started **new pid 41365**, alive and stable 5 s later. Lesson: any "cold start" claim on this
   app must be made after a `--kill` + zero-process check; SIGTERM alone proves nothing.
5. **Crash-log inventory**: newest `.ips` entries remain 2026-12-10 12:33 (pre-round);
   no new crash from either launch.
6. **Startup path**: both cold starts ran the full `initChatAndMigrate → initializeChat →
   PopopxDatabaseOpenRetry` chain; no retry was logged and no "Database error" surfaced —
   the normal path stays untouched, exactly the intended behavior.
7. **UI screenshot not captured (device state machine-verified only)**: after USB attach,
   `idevice_id -l` lists the phone, but `idevicescreenshot` needs the screenshotr service from
   a mounted developer disk image; this Xcode ships no `DeviceSupport/*/DeveloperDiskImage.dmg`
   (CoreDevice delivers DDIs on demand and exposes no screenshot verb). The app's process-level
   evidence above stands; visual confirmation of the main screen is left to the user.

No code changed during the follow-up; pushed tip stays `44a332f31` and `git status` shows only
untracked historical reports.
