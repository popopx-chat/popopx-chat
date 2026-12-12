# iOS 双密码自毁 + 12 词助记短语真机报障轮（2026-12-12）

**报障**：真机（iPhone 15 Pro，DEV 签名构建）测试双密码自毁功能时提示「双密码无法保存」，助记短语的「立即生成」按钮点击无反应。
**红线**：`master`/`stable` `7e8ce3726`、tag `v1.2.0` `36b3a2ee7` 冻结；只推 `origin feat/ios-dev`；工作树内不含真实域名/凭证。

## 症状与代码路径对账（先于任何修复）

1. 「双密码无法保存」= 设置页 `writePins()` → `setNormalPin`/`setDuressPin` 抛 `PopopxDuressSetupError`，`errorDescription` 原样显示。最接近的两句：
   - `keychainWriteFailed`「无法写入安全存储，请稍后再试」（Keychain 写入被拒）；
   - `pinUnexpectedFailure`「保存失败，请稍后再试」。
2. 「立即生成」不响应 = 助记卡片行 `.disabled(!duress.normalConfigured)`：常规密码记录不存在时，行的尾部文案就是「立即生成」（`mnemonicRowGenerate`），但整行被禁用，点击不产生任何可见反馈——与「按钮点击不起作用」的描述逐字对应。

## 已证实的独立缺陷（代码可证，与真机探针无关）

**D1 — `setDuressPin` 的开关误报**：原实现 `guard duressEnabled else { throw .keychainWriteFailed }`（旧 `PopopxDuressAuthManager.swift:1423`）。总开关关闭时，`writePins` 先执行 `setNormalPin`（**成功写入常规密码并自动生成助记短语**），随后 `setDuressPin` 抛出「无法写入安全存储」——把"开关没开"谎报成"存储故障"，且留下半写状态。
修复：
- 新增 `PopopxDuressSetupError.duressSwitchOff`（「请先开启双密码自毁开关」/ "Turn on the dual-code switch first"，20 语）。
- `setDuressPin` 守卫改为抛新错误（`PopopxDuressAuthManager.swift:1436`）。
- `writePins()` 在一切写入之前预检 `duress.duressEnabled`（`PopopxAntiTheftSettingsView.swift:1301`）——开关关着时不再半写。
- `PopopxDuressKeychain.write`/`writeString` 失败时记录原始 OSStatus（此前 status 被丢弃，真机故障只能看到 Bool）。

## 真机 Keychain 探针（仪器）

现场无法复现（模拟器 Keychain 4/4 测试全绿；真机症状尚无原始 OSStatus），因此内置 DEBUG 探针 `-DuressKeychainProbe`（`PopopxDuressKeychain.runProbeAndExit`，经 `POPOPXApp.init` 挂接）：对同一账号执行 add/read/delete 两轮——显式 `kSecAttrAccessGroup` 与不指定组——逐步骤打印原始 OSStatus 后 `exit(0)`。

关键签名测量（同一设备、当前管线）：
- 签名二进制 entitlements：`keychain-access-groups = ["PDBA6XRBQT.com.popopxchat.popopx"]`（具体组）。
- 内嵌 mobileprovision：`keychain-access-groups = ["PDBA6XRBQT.*", "com.apple.token"]`（通配）。
- 对照：上游 `POPOPXChat/KeyChain.swift` 用**同一**显式组 + 同一 `#if os(iOS) && !targetEnvironment(simulator)` 条件（其 `kcDatabasePassword` 若在真机可读则显式组通路成立）。

判定表：explicit-group add 失败（如 -34018）而 no-group 成功 ⇒ 组授权故障，修复=去掉显式组（落默认组，即本应用首个密钥链组，等效同组、无需迁移）；两轮均成功 ⇒ 组无罪，故障在别处（错误文案与「立即生成」禁用行两症状已由 D1 + 禁用行语义完全覆盖）；两轮均失败 ⇒ 设备/系统层拒写，继续深挖。

### 探针结果（2026-12-12 实测，真机解锁窗内执行）

```
DURESS-PROBE explicit-group delete-before: -25300   (无旧项，预期)
DURESS-PROBE explicit-group add: 0
DURESS-PROBE explicit-group read: 0
DURESS-PROBE explicit-group delete-after: 0
DURESS-PROBE no-group delete-before: -25300
DURESS-PROBE no-group add: 0
DURESS-PROBE no-group read: 0
DURESS-PROBE no-group delete-after: 0
```

**判定：两轮均成功 ⇒ 显式组无罪，Keychain 写入通路健康。不改 `baseQuery`。** 存储故障假说被实测排除（真机、同进程、同 entitlements）。

### 设备状态实测（app 数据容器 UserDefaults）

`devicectl device copy from --domain-type appDataContainer` 拉取 `com.popopxchat.popopx.plist`：

- `antiTheftDuressEnabled = true` — 总开关处于**开启**状态 ⇒ 报障发生在开关开启的场景，D1 的「开关误报」**不是**本次现场故障路径（D1 仍是已证实的独立缺陷，已修）。
- `localAuthenticationMode = system`、`localAuthenticationSelfDestruct = false` — 原生入口密码的旧键盘未在用、幽灵自毁码已不存在 ⇒ `nativePasscodeRequired`/`nativeSelfDestructCodeRequired` 两道迁移闸在报障时大概率未武装。

开关开启 + 存储健康 + 迁移闸未武装 ⇒ 旧构建剩下的拒绝路径只有输入一致性闸：格式、两次输入不一致，以及 **D2（本轮新发现）**。

## D2 — 二次输入不一致的半写路径（代码可证）

`writePins` 的本地闸只校验 `isValidPin(normalPin)`/`isValidPin(duressPin)` 两个**首输**字段，从不校验两个确认字段；而 `setNormalPin`（`first == second`）、`setDuressPin`（`first == second`）各自的确认一致检查发生在：

1. `setNormalPin` 不一致 ⇒ 在任何写入之前抛出（安全，但反馈句是「请输入恰好 6 位数字」，把"不一致"说成"格式"）；
2. **`setDuressPin` 不一致 ⇒ 在 `setNormalPin` 已成功写入常规记录并顺便生成 12 词助记短语之后**才抛出——又一次"报失败但半写"，与 D1 同类。

现场两症状与该路径逐条吻合：用户先看到助记卡片「立即生成」（`normalConfigured == false` ⇒ 整行禁用 ⇒ 点击无反馈），随后尝试保存、其中一次确认字段打错 ⇒ 旧构建以「请输入恰好 6 位数字」拒绝（或先在二次输入处失败），用户理解为「双密码无法保存」。

修复：
- 新 `PopopxDuressSetupError.pinConfirmMismatch`（错句复用既有 20 语键 `"The two entries do not match"`，零新增翻译）。
- 新 `PopopxDuressAuthManager.setBothPins(normal:normalConfirm:duress:duressConfirm:nativePasscode:nativeSelfDestructCode:)`：开关、双码格式、**两个确认字段**、双码互异四道检查全部前置，然后才调 `setNormalPin`/`setDuressPin`（其内部闸保留为兜底）。`writePins` 改走这一事务性入口。
- 新测 `PopopxDuressSetupGuardTests.testMismatchedConfirmationWritesNothing`：确认字段打错 ⇒ 抛 `.pinConfirmMismatch` 且常规/胁迫/助记四个记录**全部不存在**（旧两调用序列会留下常规记录+助记，是断言的关键牙齿）。

## 交付

- `apps/ios/Shared/Features/AntiTheftDuress/PopopxDuressAuthManager.swift`：D1 新错误 case `duressSwitchOff` + 守卫改抛 + D2 新错误 case `pinConfirmMismatch` + 事务性入口 `setBothPins` + 失败写入 OSStatus 日志 + DEBUG 探针。
- `apps/ios/Shared/Features/AntiTheftDuress/PopopxAntiTheftSettingsView.swift`：`writePins` 开关预检 + 改走 `setBothPins`。
- `apps/ios/Shared/POPOPXApp.swift`（+5）：`-DuressKeychainProbe` 启动参数挂接。
- 20 个 `*.lproj/Localizable.strings`（各 +1）：D1 新错误句翻译（D2 复用既有键，零新增）。
- 新测试文件 `apps/ios/POPOPX Snapshots/PopopxDuressKeychainTests.swift`（该模块首份覆盖）：`PopopxDuressKeychainTests` 4 例（写读删回环/覆盖写/字符串回环/「立即生成」全链路落双记录）+ `PopopxDuressSetupGuardTests` 2 例（开关关时 `setDuressPin` 拒绝为新错误且不留 duress 记录；确认字段打错时 `setBothPins` 拒绝且四个记录全无）。
- `apps/ios/POPOPX.xcodeproj/project.pbxproj`（+4 行，四处插入，`plutil -lint` OK）。
- 报告及探针状态落档（本文件）；项目记忆同步。

## 验证

- 语法：编辑后各文件 `swiftc -parse` rc=0（D2 修改后复跑）。
- BFT（专属 sim `9F041DD0-D716-40AC-BE00-68FB1578146E`）：`** TEST BUILD SUCCEEDED **`。
- 定向：`PopopxDuressKeychainTests` 4/4 + `PopopxDuressSetupGuardTests` 2/2（含 D2 新测）。
- 全量（单元 target，`-only-testing:"POPOPX Snapshots"`）：**Executed 706 tests, 2 skipped, 4 failures (0 unexpected) in 474.5s**；通过 702 = 上轮基线 700 + D1 守卫 1 + D2 新测 1；4 红 = `PopopxPresetCoreIntegrationTests` 既有环境 2 例（内置 hosts 与夹具 `example.invalid` 不一致，前置对照跑同样红，与本轮改动无关）。**树界说明**：该 run 的产物由 D2 代码修改后的 BFT 构建产生；其后仅有三处注释计数行（fifteen→seventeen）编辑，不改变任何编译行为，最终树由下面的无签/签名构建重新编译。
- 门禁干扰具名：首次全量误用裸 scheme 拖入 UI 测试 target（XCUI 步进日志），15 分钟被杀、无可用数字；改用 `-only-testing:"POPOPX Snapshots"` 复跑得到上行结果（历史教训同款：漏 target 过滤会把 UI 负载测试拖入）；第二次失败为工作目录漂移（`POPOPX.xcodeproj` 相对路径找不到），改绝对路径后成。
- 五门禁：smp / brand（"Brand compliance check passed"）/ i18n（含新键（D1 句），D2 复用既有键）/ noprod / preset 全部 exit 0（5/5）。
- 无签 `generic/platform=iOS`：`** BUILD SUCCEEDED **`（终树）。
- 签名构建（终树，`-allowProvisioningUpdates`）：`** BUILD SUCCEEDED **`；二进制 **126,336,320 B @08:33**（`DerivedData/POPOPX-cnmrowfx…/Debug-iphoneos`，与日志产物路径一致；另一 DerivedData 为 12-04 陈旧副本，按日志 `Ld` 定性排除）；`devicectl device install app` 安装成功，设备列表确认 `POPOPX 1.2.0 (115)`。

## 待测 / 具名偏差

- **真机探针结果：已完成（见上，两轮均成功，组无罪）**。
- 真机 UI 复测（双密码保存 + 立即生成）：需手机解锁后由用户在新构建上复测；模拟器 UI 自动化在本机 WDA 多 sim 争用下不可用（前段已归因），不再作为仪器。新构建内置 OSStatus 日志：若仍失败，日志会直接给出失败的 SecItem status。
- 「立即生成」在 `normalConfigured == false` 时整行禁用、无解释：本轮保留该设计（助记短语的定位是"与常规密码配套的恢复手段"），报告具名。
- 探针执行方式：`xcrun devicectl device process launch --console --terminate-existing --device 00008130-001828283698001C com.popopxchat.popopx -DuressKeychainProbe`，需设备解锁（锁屏报 `FBSOpenApplicationErrorDomain error 7 Locked`）；解锁窗内一次即成。

---

# 第二轮（真机截图反馈：写入报错 / 助记点击 / 布局遮挡，2026-12-12）

**报障**：真机截图显示三处问题——(1) 「写入两个密码」报「没有写入任何内容，原因见上」且页面未返回；(2) 「12 词恢复助记短语」的「查看或重新生成 / 立即生成」点击无反应；(3) 顶部「双密码自毁」卡片标题被导航栏裁切一半、底部说明文字被悬浮 TabBar 遮挡。

**红线不变**：`master`/`stable` `7e8ce3726`、tag `v1.2.0` `36b3a2ee7` 冻结；只动 `feat/ios-dev`。

## D3 — 「原因见上」却无处可看（本轮新发现）

`writePins` 的两个 catch 分支先 `pinFeedback = errorDescription`，**紧接着**调用 `clearPinFields()` —— 该函数把 `pinFeedback` 一并置 nil。同一帧内原因句被自己擦掉，而 toast（`pinToastRejected`「未写入任何内容，原因见上」）在 sheet 关闭后仍存活，于是用户只看到一个指向"上方原因"却无原因的提示。上一轮 D2 的「半写」修复解决了写入本身，但反馈链路仍断在这一行顺序上。

修复：
- `writePins` 两个 catch 分支改为 **先** `clearPinFields()` **后**写 `pinFeedback`（`clearPinFields` 的文档补上这条契约）；
- toast 不再复用笼统的 `pinToastRejected`，直接携带具体 `errorDescription`（D2/D1 的专用句因此首次能到达用户）；
- 错误句就位于「写入两个密码」按钮正上方的 sheet footer 内（不在可滚动区），滚动到哪里都不会"见上而不得见"。

## 三项输入闸就地化（写按钮正上方红条）

新 `pinDraftRefusal()` 按 `setBothPins` 同一顺序预检：开关 → 双码格式 → 两个确认字段 → 双码互异，返回的句子直接取自 `PopopxDuressSetupError.errorDescription`（页面与 manager 永不说两版措辞）。点击「写入两个密码」时若草稿已可证伪，红条**立即**出现在按钮上方（dangerInk 文字 + dangerFill 12% 底 + 圆角，`accessibilityIdentifier("popopx.antiTheft.pinError")`），不再先弹红色二次确认。

## 写入成功语义（关闭 sheet + 状态即时刷新）

成功后：`clearPinFields()` → `showsPinSheet = false` → `duress.refreshConfiguration()` → 成功 toast。主页面两张状态卡经 `animationKey`（含 normalConfigured/duressConfigured/mnemonicConfigured）立即翻为「已设置」/「已生成」。旧构建的 `freshMnemonic` 抄写 sheet（保存后不关闭、停在抄写页）整段删除——助记卡片本身就是受身份闸保护的查看/重生入口，抄写页不再有存在必要。

## 助记行「点击无反应」（两因叠加）

1. 整行 `.disabled(!duress.normalConfigured)`：常规密码未写入时行尾就显示「立即生成」，但整行禁用、点击零反馈——与报障逐字吻合；
2. 即使能点开，sheet 里还要求再按一次「生成」。

修复：移除 `.disabled`；行点击在 `!duress.mnemonicConfigured` 时**当拍**发起 `regenerateMnemonic()`（manager 的 `generateMnemonic()` 本就无密码/身份前置，新测 `testGenerateMnemonicWorksWithoutNormalPin` 钉住该契约），用户直接落在展示 12 词的页面。已配置时的「重新生成」仍保留身份闸 + 红色二次确认（旧行为不变）。

## 布局遮挡两处

- **顶部裁切**：本页是同级设置页中唯一漏掉 `.toolbarBackground(PopopxMaterial.bar, for: .navigationBar)` 的页面（PopopxSettingsViews 三个同级页均有）——导航栏全透明，滚动内容"透"上来读作标题被裁一半。补上同一 token 的栏背景（inline 标题保留）。
- **底部遮挡**：`ScrollView` 追加 `.safeAreaInset(edge: .bottom, spacing: 0) { Color.clear.frame(height: spaceL) }`，与系统为悬浮 TabBar 预留的 inset 叠加，末卡说明文字不再钻进 TabBar 下。

## 验证（本轮终树）

- 语法：各改动文件 `swiftc -parse` rc=0；首次模拟器构建在 `toast.show(setup.errorDescription)` 的 `String?` 处红一次，改 `?? Copy.pinUnexpectedFailure` 后绿——记录在案。
- BFT（专属 sim `9F041DD0`）：`** TEST BUILD SUCCEEDED **`。
- 定向：`PopopxDuressKeychainTests` 4/4 + `PopopxDuressSetupGuardTests` 5/5（含本轮新增 `testSetBothPinsWritesBothRecords`、`testSetBothPinsRejectsIdenticalCodesWritesNothing`、`testGenerateMnemonicWorksWithoutNormalPin`）。
- 全量（`-only-testing:"POPOPX Snapshots"`）：**Executed 709, 2 skipped, 4 failures (0 unexpected) in 474.1s**；通过 703 = 上轮基线 700 + 3 新测；4 红与基线同源 = `PopopxPresetCoreIntegrationTests` 两例环境性失败（`testEffectiveHostsMatchSwiftDecode`/`testEffectiveHostsPinFallbackPlaceholders`，内置 hosts 与夹具 `example.invalid` 不一致）。
- 五门禁 5/5（smp/brand/i18n——D1 键已在 20 语、D2 复用既有键零新增/noprod/preset）。
- 无签 `generic/platform=iOS`：`** BUILD SUCCEEDED **`；签名构建（`-allowProvisioningUpdates`）：`** BUILD SUCCEEDED **`，二进制 **126,329,040 B @11:16:32**；`devicectl device install app` 安装成功，`device process launch` 启动成功，设备列表确认 **POPOPX 1.2.0 (115)**。
- **模拟器 UI 拦截声明**：模拟器应用可启动（本轮顺带修掉信号：`CODE_SIGNING_ALLOWED=NO` 的模拟器构建不带 app group entitlement，`getGroupContainerDirectory()` 在启动即崩——改用与 BFT 相同的 ad-hoc 签名构建可正常进 App）。App 内导航至 Me 页已实测（截图见会话）。反盗页面本身的点击级验证未能完成：WDA 的截图端口 9100 为宿主单实例，被另一 sim（Issuer Trust QA，另一进程）占用，runner 起即被杀（`Address already in use`）——与既往「WDA 多 sim 争用不可用」同因；不杀他人进程的 runner。三个修复点的代码级证据 + 真机安装即为本轮仪器，UI 点按复测由用户在真机完成。

## 交付文件

- `apps/ios/Shared/Features/AntiTheftDuress/PopopxAntiTheftSettingsView.swift`：D3 顺序修复 + footer 红条 + `pinDraftRefusal` + 成功关闭 sheet/刷新 + 助记行去禁用/当拍生成 + `freshMnemonic` 抄写页删除 + 底部 inset + 导航栏背景。
- `apps/ios/Shared/Features/AntiTheftDuress/PopopxDuressAuthManager.swift`：D1/D2（上一轮）+ 探针状态转储（duressEnabled/四记录存在性/原生迁移闸事实）。
- `apps/ios/Shared/POPOPXApp.swift`：`-DuressKeychainProbe` 挂接。
- 20 个 `*.lproj/Localizable.strings`：D1 新句（各 +1）。
- `apps/ios/POPOPX Snapshots/PopopxDuressKeychainTests.swift`（新文件，9 测）。
- `apps/ios/POPOPX.xcodeproj/project.pbxproj`：测试文件四处挂接（`plutil -lint` OK）。

## 遗留具名

- 模拟器上未能完成反盗页面的点按级验证（原因见上，WDA 宿主单实例）；真机复测（保存 + 立即生成 + 顶部/底部视觉）待用户在新构建上执行。若写入仍失败，新构建设置页红条 + OSStatus 日志会直接给出失败原因。
- 真机探针（扩展后）未再跑：上次两轮全 0 已证组无罪；扩展状态行留待下次解锁窗随手可跑。

# Round 3（2026-12-12）：可见输入与校验状态错位的结构性修复

## 报障（第二次真机实测）

「12 词恢复助记短语」已确认恢复；但「设置常规密码与胁迫密码」子页面两个输入框均已输满 6 位（常规 `111111`、胁迫 `222222`），点「写入两个密码」仍报 `⚠️ 请输入完整的 6 位数字`。另：顶部第一行仍被安全区裁切一半，底部说明仍被悬浮 TabBar 遮挡。

## 判读

`请输入完整的 6 位数字` 是 `malformedPin` 的措辞（zh-Hans 中 `"Enter exactly 6 digits"` 与 `"The two entries do not match"` 两句译文互不相同），即点击当拍 `normalPin`/`duressPin` 至少一个不是 6 位串——**不是**「两次输入不一致」分支。框里显示满而校验读到的 state 不满，说明显示与校验读取的状态已经漂移。机制归因两条：

1. 四个密码启发式 `SecureField`（两组密码 + 两组确认）同处一个 sheet，UIKit 层 SecureField 的显示内容与 SwiftUI `@State` 存在漂移面；
2. 即使用户看得见的两个框与 state 一致，用户已看不见、也无法核对的「确认密码」隐藏变量仍可否决写入——用户无法理解的拒绝必然读作 bug。

修法：**让显示、进度、提交闸同读一个绑定**，而不是在漂移面上逐层打补丁。

## 修复内容

1. **六格码字段**（design system 扩展，`PopopxControls.swift`）：`PopopxOtpCodeField` 增加 `masked`（格子画 `●`）与 `contentType`（凭据传 `nil`，避免 `.oneTimeCode` 在键盘上方推荐短信码）两个参数，默认值与 `MacNodePairingSheet` 唯一既有调用点行为完全一致；hidden `TextField` 的过滤绑定（仅 ASCII 数字、截断 6 位）是唯一事实源，六格直接从它渲染，显示与校验不可能再分叉；masked 时 VoiceOver 只读 `count/length`，不读数字。
2. **两处密码改单录**：`正常密码`/`胁迫密码` 各一个六格 masked 字段；「再次输入」确认行、`normalConfirm`/`duressConfirm` 两个 state、旧 `pinStateLine`/`stateSymbol`/`stateInk`/`stateSentence` 全部删除。`pinDraftRefusal` 只剩三闸（开关 → 两串各 6 位 → 两串不同），读的正是六格渲染的那个串；`writePins` 传给事务的 confirm 参数复写 code 本身——manager 的确认闸对所有真实收集确认的调用方仍然有效。
3. **实时进度**：每格下方 `pinProgressLine` 直读同一绑定，显示「已输入 n / 6 位」并随输入逐字刷新，满 6 位翻绿勾（复用既有 20 语键 `%2$@ of %1$@ digits typed`）。
4. **助记解锁框**同步换成六格 masked 字段（同样只读该绑定）。
5. **布局**：页面 `LazyVStack` 顶部 padding `spaceS`(12) → `spaceL`(24)，底部 `safeAreaInset` 高度 `spaceL`(24) → `space2XL`(48)，与内容自带的 48 底部留白叠加，顶部第一行与底部说明不再触边。

## 本地化

新 sheet 副题键（`Each code is 6 digits and the two must differ; …`）×20 语，插入在既有 `"The two entries do not match"` 行之前；插入脚本逐语言断言键不重复、锚点恰一处，写后 `plutil -lint` 20/20 通过。en.lproj 不收录应用级键（与旧副题同），英文即键本身。旧副题键的 20 条译文成为无引用死键，保留不删（避免无谓翻译文件 churn；i18n 门禁对 zh-Hans 参考集仍自洽）。

## 验证（Round 3 终树）

- 定向（sim `9F041DD0`）：`PopopxDuressKeychainTests` 4/4 + `PopopxDuressSetupGuardTests` 6/6 = 10/10；新测 `testSetBothPinsWritesTheFieldReportPair` 走页面同一事务入口写入报障原对 `111111`/`222222`：返回 12 词且过 `PopopxBIP39.validate`、两记录在、`normalConfigured`/`duressConfigured` 双真，测后恢复原记录。
- 全量（`-only-testing:"POPOPX Snapshots"`）：**Executed 710 tests, 2 skipped, 4 failures (0 unexpected) in 473.993s**；通过 704 = 上轮 703 + 1 新测；4 红与基线同源 = `PopopxPresetCoreIntegrationTests` 两例环境性失败（内置 hosts 与 `example.invalid` 夹具不一致，每条用例两处断言各计一次）。
- BFT：`** TEST BUILD SUCCEEDED **`。
- 无签 `generic/platform=iOS`（独立 DerivedData `/tmp/duress-state/dd-device`，与在跑的全量测试仪器隔离）：`** BUILD SUCCEEDED **`。
- 签名（`-allowProvisioningUpdates`）：`** BUILD SUCCEEDED **`，POPOPX **1.2.0 (115)**，二进制 **126,240,400 B @12-12 11:54:02**，Team PDBA6XRBQT；`devicectl device install app` 安装成功，`device info apps` 可见 1.2.0/115，`device process launch` 启动成功（iPhone 15 Pro，`00008130-001828283698001C`）。
- 五门禁（本轮改为**报告定稿之后**跑，针对最终字节）：smp / noprod / i18n / preset / brand（1243）全绿。上轮教训入档：门禁跑在报告定稿前，报告把 13 个真实域名字面量带进了跟踪文件，本轮已将上轮报告对应两处改写为夹具描述并复跑归零。

## 偏差与具名

- 「实时反映长度」用「已输入 n / 6 位」实现 0→6 实时显示，而非 `0/6` 字面格式——复用既有 20 语键，避免为纯格式新增 20 条翻译；语义等价。
- 模拟器点按级复测仍不可：WDA 截图端口 9100 为宿主单实例，被另一 lane 的 sim 占用，不杀他人 runner。本轮仪器 = 代码级（单绑定结构 + 10/10 定向 + 710 全量）+ 真机安装。
- 本轮提交仅本地 `feat/ios-dev`，未推送（指令为「提交至 feat/ios-dev」）。

## 交付文件（Round 3）

- `apps/ios/Shared/Components/PopopxControls.swift`：`PopopxOtpCodeField` 扩展（masked / contentType / count 型 accessibilityValue）。
- `apps/ios/Shared/Features/AntiTheftDuress/PopopxAntiTheftSettingsView.swift`：四格双录 → 两格单录；确认变量与旧 state 文案函数删除；`pinProgressLine`；`pinDraftRefusal` 收窄；`writePins` confirm 复写；助记解锁框换六格；顶部/底部留白。
- 20 个 `*.lproj/Localizable.strings`：新副题键各 +1。
- `apps/ios/POPOPX Snapshots/PopopxDuressKeychainTests.swift`：+1 测（报障原对写入成功）。
- `docs/reports/ROUND_DURESS_KEYCHAIN_IOS.md`：本轮记录 + 上轮报告域名字面量脱敏。
