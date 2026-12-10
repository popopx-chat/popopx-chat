# ROUND: the post-open ErrorNotADatabase ghost — close-before-delete and a runtime self-heal (macOS)

Date: 2026-12-10 · Branch: `feat/macos-client` · Baseline: `b0c79619b` · Commit: `0eef26022` (pushed)

## 1. What the user reported

Clicking any chat in the row list (e.g. QA-Droid) popped

```
error store: error store dBException SQLite3 returned ErrorNotADatabase
while attempting to perform step: file is not a database
```

The chat list itself kept rendering (the main database opened fine), and the popup
reappeared on every row click.

## 2. Incident anatomy (measured)

### 2.1 The ghost store

- PID 75073 (started 16:12:49) held the only copy of the database pair as **unlinked
  inodes**: fd 146u (`popopx_v1_chat.db`, 1,409,024 B) and fd 147u
  (`popopx_v1_agent.db`, 479,232 B). The on-disk paths under `~/.local/share/popopx/`
  did not exist; `find` by inode (90037492 / 90038597) proved no other links, backups,
  `.corrupt.bak` or `.exported` copies anywhere on the volume.
- The live connection kept serving reads from the unlinked file — that is why the chat
  list and history still rendered — while the next `sqlite3_step` that needed the
  header/state failed with `ErrorNotADatabase`. The `UseKey` path is excluded: this was
  the app-managed keychain mode.

### 2.2 The 17:03 deletion signature

- `popopx_v1_assets/wallpapers` + `popopx_v1_files` were recreated at 17:03; the
  `remote_hosts` dir followed the same class of recreation.
- `settings.properties` was rewritten at 17:04:07 with `NewDatabaseInitialized=false`,
  `StoreDBPassphrase=true`, `InitialRandomDBPassphrase=true`, and the
  `encryptedDBPassphrase` / `initializationVectorDBPassphrase` **values nulled** — the
  exact side-effect list of `deleteChatDatabaseFilesAndState()` (it ends with
  `ksDatabasePassword.remove()`).
- No close ever happened (the fds persisted to the end), so the deleter was a flow that
  deletes without closing. `deleteChatAsync` / the duress wipe / `LocalAuthView` all
  close first and are excluded; the migration family
  (`chatInitControllerRemovingDatabases` and `cleanUpOnBack`) unlinked the pair without
  closing. Which of the two fired at 17:03 is **inferred, not proven** — no app log
  survives from the window, and the ghost state itself is what the user later clicked
  on. This deviation is named rather than hidden.

### 2.3 Why the existing open-time heal did not fire

`openDatabases` already heals `ErrorNotADatabase` **at open time** (rename aside →
fresh key → retry). But the pair here was opened successfully at 16:12 and corrupted
**while the store was live**; no open ran again, so no open-time heal could see it.

### 2.4 Rescue attempt (failed, recorded as a deviation)

Every channel to reach the dying process was tried and blocked: lldb same-user and
root `attach failed: lost connection` (adhoc app without `get-task-allow`; DevToolsSecurity
enabled and reverted), `jcmd` attach impossible (the VM never started an AttachListener;
control: jcmd works on the gradle daemon), no `.java_pid` socket, no APFS snapshots,
no passwordless sudo. The user authorized **core dump then restart**
(`kern.corefile=/private/tmp/roundD-core/core.%P` + `kill -ABRT`); macOS 27.0.1
**produced no core file** even with the sysctl set — `NO-CORE-FILE` — and the process
died, taking the DB key with it. The inode contents are unrecoverable.

Recovery route: the phone still holds the account and history; a three-step gate
replay on the Mac rebuilds the pair and re-imports roster/history by design. Wallet /
badges / signing key survive outside the pair (Keychain + ledger/vault files; the
signing key is re-mintable — proven by the 12:59 crash-log lines).

## 3. What changed (`0eef26022`, 9 files, +200)

### 3.1 Close before delete — the mechanism is gone

- New `internal fun closeLiveStoreBeforeDeletion(getCtrl, close)` in `Core.kt` (platform
  package, collaborators injectable so the ordering is unit-testable without FFI). It is
  best effort by design: a close failure never aborts the deletion the caller asked for.
- `deleteChatDatabaseFilesAndState()` (`DatabaseView.kt:556`) and
  `chatInitControllerRemovingDatabases()` (`Core.kt`) now close the live store **first**.
  Callers that already closed (duress wipe, `LocalAuthView`, `deleteChatAsync` after the
  core `deleteStorage`) make the second close a **no-op on the core side** — verified in
  the vendored store library: `closeDBStore` on a closed store is
  `ifM (readTVarIO dbClosed) (putStrLn "closeDBStore: already closed") ...`.

### 3.2 Runtime self-heal — any residual post-open NOTADB

New `PopopxDatabaseSelfHeal` (platform package), wired into the single dialog funnel
`AlertManager.showAlertMsg(title, text)` — every call site that ever surfaced this raw
text is covered:

- predicate: `ErrorNotADatabase` or the bare sqlite marker `file is not a database`;
- gates: desktop only, sqlite backend only, app-managed keychain mode only
  (`storeDBPassphrase`), a second failure in the same process shows the raw error
  instead of looping, and a typed-passphrase mode is never healed (a wrong passphrase is
  not a corrupt file);
- recovery: close live store → `setChatCtrl(null)` →
  `DatabaseUtils.backupUnreadableDatabases` (rename `.corrupt.bak`, **never delete**;
  no files in the ghost case is fine — the open-time key plan mints fresh) →
  `initChatController()` → localized notice (`database_rebuilt_after_error`); a heal that
  leaves no usable controller shows the raw failure, never a false success.

### 3.3 Strings

One new key `database_rebuilt_after_error` in `base` + `ar` + `ko` + `pt-rBR` (the
i18n gate enforces exactly those three locales against base; the rest fall back).

## 4. Tests

New `PopopxDatabaseSelfHealTest` (desktopTest, 7 tests): the exact field failure string
is recognised; the bare sqlite marker is recognised; negative controls
(`ErrorNotAnError` prepare failure, `database is locked`, `database disk image is
malformed`, empty, null); the four gates; close-before-delete ordering; missing `null`
and sentinel `-1` controllers skip the close; a throwing close never aborts the deletion.

## 5. Verification (final tree)

- `:common:desktopTest` — **1268 tests, 0 failures, 5 skipped** (baseline 1261/0/5;
  +7). The re-run after the last edit re-compiled (`5 executed`), so the run certifies
  the committed bytes.
- `:desktop:jvmTest` — **210 tests, 0 failures, 1 skipped** (= baseline).
- Five gates — **5/5** (brand 1336; no-prod-servers 57 literals / 0 leaked; smp-links
  OK; preset-domain 13 hosts / example.invalid; i18n OK with the new key).
- Placeholder blob `552dece9ead249fddd9c5bbf7e0c50c2d2cdb627` = HEAD before and after
  the injected rebuild.
- Injected rebuild (`with-prod-overrides.sh … :desktop:createDistributable`):
  **BUILD SUCCESSFUL in 17s**; markers in `Contents/app/resources/libapp-lib.dylib`:
  smp `injected=1 length=774`, xftp `injected=1 length=300`; the shipped
  `common-desktop-*.jar` contains the new class; `codesign --verify` OK.
- Safe restart: old PID 75073 was already dead (core-dump attempt); new PID **31380**
  from the rebuilt bundle; boot minted a fresh keychain key
  (`EncryptedDBPassphrase` present again, `InitialRandomDBPassphrase=true`,
  `NewDatabaseInitialized=true`), created the fresh pair
  (`popopx_v1_chat.db` 1,388,544 B / `popopx_v1_agent.db` 479,232 B @17:57), and landed
  on the three-step gate at the account step — no NOTADB popup. Settings preserved
  (`grep -o | wc -l`: 4×`:443`, 0×`:5349`, 0×`:3478`); no new POPOPX crash reports.
- master/stable `7e8ce3726` and tag `v1.2.0` `36b3a2ee7` untouched.

## 6. Deviations / notes

- **Data loss is real**: the 16:12 pair (and its key) could not be rescued; the core
  dump produced no file on macOS 27. The user must re-pair the phone (scan → choose
  account → Use-from-desktop QR → replay) to repopulate chats. The final acceptance
  click (row click without a popup) can only be exercised after that re-pair.
- The exact 17:03 deletion flow inside the migration family is inferred from the
  side-effect signature; no log survives. Both members now close first regardless.
- `ErrorNotADatabase` dialogs that bypass `showAlertMsg` (a custom composable with the
  raw text) would not be intercepted; every raw-text dialog site found in the tree goes
  through the funnel.
- The new key lives in 4 locales by the gate's rule; other locales fall back to base.
