# Round: Android 预置节点契约对齐与 Haskell 核心层消费缝（Mac 侧先行阶段）

- 日期：2026-12-09
- 分支：`feat/android-parity`，起点 `bb084174aa66f898b06a3d0ab9a68c2b7ae62094`
- 状态：**工作树完成，未 commit、未 push（等放行）**
- iOS 上游参考：`origin/feat/ios-dev` `ffc81eafb`
  - `3d1585894` feat(haskell): consume build-time preset nodes across the C FFI seam
  - `ef6403aaa` test(ios): pin the Haskell preset host probe against the C decoder
  - `ffc81eafb` docs(reports): haskell core preset nodes round report（tip）

本轮在 Mac 本地完成方案 A（per-kind `injected` 标记）三端同构对齐、Haskell 核心层 C FFI 消费缝源码改造、Round-2 env 键语义收口，以及 Mac 可跑的全部单测与 APK 回归；**不触发 Nix 重编** `libpopopx.so`，为 Linux x86_64 主机一键重编做好全部源码准备。停在 push 前。

## 1. 轮次范围

1. **方案 A 同步**（对齐 iOS `ffc81eafb`）：`generate.py`/`test_generate.py` 升 17 测试；生成表每 kind 输出 `popopx_preset_nodes_<kind>_injected = 0|1`；静息占位表 sha256 对齐 **`9c4ea6ba…`**；`PopopxPresetNodes.h/.c` 导出 `popopx_preset_nodes_injected(int kind)` 查询接口。
2. **Haskell 缝**（对齐 `3d1585894`）：新增 `src/Popopx/Chat/Operators/PresetNodes.hs` 与 `cbits/preset_nodes_stub.c`；`popopx-chat.cabal` 暴露模块并挂 `c-sources`；`src/Popopx/Chat.hs` 的 `defaultChatConfig` 4 处换装（含 `shortLinkPresetServers`）。
3. **Round-2 env 键收口**：`NODE_SMP_SERVERS`/`NODE_XFTP_SERVERS` 唯一语义 = canonical 裸主机名（`scripts/preset-nodes/generate.py`）；Android 胶水表（`popopx-presets-gen.py`、selftest、`PopopxPresetUris.kt`）的 kinds 3/4 退役、恒空。
4. **脚本探针适配**：wrapper 零注入拒建门；libs 脚本 seam 符号拓扑探针；APK 探针加 injected 标记位。

## 2. 变更清单（A=新增 2 文件 +234 行；M=修改 18 文件 +205/−91）

### 新增

| 文件 | 行数 | 作用 |
| --- | --- | --- |
| `src/Popopx/Chat/Operators/PresetNodes.hs` | 204 | injected 门控 → `popopx_preset_nodes_copy` 两阶段探测（4096 起 ×8 扩容，1 MiB 上限，-2=扩容）→ `popopx_preset_nodes_wipe_mem` 擦除后 free → 行数与字面量行数一致才整体替换；`effective*` + `foreign export "popopx_chat_preset_effective_hosts"` 探针。blob `c0c59c8d6` 与 iOS tip 逐字节同 |
| `cbits/preset_nodes_stub.c` | 30 | 弱符号桩（copy 返 -1、双 markers=0）+ 强 volatile 循环擦除。blob `bfe560799` 与 iOS tip 逐字节同 |

### 修改

| 文件 | +/− | 作用 |
| --- | --- | --- |
| `scripts/preset-nodes/generate.py` | +21/−7 | 渲染/回读 per-kind `_injected` 标记；`load_payloads` 返回 `(payloads, injected, label)`。blob `0af02a68e` = iOS tip |
| `scripts/preset-nodes/test_generate.py` | +44/−3 | 17 测试：新增整表 fallback 全 0 标记、SMP-only 注入 smp=1/xftp=0；回读测试覆盖标记。blob `ede76a138` = iOS tip |
| `…/cpp/presets/PopopxPresetNodesData.generated.c` | +2 | 两行 `_injected = 0` 标记；sha256 **`9c4ea6ba…`** 与 iOS 提交版一致 |
| `…/cpp/presets/PopopxPresetNodes.h` | +13 | 标记 extern + `popopx_preset_nodes_injected(int)` 查询接口 |
| `…/cpp/presets/PopopxPresetNodes.c` | +11 | `injected()` switch（0/1 返回标记，其它 -1） |
| `…/cpp/presets/test/popopx_preset_nodes_test.c` | +10 | 7 条标记断言（含 -1/99 → -1） |
| `…/cpp/presets/popopx_presets.h` | +4/−2 | 5 段线格式保留；kinds 3/4 退役恒空的文档 |
| `popopx-chat.cabal` | +3 | exposed 加模块；`c-sources: cbits/preset_nodes_stub.c` |
| `src/Popopx/Chat.hs` | +10/−4 | `operator`/`smp`/`xftp`/`shortLinkPresetServers` 改为 `effective*` 门控版本 |
| `scripts/android/popopx-presets-gen.py` | +9/−30 | 删 `extract_env_lists`/`--env`；kinds 3/4 恒空 |
| `scripts/android/presets-gen-selftest.sh` | +8/−12 | `EXPECT_SMP/XFTP` 置空；负控制移到 xcconfig 键 |
| `scripts/android/with-prod-overrides.sh` | +4 | 生成后门：双标记全 0 ⇒ `refusing a silent placeholder build`（rc=1） |
| `scripts/android/build-local-prod-libs.sh` | +37 | INSTALL 后 seam 拓扑探针（readelf/llvm-readelf）：export 在、弱 copy/弱双标记在、静态节点表不存在 |
| `scripts/android/build-local-prod-apks.sh` | +9/−6 | APK 探针加 `popopx_preset_nodes_smp_injected` 必须 >0；头注释更新 |
| `…/cfgsec/PopopxPresetUris.kt` | +5/−12 | 删 `KIND_SMP/KIND_XFTP`、`smpServers`/`xftpServers`、`split()` |
| `…/cfgsec/PopopxServerConfigSignalHandler.kt` | +5/−4 | `bootstrap: List<String> = emptyList()`（原取胶水表 SMP 列表） |
| `…/desktopTest/…/PopopxPresetUrisTest.kt` | +6/−7 | 断言 canonical 访问器 `PopopxPresetNodes.hosts(SMP/XFTP)` 为空 |
| `…/desktopTest/…/PopopxServerConfigBootstrapTest.kt` | +4/−4 | MARK 标题/注释改为 caller-supplied dialable URIs |

工作树同时存在 9 份历史未跟踪报告（`docs/embedded/` 下 7 文件 + 2 目录），**原封未动**。本报告为第 10 个条目。

## 3. Mac 本地验证台账（全部 2026-12-09 新鲜复跑）

| 项 | 结果 | 证据行 |
| --- | --- | --- |
| Python 生成器单测 | **17/17 OK** | `Ran 17 tests in 0.069s` / `OK` |
| 胶水 selftest（确定性+负控制+双 ctest） | rc=0 | `deterministic: same input, byte-identical table`；`negative control: …`；`no plaintext in the generated source`；`PRESETS_SELFTEST_OK` |
| Host ctest（含 7 条新标记断言） | **2/2 passed** | `2/2 Test #2: preset_nodes_roundtrip … Passed`；`100% tests passed out of 2` |
| wrapper 拒建分支（空 env，标记全 0） | rc=1 | `error: … injected no kinds (both provenance markers are 0); refusing a silent placeholder build`；`restored … sha 9c4ea6ba…` |
| wrapper 生成分支（13/5 夹具 env） | rc=0 | `generated preset-node obfuscation tables from /tmp/nodes-fixture.env (values withheld)`；`restored … sha 9c4ea6ba…` |
| Gradle 全量单测 `:common:desktopTest` | **155 套件 / 1469 tests / 0 failed / 0 errors / 5 skipped** | `BUILD SUCCESSFUL in 1m 31s`；XML 重算 `suites=155 tests=1469 failures=0 errors=0 skipped=5` |
| 五门禁 | **5/5 rc=0** | smp-links: `All example.invalid references use proper subdomain addresses.`；brand: `1311 total 'simplex' references found, all covered`；i18n: `OK`；no-prod-servers: `OK - no production server topology in tracked files`；preset-domain-invariant: `offered_hosts=13 domains=['example.invalid'] outside=[]` |

## 4. 双风味 APK 回归（夹具 E2E + 干净交付）

夹具 env `/tmp/nodes-fixture.env`：13 SMP + 5 XFTP 假主机名（`*.presetfixture.test`，含空格逗号混合分隔）。

### 4.1 夹具构建（证明环境值确实穿透到 Native 表）

- 行：`generated preset-node obfuscation tables from /tmp/nodes-fixture.env (values withheld)`；`BUILD SUCCESSFUL in 45s`；`restored 1 file … sha 9c4ea6ba…`
- 探针：foss `56 literal(s) checked, 1 exempted by the injected suffixes, 0 leaked`；google 同 56/1/0
- APK：foss `2a111fc2e37e3c5fee9dd85f9074a6c632c2a6ed01bba5d7afc21f4c31cc17fc`（337,807,178 B）；google `1698b279f50a935739b952b634f585d2811bc5cfcff05fdc240b3cd947de5deb`（338,530,664 B）
- 全解包取证（1774 文件 / 399 MB）`llvm-readelf --dyn-syms` 尺寸向量：
  `smp_data 480 / smp_order 30 / smp_stream 480`，`xftp_data 192 / xftp_order 12 / xftp_stream 192`，双 `_injected` 均 4 B OBJECT
- **负控制**：`LC_ALL=C grep -r -a -c 'zx9q-fixture'` 全解包目录 = **0 tokens**；仪器正控制同 pattern 对 env 文件 = 2 行

### 4.2 干净交付构建（无 env，passthrough 回退表）

- 行：`preset nodes: no private env, keeping the committed example.invalid fallback`；`BUILD SUCCESSFUL in 9s`（增量）；探针双风味 56/1/0；全程**未触碰**跟踪回退表（构建后实测 sha `9c4ea6ba…`）
- APK：foss `671d2081740c28f05d3a68d074d61826ec42debadd3fb074656bf424daa71be0`（337,807,178 B）；google `cb9ce5b4f4f702193922bc1c8dbf5942c19fba8bd3666f723c3e4bba56a32472`（338,530,664 B）
- 解包取证：`smp_data 272 / smp_order 17 / smp_stream 272`，`xftp_data 112 / xftp_order 7 / xftp_stream 112`，双标记 4 B；dex `example.invalid` = 4 命中（正控制）；夹具 token = 0

### 4.3 尺寸向量 A/B

| 向量 | 夹具（13/5 主机） | 干净（占位回退） | 判读 |
| --- | --- | --- | --- |
| smp data/order/stream | 480 / 30 / 480 | 272 / 17 / 272 | 480=⌈470B/16⌉×16；272=⌈262B/16⌉×16 |
| xftp data/order/stream | 192 / 12 / 192 | 112 / 7 / 112 | 192=⌈183B/16⌉×16；112=⌈103B/16⌉×16 |
| libapp-lib.so 字节 | 20,840 | 20,248 | 夹具表多 592 B |
| APK 总字节 | 337,807,178 | 337,807,178 | 压缩 .so 入口 4 KiB 页对齐，两版落入同一对齐桶（24,576 B）⇒ 总字节相同、哈希不同 |

结论：**运行期 .so 的表形状严格跟随构建期 env**（同一批产物、仅 env 不同 → 定长向量按 ⌈len/16⌉ 逐项变化），负控制 0 命中证明假值不落盘明文。

## 5. 移交 Linux x86_64 主机的执行清单

前提：拉取本分支（含本轮全部源码），检出到 Linux 主机的工作副本；Nix 环境与既有构建链不变。

```bash
# ① 重编 sanitized 核心并安装（脚本自带三重探针：占位正控制 / seam 拓扑 / 私有清单零泄漏）
scripts/android/build-local-prod-libs.sh --install /var/tmp/popopx-libs-hold-$(date +%Y%m%d)

# ② 独立复核装好的核心（与脚本探针互相印证；只打印计数）
cd apps/multiplatform/common/src/commonMain/cpp/android/libs/arm64-v8a
readelf --dyn-syms --wide libpopopx.so | LC_ALL=C grep -E 'popopx_chat_preset_effective_hosts|WEAK.*popopx_preset_nodes_(copy|smp_injected|xftp_injected)'
LC_ALL=C grep -a -F -c 'example.invalid' libpopopx.so   # 期望 ≥1（sanitized 正控制）

# ③ 回到 Mac 工作副本，双分支回归（先夹具后干净）
POPOPX_PRESET_NODES_ENV=/tmp/nodes-fixture.env scripts/android/build-local-prod-apks.sh foss google
scripts/android/build-local-prod-apks.sh foss google
```

① 的成功标志行（缺一即失败）：`INSTALL_OK`、`sanitized-core probe: placeholder control hit`、`seam probe: effective-hosts export, weak decoder + weak markers, no static node table`、`sanitized-core probe: N forbidden literal(s) checked, 0 leaked`。② 中 readelf 必须命中 1 个 export + 3 个 WEAK 定义（copy/smp_injected/xftp_injected），且 `popopx_preset_nodes_smp_data` **不得出现**。③ 完成后 APK 的尺寸向量应仍为 4.3 表左/右两列（核心重编不应改变 glue 表），且 ① 完成后两个 APK 构建不再出现 `warning: the installed core library still carries production literals`。

## 6. 基线冻结复核

```
git rev-parse master stable v1.2.0
7e8ce37260b4f0ff00da8708846fdb76dee58a17   master
7e8ce37260b4f0ff00da8708846fdb76dee58a17   stable
36b3a2ee7cfe92b3ca80b51f312d87d2642b7956   v1.2.0（^{} = b0f3202）
git ls-remote origin → feat/android-parity bb084174a…（本轮未推送）；master/stable 7e8ce3726…；v1.2.0 36b3a2ee7…
```

## 7. 偏差与未验证项（如实披露）

1. **Haskell 缝本机未编译**：本 Mac 无 GHC/cabal（`NO_GHC_ON_PATH`），`PresetNodes.hs`/`preset_nodes_stub.c`/cabal 改动与 iOS tip 逐字节同（blob `c0c59c8d6`/`bfe560799`），编译证据引用 iOS 车道 GHC 9.6.3 全量编译（`ROUND_HASKELL_CORE_PRESET_NODES_IOS.md` 台账）。
2. **核心重编未发生**：当前树内 `libpopopx.so` 仍是 12-06 构建，不含 seam 符号；`build-local-prod-{libs,apks}.sh` 如实警告 `the installed core library still carries production literals (9 manifest entr(y/ies))`（陈旧 override 构建，与 dex/glue 保证无关）。seam 的弱/强符号拓扑与 marker 门控的**运行时**生效需 Linux 重编后按 §5 验证；本轮 APK 证据是形状级（标记在场、表随 env 变化），非门控行为级。
3. **无真实私有 env**：夹具值全部为 `*.presetfixture.test` 假值；真实 `preset-nodes.env` 入 APK 的 E2E 仍待操作机执行。
4. **无运行期消费方**：`popopx_chat_preset_effective_hosts` 探针已导出，但设备上无消费调用路径（iOS 侧同类约束）；核心重编后的链接解析证据以 §5 ② 的 readelf 为准。
5. Debug-only 扫描（APK 探针/dex grep）；仅 arm64-v8a（`-Pandroid.injected.build.abi=arm64-v8a`）；v7a 预存在缺不属本轮。

## 8. commit / push 建议（等放行）

- 建议单提交：代码 20 文件（18 M + 2 A）+ 本报告，提交信息建议
  `feat(security): consume build-time preset nodes across the C FFI seam (Mac-side prep)`；
  9 份历史未跟踪报告保持不动。
- 只推 `feat/android-parity`（无 `--tags`、无 force）；master/stable/tag v1.2.0 冻结不动。
- 若你选择 commit 与 push 一并放行，我将在推送后回传 commit hash 与推后 `ls-remote` 基线复核。
