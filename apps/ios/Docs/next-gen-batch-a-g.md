# Next-gen iOS batch A–G — engineering notes

# 下一代 iOS A–G 批 —— 工程案头

> Scope / 范围：this file describes the eight-commit batch on branch `feat/ios-dev` that lands the
> first two stages of the AI evolution roadmap on top of the audited v1.2.0 surface. The audited
> release is frozen on `origin/stable` and `origin/master` at `7e8ce3726`; that commit, its version
> numbers and its tags are untouched by this batch.
>
> 本文件描述 `feat/ios-dev` 分支上的 8 个原子提交：在已审 v1.2.0 基线上落地 AI 演进路线前两阶段的
> 底座。受审版本冻结在 `origin/stable` 与 `origin/master` 的 `7e8ce3726`，本批未触碰该提交、其版本号
> 与 tags。
>
> Every number below is a measurement, not a memory. The section **Verification recipes / 验证配方**
> lists the command that reproduces it; re-run the commands before quoting a count.

---

## 1. Commit map / 提交清单

| Item | Commit | One line / 一句话 |
| --- | --- | --- |
| D1a | `ab4f67f57` | serial FFI command lane + async startup with a readiness barrier / FFI 命令串行车道 + 异步启动 |
| D1b | `a2a2b5ac2` | AsyncStream receive lane + migration waiter lane / AsyncStream 收道 + 迁移等待车道 |
| D2 | `4b33ad61e` | retire ten unreachable badge screens, keep live entry points / 退役十个无调用方徽章页 |
| D3 | `403316c90` | one retry rhythm, task registry, status vocabulary / 统一重试节奏、任务注册表、状态词表 |
| D4 | `2978efe0b` | one SKU mapping for both stores + a local sixth gate / 双商店 SKU 映射与第六门禁 |
| ai1 | `224b195c6` | one scheduling shell for the three AI lanes / 三条 AI 车道的一只调度壳 |
| ai2 | `a2ac8d9b3` | sealed personal memory store wired into panic wipe / 密封记忆库接入 PanicWipe |
| g | this commit | MeshVec: verify-first oracle over the frozen 605 vector rows / 冻结向量校验工具 |

---

## 2. What each item did / 各项做了什么

### D1a — serial FFI command lane

The async chat-core wrappers used to resume continuations on whichever cooperative-pool thread
picked them up and then block that thread for up to the core's 15 s receive wait; under load the
pool starves. Every asynchronous send/recv now runs on one serial command lane with explicit QoS,
`App.init` starts the Haskell runtime off the launch path behind a readiness barrier, and
`LargeStackRunner` gets per-job completion semaphores plus a 10 s decode watchdog so one wedged
decode cannot wake the next caller's wait. `PopopxTimeouts` records each deadline with its anchor.

旧的异步封装会在协作线程池的任意线程上恢复 continuation，并阻塞该线程直到核心 15 s 接收等待结束，
高负载下线程池被拖垮。现在所有异步收发都走一条显式 QoS 的串行命令车道，启动路径不再同步初始化，
且每个入口都有就绪屏障；解码 watchdog 10 s 内退休卡死 worker，杜绝一个挂起的解码污染下一个调用者
的等待。

### D1b — receive lane & migration waiter lane

`ChatReceiver` consumes a dedicated receive thread through an `AsyncStream` instead of parking a
cooperative-pool task inside the 15 s receive wait; the background-task survival window and the
7.5 ms rhythm are unchanged, and `stop()` flips a switch the lane checks after each blocking wait so
a background/foreground cycle cannot spawn a second receiver. The migration-only receive call moves
to its own serial waiter lane, so a receive wait during migration cannot delay commands; its 20 s
fence reads as "no message yet" by callers.

接收线程经 `AsyncStream` 消费，不再占用协作线程池；前台/后台切换不会产生第二个接收者。迁移专用的
接收调用移到独立串行等待车道，其 20 s 围栏被调用方读作「暂无消息」。

### D2 — retire dead badge screens

Ten badge views had no reachable caller (the badge area opens the node-badge paywall; the old
supporter/legend screens only linked each other). They are removed together with their four
snapshot scenes. What the app still uses moved verbatim to `BadgeEntryPoints.swift`: the support
alert action, the paywall sheet opener, the current/no-shown-badge helpers and the
`BadgeLevel`/`BadgePeriod` product-shape enums the live StoreKit manager keys on. `BadgeStore.swift`
and its uppercase SKU table are untouched. Preview census 131/64 → 127/63.

十个无调用方的徽章页连同四个快照场景删除；仍在用的入口逐字搬到 `BadgeEntryPoints.swift`。预览普查
131/64 → 127/63。

### D3 — one retry rhythm, registry, vocabulary

`PopopxBackoff` owns only the pause between attempts; the four hand-rolled loops keep their attempt
counts and first-attempt immediacy: creation failover 500 ms doubling to a 2 s ceiling with ±15%
jitter, node wire retry 250 ms ±20% for its single retry, both PPX-LINK handshake loops stay at
120 ms flat. `chatApiSendCmdWithRetry` deliberately keeps its own shape — its pause is a
user-facing alert, not a machine rhythm. The device-sync mirror loop becomes the first resident of
`PopopxTaskRegistry` (replace/cancel/drain/prune), and `PopopxCoordinationStatus` gives the node
wire, the mesh router and the device-sync flag one vocabulary with adapters beside the cases.

四种手写重试循环改由 `PopopxBackoff` 统一节奏；`chatApiSendCmdWithRetry` 例外保留（它的暂停是用户
可见提示）；设备同步镜像环成为任务注册表首个住户；协调状态词表统一 idle/queued/inFlight/delivered/
failed/expired。

### D4 — SKU mapping + sixth gate

`apps/commerce/sku-mapping.json` maps 13 intents: six legacy badge combos pair 1:1 with the Android
Play purchases (subscriptions share one Play product, differ by base plan), and seven node ids
(`com.popopx.*`) are App-Store-only with a stated reason on the Android side. The uppercase legacy
family was **mapped, not renamed** — it is part of the audited frozen surface. `scripts/ci/
check-sku-mapping.py` cross-checks both directions (legacy switch, node switch, the 7 productIDs in
`PopopxStoreKit.storekit`, and the Kotlin badge table), with must-fail controls on a tampered id in
either store.

13 个意图的 SKU 映射表 + 双向校验门禁。旧的大写 SKU 家族只做映射、不改名（属于受审冻结面）。

### ai1 — AI runtime

`PopopxAIRuntime` (actor) owns queueing, one deadline and cancellation for three lanes: on-device
assistant, tracked mac-node lane, Bot Studio control line. Events speak the shared coordination
vocabulary; submit/stream with per-task deadline race (`PopopxTimeouts.aiTaskDeadline` = 30 s) and
cancellation downgrade. The Bot Studio wire keeps `kind = "BOT_STUDIO_V1"` **sender-side**: no
commerce exhaustive switch grows a case with no inbound handler (R3: the marker rides the existing
send gate, reusing the E2EE pipe, no new protocol).

AI 运行时一只调度壳：三条车道共用排队、截止时间与取消；`BOT_STUDIO_V1` 标记只存在于发送侧，
复用现有端到端加密通道，不引入新协议。

### ai2 — sealed personal memory store

`PopopxPersonalMemoryStore`: one AES-256-GCM sealed file per record (opaque UUID filename, `.mem`
extension), master key in the Keychain (`popopx.memory` / `master-key`,
`WhenUnlockedThisDeviceOnly`), scope (`personal` / `project` / `session(chatId:)`) and text live
**inside** the ciphertext only. The store conforms to `PopopxPanicWipeHostPurge`, so the shelf is
erased inside the wipe's mesh-sandbox step — see the deviations register for the AAD and
file-protection choices. Both panic-wipe assembly sites register the shared store and the consent
sentence now names the shelf ("erase saved personal memories").

每个记忆一条 AES-256-GCM 密封文件，主钥在 Keychain，作用域与正文只在密文内；记忆库实现
`PopopxPanicWipeHostPurge`，随 mesh-sandbox 步一并擦除。

### g — MeshVec verify-first oracle

The frozen cross-platform vectors `PopopxMeshSwiftVectors.kt` (828 lines, 19 sections, 605 rows,
`ROW_COUNT=605`) are the ground truth the Kotlin port reads. `PopopxMeshKit/Tools/MeshVec` rebuilds
the mint's tool: `MeshVec --check <file>` re-derives every row from the same inputs and compares
under the freeze's own storage encoding (`%`+hex for non-ASCII, `#2/#3` duplicate-label suffixes).
`scripts/ios/mesh-vectors.sh` builds and runs it; exit 0 prints `MESHVEC OK: 19 sections, 605 rows`,
any drift exits 1 with a per-row mismatch line. The frozen Kotlin file is **never modified** — the
tool only reads it.

Sections regenerated from inputs (18): noise, identity, xxEmpty, xxPayload, xxFail (handshake
messages, hashes and transport frames are computed through the library, with the pinned ephemeral
hook — never echoed), session, window, packet, packetBad, decode, pad, envelope, envelopeDecode,
control, announceShape, fragment, gcs, config. Structural (per-process measurements):
`announceOrder.ordering0` and `announce.distinctOrderings` are verified structurally (same three
keys once each, same values, count positive — the way the Kotlin port reads them); the other two
`announceOrder` rows are regenerated.

The tool is debug-only by design: `@testable import` reaches the pinned ephemeral hook and the
replay-window internals that are deliberately not public API. No library visibility was changed.

案头：冻结 Kotlin 向量是两端共读的地面真值，工具逐行再生/回放校验，`--check` 非零即漂移；
冻结文件只读不改。18 节再生，`announceOrder` 两行按「进程测量」做结构校验。

---

## 3. Deviations register / 偏差登记

1. **Memory-store AAD binds only a version tag** (`"popxmem:v1"`), not scope or record id: binding
   them would require storing them beside the ciphertext for the decryptor to read — exactly the
   metadata the sealed shelf exists to hide. The version tag still makes a future format change
   fail closed. / AAD 只绑定版本号，不绑定作用域——否则须把作用域明文存在密文旁，违背「零元数据」目标。
2. **File protection is `.completeFileProtection` on device; `.atomic` only under
   `#if targetEnvironment(simulator)`**: macOS 27 hosts refuse protected atomic writes for unsigned
   test processes. Simulator-only, documented here, tested in both environments. / 模拟器上退化为
   `.atomic`（宿主拒绝受保护写入），仅限模拟器。
3. **`chatApiSendCmdWithRetry` stays out of `PopopxBackoff`**: its pause is a user-facing alert, not
   a machine rhythm. / 其暂停是用户提示，不是机器节奏。
4. **Uppercase legacy SKU family mapped, not renamed** — frozen audited surface; the mapping gate
   pairs it with Android instead. / 旧 SKU 家族只映射不改名。
5. **Panic-wipe host purge rides the existing `.overwriteMeshSandbox` step** instead of a new enum
   case: the 6-step report order is pinned by tests; host-store failures are journaled as
   `.sandboxStep(path:reason:)` under that step, so a consented erase cannot silently outlive it.
   / 宿主库随既有 sandbox 步擦除并同样记账，不新增枚举 case（6 步顺序受测试钉死）。
6. **`BOT_STUDIO_V1` kind stays sender-side**: no exhaustive switch grows a case with no inbound
   handler. / 该 kind 不进入接收侧穷举 switch。
7. **`announceOrder` process-measurement rows are structurally verified, not byte-compared** (see
   g). One quirk: the frozen `announce.ordering0` text literally starts `30x {`; the tool treats
   the text after the `x ` separator as the JSON document, per the row's own semantics. / 进程测量
   行按结构校验；`ordering0` 文本前缀按冻结行自身语义读取。

---

## 4. Verification recipes / 验证配方

Run from the repo root; judge by the verdict lines, not by a chained `$?`.

```sh
# Mesh package suite: expect two "Test run with N tests" lines summing 485, zero failures
swift test --package-path apps/ios/PopopxMeshKit

# Frozen-vector oracle: expect "MESHVEC OK: 19 sections, 605 rows" (exit 0);
# tamper a copy in /tmp and re-run to see exit 1 with a MESHVEC MISMATCH line
./scripts/ios/mesh-vectors.sh [path-to-PopopxMeshSwiftVectors.kt]

# Six compliance gates, all exit 0
./scripts/ci/check-smp-links.sh
./scripts/ci/check-brand-clean.sh
python3 scripts/ci/check-i18n-complete.py
./scripts/ci/check-no-prod-servers.sh
python3 scripts/ci/preset-domain-invariant.py HEAD
python3 scripts/ci/check-sku-mapping.py        # 13 entries; storekit 7/7; kotlin=checked

# Unsigned device build: expect ** BUILD SUCCEEDED ** and zero "error:" lines
unset ALL_PROXY HTTP_PROXY HTTPS_PROXY http_proxy https_proxy
xcodebuild build -project apps/ios/POPOPX.xcodeproj -scheme "POPOPX (iOS)" \
  -destination 'generic/platform=iOS' ARCHS=arm64 CODE_SIGNING_ALLOWED=NO
```

App-side unit tests (target `POPOPX Snapshots`) run on a booted simulator with
`build-for-testing` + `test-without-building -only-testing:"POPOPX Snapshots/<Class>"`; this batch
added `PopopxAIRuntimeTests` (6 tests, 18/18 with the neighbouring classes) and
`PopopxPersonalMemoryStoreTests` (6 tests).

应用侧单测：本批新增 `PopopxAIRuntimeTests`（与邻近类合计 18/18）与
`PopopxPersonalMemoryStoreTests`（6/6），均经模拟器实跑。

---

## 5. Ownership note / 归属说明

`apps/multiplatform/.../PopopxMeshSwiftVectors.kt` belongs to the Android lane and is read-only
here. Changes to the wire format require re-minting that file from the iOS tree under the recipe in
its own header and coordinating both lanes; until then `mesh-vectors.sh` is the drift alarm.

该冻结向量文件属 Android 车道、本车道只读；线格式变更须按其文件头配方双车道协同重铸，在那之前
`mesh-vectors.sh` 就是漂移警报。
