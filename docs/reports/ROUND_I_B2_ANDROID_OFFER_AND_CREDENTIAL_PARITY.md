# ROUND I-B2 — Android Offer 向量收口 + Credential URI / BLE 二进制对齐

- 仓库：`popopx-chat-android`
- 分支：`feat/android-parity`，基线 `5e41d8ebec30bd88b91bbf8fbd71c7915cd0f478`
- 日期：2026-12-08
- 状态：**全部改动留在本地工作树，未 `git commit`、未 `git push`**，等待放行指令。
- 远端快照（`git ls-remote`，本轮结束时实测）：`feat/android-parity=5e41d8e`（=基线，未被本地工作推动）、`master=stable=7e8ce3726`、`v1.2.0=36b3a2e`（annotated `^{}=b0f3202`）——三线一签均未触碰。

---

## Objective 1 — Round H Offer 契约测试与向量资源收口

### 资产清点（工作树留存，均在本轮基座上编译并全绿）

| 资产 | 性质 | 结果 |
|---|---|---|
| `PopopxPecsOfferContractTest.kt` | untracked 留存（Round H） | **11 tests, 0 failures, 0 errors, 0 skipped** |
| `PopopxPecsOfferProductionPathTest.kt` | untracked 留存（Round H） | **8 / 0 / 0 / 0** |
| `PopopxPecsOfferVectorTest.kt` | untracked 留存（Round H） | **2 / 0 / 0 / 0**（TRANSPORT_ONLY 行不计数为 pass；5 skipped 为 transport-only） |
| `offer-contract-vectors.json` | 向量资源 | SHA-256 `278e014ae24984a6322a86106679cc135759a555258fb8b2911fece1e761f6c1` |
| `offer-contract-manifest.json` | 向量清单 | SHA-256 `cd6787d7a8082cb05565c74f9e685ddc876b7af6249fc0d5bd45118f876eb914` |

### 权威语料一致性

- `shasum -a 256` 两次独立实测（本轮开始与结束）与测试内 pin 完全一致（上表两个哈希）。
- `cmp` 逐字节对比 `popopx-embedded/tests/interop/offer/offer-vectors.json`（@ 内嵌提交 `31ed6e5`）：**byte-identical**；该文件在 `d3d5c78..31ed6e5` 区间未变化。向量期望值未做任何修改。

---

## Objective 2 — Credential URI 管道（新增）

### 新文件

- `apps/multiplatform/common/src/commonMain/kotlin/chat/popopx/common/embedded/PopopxPecsCredentialUri.kt`（380 行）
- `apps/multiplatform/common/src/desktopTest/kotlin/chat/popopx/app/embedded/PopopxPecsCredentialUriTest.kt`（511 行，10 tests，**10/0/0/0**）

### 与 C 核心逐段落对齐（错误码即核心返回码）

| 步骤 | 行为 | 核心对应 | 拒绝码 |
|---|---|---|---|
| 1 PARSE | 字面前缀 `popopx://cred?v=1&c=` → `len%4==1` → 解码尺寸 ≤193（`PECS_CRED_MAX_SIZE`）→ 字母表（无填充/无空白/无百分号解码） | `popopx_pair_cred_from_uri` + `b64url_decode()` 顺序 | `ARG(-1)` / `BUFFER(-5)` |
| 2 DECODE | `PC` magic、version=1、label ≤32、精确长度 | `popopx_credential_decode` | `CREDENTIAL(-12)` |
| 3 ANCHOR | issuer == 调用方 Trust Anchor；SELF_ISSUED 标志与 issuer==subject 必须一致 | `popopx_credential_verify` 前段 | `CREDENTIAL(-12)` |
| 4 IDENTITY | **Strategy 2 准入门禁先行**（issuer、subject 依次），D1/G1/G3 混合扭结键 = 身份不合格，**不是**验签失败 | `popopx_ed25519_identity_eligible`（JNI） | `CREDENTIAL(-12)`；核心不可用 → fail-closed |
| 5 SIGNATURE | Ed25519 由共享 C 核心 `popopx_ed25519_verify`（JNI）判定，**验的是收到的原始解码字节** `decoded[0, len-64)` | `popopx_ed25519_verify(trust_anchor, buf, encoded_prefix_len, sig)` | `CREDENTIAL(-12)`；核心不可用 → fail-closed |
| 6 EXPIRY | `now < not_before` 拒；`not_after != 0 && now > not_after` 拒（`0` = 永不过期） | 核心比较式逐字 | `TIME(-7)` |
| 7 BINDING | subject 必须等于已采纳 offer 的 device key | `popopx_pairing_complete` 终段 | `CREDENTIAL(-12)` |
| 8 REPLAY | `(pairing_id, offer_nonce_hash)` 已在消费环 → 先于一切拒绝 | `popopx_pair_used_consume` | `REPLAY(-4)` |

### 本轮发现并修复的一处真实 parity 缺陷

首轮全量桌面测试红 1：padding 槽位 `[6..7]`（C 解码器从不解析的两字节）被篡改后管道返回 `Completed`。
根因：Kotlin 管道此前对 `credential.encodedPrefix`（由解析字段**重编码**）验签，而 C 核心对**原始解码缓冲区**验签——重编码会丢弃未解析槽位，篡改随之蒸发。
修复：step 5 改为 `decoded.copyOfRange(0, decoded.size - ED25519_SIGNATURE_BYTES)`，验签消息=收到的原始字节；测试 `completionConsumesTheChallengeAndRefusesAReplay` 现钉住该语义（篡改 `[7]` → `CREDENTIAL_SIGNATURE_INVALID/SIGNATURE`）。

### 红线合规

- 生产路径**仅**经 JNI 共享 C 核心（`popopx_ed25519_identity_eligible` / `popopx_ed25519_verify`）；无任何 Java/JCA/BouncyCastle/Conscrypt 生产回退。BouncyCastle 仅作为桌面测试 oracle（负控制证明 D1/G1/G3 键在 BC 下签名有效、而准入仍拒）。
- 核心不可用：身份阶段 → `IDENTITY_CORE_UNAVAILABLE`，签名阶段 → `SIGNATURE_CORE_UNAVAILABLE`，`coreRc=null`，一律拒绝（fail-closed），测试用 override 桥双路钉住。
- 线格式未动：前缀 20 字节、`PECS_CRED_MAX_SIZE=193`、最大凭据 URI 278 字符（≤ `PECS_PAIR_URI_MAX` 288）。

---

## Objective 3 — BLE GATT 二进制 Provisioning 与 ATT 钳位加固

### 5ec50005（Authorization，二进制 PC Credential）

- 严格单次完整写入 ≤193B；容量不足时拒绝并同时报出两个尺寸（"no split"，**绝不**借用 CRL 分片格式）：`popopxPecsCredentialWriteError(193, 20)` 显式命名 193/20/no split（`PopopxBleWriteCapacityTest` 钉住）。
- 状态头解析（6 值状态 + signed int8 reason + 文本）沿既有 `PopopxPecsAuthStatus` 链路，未改协议。

### 5ec50006（CRL，二进制 PR CRL，v0.3 分片）

- ≤760B 完整 CRL + BEGIN/CHUNK/COMPLETE 分片；**Epoch 严格递增**由新测试 `twoRevocationsRaiseTheEpochStrictlyAndTheBeginHeaderCarriesIt`（+55 行，`PopopxPecsTest` 26/0/0/0）钉住：
  - 两次吊销账本 epoch 0→1→2（幂等重复吊销仍为 2）；
  - 签名 CRL 解码 epoch=1/2；20 字节窗下 BEGIN 载荷 17/17/4 三片重组 =38B，`total u16LE` 与 `epoch u32LE@offset 2` 逐字节复核。

### ATT MTU 规则（本轮新增会话武装门，`PopopxPecsBleHost.kt` +17）

| 协商 MTU | 写容量 `min(MTU-3, 512)`，下限 20 |
|---|---|
| null / 23 | 20（BLE 下限） |
| 41 | 38 |
| 247 | **244** |
| 512 | 509 |
| 515 | **512** |
| 517 | **512**（**绝不 514**——解码器算术，不产生于任何手机链路） |

- `popopxPecsBleSessionMtuError`：容量 ==20（MTU 23 或未协商）时**拒绝武装会话**，消息显式命名「MTU 23」与「69 字节首握手单元」（2 帧前缀 + 34 头 + kind + 32 临时公钥）。
- 接线：`PopopxPecsBleClient.openBleSession` 顶部先行抛 `PopopxPecsBleException`；UI 侧既有 `catch (e: Exception) → blePhase = FAILED` 路径（`PopopxEmbeddedDeviceDetailSheet.startBleSession`）已核，**不崩**。
- credential/CRL 特征不受此规则影响（profile 的 CRL 分片恰在 20 字节下限工作）。

---

## 本轮改动清单（+988 / −0，全部未提交）

| 文件 | 变更 |
|---|---|
| `PopopxPecsCredentialUri.kt` | 新增 380 行（管道 + 错误码 + 配对完成/replay） |
| `PopopxPecsCredentialUriTest.kt` | 新增 511 行，10 tests |
| `PopopxPecsBleHost.kt` | 仅我的 hunk +17（`popopxPecsBleSessionMtuError`） |
| `PopopxPecsBleClient.kt` | 仅我的 hunk +3（`openBleSession` 顶部 MTU 门） |
| `PopopxBleWriteCapacityTest.kt` | +22（`theSessionIsNeverArmedAtTheUnnegotiatedBleFloor`） |
| `PopopxPecsTest.kt` | +55（epoch 严格递增 + BEGIN 头） |

### 工作树中本轮未触碰的既有留存（Round H/I 车道资产，如实披露，未修改）

- 修改未暂存：`PopopxPecs.kt`（Round H 饱和 hunk）、`PecsPairing.kt`、`PecsCredential.kt`、`PecsBleSession.kt`、`PopopxPecsIdentityCore.kt/.android.kt/.desktop.kt`、`pecs_identity_jni.c`（verify 桥）、`PopopxPecsOfferContract.kt`、`PopopxPecsAuthPollingTest.kt`（+1/−2）、`PopopxPecsIdentityEligibilityTest.kt`（+4）、`PopopxEmbeddedDevicesView.kt`、`docs/embedded/ble-transport.md`（+9/−3）。
- untracked：`PopopxPecsGattReadCorrelator.kt` + Test、3 个 Offer 测试套件、2 个向量 JSON、`docs/embedded/` 下 round-h/round-i/offer 报告与 g1 语料目录等。
- **说明**：Credential 管道的验签依赖上述未提交的 verify 桥（`popopxPecsEd25519Verify`）——该依赖链同为本轮之前既存的本地状态，本轮未改动其一行。

---

## 门禁与测试

- `:common:compileDebugKotlinAndroid`（`-Pkotlin.daemon.jvmargs=-Xmx6144m`）：**BUILD SUCCESSFUL**，本 run 实执行（非 UP-TO-DATE）。
- `:common:desktopTest` 全量：**1346 tests, 0 failures, 0 errors, 5 skipped（131 套件）**；结果 XML 于本轮 run 全量重写（11:54），非陈旧残留。
  - 关键套件：CredentialUri 10/0/0/0、Offer 契约 11/0/0/0、Offer 生产路径 8/0/0/0、Offer 向量 2/0/0/0、Identity 准入 7/0/0/0、Pecs 26/0/0/0、BLE 容量 5/0/0/0、GattReadCorrelator 6/0/0/0、AuthPolling 6/0/0/0。
- 五项合规门禁（对最终树跑，rc 全 0）：
  - 品牌洁净：`check-brand-clean.sh` ✅（1311 处历史品牌引用，全被豁免模式覆盖）
  - i18n 完整：`check-i18n-complete.py` ✅ `OK (iOS ar/ko/pt-BR and Android ar/ko/pt-BR)`
  - 无生产服务器硬编码：`check-no-prod-servers.sh` ✅（57 字面量，0 泄露）
  - 预设域不变量：`preset-domain-invariant.py` ✅（offered_hosts=13，域仅 `example.invalid`）
  - SMP 链接：`check-smp-links.sh` ✅（无裸 `example.invalid`）

## 偏差与未验项（NOT_RUN）

- **BLE 硬件端到端：NOT_RUN**——本环境无 PECS 固件外设、无真机链路；MTU 阶梯、会话武装门、凭据/CRL 写路径均为 desktopTest 钉住的纯函数 + 已核接线，硬件行为待有外设时复核（承接上轮偏差）。
- Credential URI 的真实口令扫码 E2E：管道+配对完成在测试中覆盖；真机扫码依赖硬件项同上。
- 不改动 `master`/`stable`/`v1.2.0`；不 commit、不 push（本报告即放行前最终状态）。
