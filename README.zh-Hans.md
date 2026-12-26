[English](./README.md) | 简体中文

# POPOPX

### **私密加密消息与智能连接**

**自由连接 · 私密沟通 · 智能协作**

*端侧私密加密消息与智能连接枢纽。*

> POPOPX 不只是提供连接工具，而是建立一个让人、AI、Agent、设备和服务能够安全连接、自由协作的开放生态。

**POPOPX Chat** 是这个平台的通讯客户端：一个 AGPL-3.0-only、无需许可的 messenger，**没有全局用户身份**
——没有手机号、没有邮箱、没有需要注册的账号，也没有任何东西把你的联系人绑定到某方运营的目录上。
消息经由单向队列传输，中继服务器被配置为不存储任何资料、也看不到任何会话内容。

## 核心能力

1. **个人设备算力连接（Mac Node）。** 通过签名二维码把手机与自己的 Mac 配对，并建立一条加密的零云端通道：
   你选定的会话是命令唯一的通路，高风险操作必须等到显式 approve / snooze 决定之后，Mac 才会执行
   （`apps/ios/Shared/Features/Discover/MacNodePairingSheet.swift`、
   `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Node/`）。
2. **Cabin 离线近场蓝牙多跳连接。** 在没有蜂窝网络——包括飞行模式——的情况下发现附近设备并建立加密直连；
   网络恢复后，同一段会话会自动切回 SMP 队列
   （`apps/ios/Shared/Features/Cabin/PopopxCabinView.swift`、
   `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Router/PopopxMessageRouter.swift`）。
3. **隐私日程协商连接。** 在加密会话内交换脱敏的空闲 / 忙碌时间槽，而不是把日历整份交出去；提案确认后生成
   签名回执，并由应用通过 EventKit 把行程写入系统日历
   （`apps/ios/Shared/Features/ChatRoom/PopopxInputBar.swift`、
   `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Schedule/PopopxScheduleWire.swift`）。
4. **自托管智能体与服务生态连接。** **POPOPX Bot Studio** 让你在自控服务器上运行自己的 bot，**POPOPX
   Service Suite** 承载服务账号与频道生态——两者都是下面的官方门户。
5. **零账号身份与硬件级防窥安全。** 默认启用后量子混合加密——每一次棘轮推进都把 `sntrup761` 与 X25519
   组合使用。阅后即焚、生物识别锁、胁迫擦除与恐慌擦除（Panic Wipe）均为内置能力，图片、视频与 PDF 离开
   设备前会剥离 EXIF / GPS 元数据。
6. **C11 嵌入式 SDK（PECS）。** 一个面向可选外置硬件的小型 C11 核心与 PECS Mobile Profile，提供 UART 与
   BLE GATT 参考传输及示例固件目标。目前只完成协议与主机/编译层验证，硬件联调尚未进行
   （`apps/ios/Vendor/PopopxPECSCore/`、`docs/embedded/`）。

## 官方生态门户

| 门户 | 地址 | 它是什么 |
|---|---|---|
| POPOPX | `https://popopx.chat/` | 旗舰主站：本平台、本仓库、各项政策 |
| Mac Node | `https://node.popopx.chat/` | 在你自己的 Mac 上自托管服务器集群 |
| Service Suite | `https://mp.popopx.chat/` | 服务账号与频道生态 |
| Bot Studio | `https://bot.popopx.chat/` | 在你自己控制的服务器上运行你自己的 bot |
| Embedded | `https://embedded.popopx.chat/` | POPOPX Embedded：PECS C11 SDK 文档与主机验证试点（硬件联调待完成） |
| 安全 | `https://popopx.chat/security` | 安全与隐私证据页 |
| 状态 | `https://status.popopx.chat/` | 实时服务状态 |

这张表是入口目录，不是测量记录：可达性会变化，实时状态以状态页为准。

## 与上游的关系

本项目**派生自 [SimpleX Chat](https://github.com/simplex-chat/simplex-chat)**，并由 **POPOPX 独立运营**
——不同的分发方、自己的基础设施、自己的发布与支持渠道。协议、密码学与核心实现是上游的工作；
[NOTICE](./NOTICE) 列出任何构建都必须保留的署名，[FORK.md](./FORK.md) 记录本 fork 在其之上做的每一处改动。

应用只预设 **POPOPX 自己的 `example.invalid` 集群**。上游与第三方中继地址已从预设列表中移除，而应用展示给你的
运营方条目就是 POPOPX 自己的：

```haskell
tradeName = "POPOPX Chat", legalName = Just "POPOPX",
serverDomains = ["example.invalid"], conditionsAcceptance = CARequired Nothing
```

这是一个刻意的取舍，说清楚：在这个构建上，**针对被移除的中继创建的短链接不再可解析**。你换来的是
一次全新安装只与一个运营方通信——同意页面上写名的那一个，此外没有别的。

**与上游 SimpleX 的互通说明。** 由于上游默认中继预设已被移除，且 POPOPX 的品牌与路由标识（运营方展示名、
bundle/application id、链接域名与预设端点）相互独立，旧的 SimpleX 第三方中继短链接**不在本构建的默认解析
范围内**：针对被移除的 SimpleX 中继创建的链接没有默认可解析的预置项，不会像在 upstream 构建上那样直接打开。
仍可通过在设置中显式配置兼容中继来连接。

**当前发布状态（2026-12-27）。** iOS 源码为 `1.2.0`，`CURRENT_PROJECT_VERSION = 125`
（`MARKETING_VERSION` / `CURRENT_PROJECT_VERSION` 位于 `apps/ios/POPOPX.xcodeproj/project.pbxproj`）；
iOS `1.2.0 (Build 125)` 已提交 App Store Review，商店记录目前仍无法解析，因此未公开发布商店链接。Android
`1.2.0 (versionCode 394)` 的正式签名 arm64-v8a APK 已在 `https://popopx.chat/download/` 提供
（`313,056,862` 字节；SHA-256
`e72c1c00c5af551c379b6242be83fc2d718c82ebd236b3523e287aee3b788e9c`），v2/v3 签名验证通过，且不含
`android:debuggable` 与 `android:testOnly`。GitHub Release 仍附带较早的 debug 签名 Android APK，它不是
官方正式签名包。Haskell 核心为 **7.1.2.0**（`popopx-chat.cabal:8`）。

## 连接如何工作

### 身份模型

- **没有全局 ID。** 你的 POPOPX 地址是指向某个中继上某个队列的链接，不是数据表里的一行。整个代码库里
  没有任何注册请求——没有 `createAccount`，没有短信或邮箱验证。
- **不绑定手机号或邮箱。** 应用中没有任何东西采集二者；在 iOS 上通讯录从不被读取
  （`CNContactStore` 与 `NSContactsUsageDescription` 都不出现在 target 中）。
- **每个会话一个新地址**是设计本身，不是一个选项：同一个 profile 可以持有多个地址，而对方永远只看得见
  某个会话最初使用的那一个。
- **服务器上没有联系人图谱。** 持有队列 A 的中继不会知道队列 A 与队列 B 属于同一个用户。

### 传输层：单向队列，默认后量子

传输层是 SMP：你创建的队列由发送方写入、只由你读取，因此建立连接既不需要发现地址，也不需要同步握手。
中继持有的全部内容都是密文，而保护它的棘轮是你自己的：一个 double ratchet，其 DH 步骤
**默认就是后量子混合**——`sntrup761` 在每一次棘轮推进中与 X25519 组合使用（`PQSupportOn` 是
`src/Popopx/Chat/Library/Internal.hs` 与 `src/Popopx/Chat/Library/Commands.hs` 中的默认值）。该原语从被
固定版本的 `popopxmq` 依赖中无条件编译进来，因此不依赖任何构建开关。这类后量子加密是上游的协议设计，
本 fork 继承它；上面引用的证据是我们自己的。

### 传输层能力分层与边界

这些是彼此独立的传输层，不能把「蓝牙」或「射频」混为一谈：

| 层级 | 路径与范围 | 本仓库中的实现 | 默认状态 | 边界 |
|---|---|---|---|---|
| 互联网 SMP 队列 | 通过已配置中继（可经用户自备 Tor/SOCKS 代理）的单向存储转发队列 | 上游 SMP 协议及 POPOPX 自己的中继预设（`src/Popopx/Chat/Operators/Presets.hs`） | 配置中继后用于普通聊天 | 需要可达中继；中继只持有队列密文；不是点对点直连，也不是离线路径 |
| 手机间近场 Cabin BLE | 附近手机之间的蓝牙 LE 直连，支持多跳转发 | iOS MeshKit 与 Android `PopopxDirectMeshChat` / 桥接、`Noise_XX_25519`、共享去重 | 可选开启；kill-switch 默认 **关闭** | 仅限近场短距连接——不是跨距离的蜂窝/互联网替代，也不是 LoRa 等远距射频 |
| 可选外置硬件适配 | 手机/SDK 通过设备自身链路连接外置设备；PECS 参考传输为 UART 与 BLE GATT | PECS C11 SDK（`docs/embedded/`、`apps/ios/Vendor/PopopxPECSCore/`、`https://embedded.popopx.chat/`）与示例固件目标（ESP32-S3、Zephyr nRF52、STM32F407/H563、RP2040） | 可选；不属于普通聊天路径 | 不是射频协议栈：仓库不附带 Meshtastic 协议实现或 LoRa 适配器；LoRa / Meshtastic 类链路需由集成方自行提供自定义适配器。硬件联调尚未完成，所有硬件声明均为 **NOT RUN**（`docs/embedded/known-limitations.md`） |

### 不依赖推送服务的离线投递

消息会存储在中继队列上直到应用取走它，因此投递不依赖推送服务是否成功。Apple 与 Google 的通知通道只用于
*唤醒*应用，而唤醒包携带的是加密元数据——见 [Privacy](./PRIVACY.md)。

### 一个联系人的两条通道，包含蓝牙

本节只描述手机侧的两条路径（SMP 与近场 Cabin BLE）；可选外置硬件适配是独立的，见上方传输层分层表。

当对端可以经多条路径到达时，`PopopxMessageRouter` 会发布 `.dualChannel` 状态
（`apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Router/PopopxMessageRouter.swift`），其背后的 central 与
peripheral GATT 角色由 `PopopxBLETransport.swift` 实现，并在 `apps/ios/POPOPX--iOS--Info.plist` 中声明了
`bluetooth-central` / `bluetooth-peripheral` 后台模式。当 SMP 在线且该联系人已有活跃的 BLE Noise 直连会话时，
路由器会用同一个 `itemSharedMsgId` 并行发送无 bridge 的近场 BLE 伴随副本；接收端的共享消息去重账本
（`PopopxSharedMessageDeduplicator`）按 id 只记一次投递。这让一次会话在两部 iPhone 之间、完全没有任何
网络的情况下继续下去，并且与 Android 对称：`popopx-chat-android` 同样具备双通道伴随竞速
（`PopopxDirectMeshChat.sendDualPath`）与共享跨通道去重账本（`PopopxCrossChannelDedup`）。

这一段明确说明边界，不做过度承诺：

- **iOS 与 Android 双方**都实现了对称的双通道伴随竞速与共享账本去重；双通道 mesh 投递并非某一端独有。
- 它**是可选开启、且默认关闭**：还没有人做过决定时，kill-switch 持久化的值就是 `false`
  （`PopopxMeshKit/Sources/PopopxMeshUI/PopopxMeshKillSwitch.swift`），所以一个构建不会在你启用之前
  就开始广播。
- mesh 自己的握手是 `Noise_XX_25519`
  （`PopopxMeshKit/Sources/PopopxMeshKit/Crypto/PopopxNoiseXX.swift`）。那是 *mesh* 的传输层；
  SMP 连接使用协议自身的握手，不是 Noise。

### 媒体文件剥离元数据后才离开设备

在 iOS 上，图片、视频和 PDF 在附加之前会在本机重新编码，元数据字典被丢弃
（`apps/ios/Shared/Features/MediaCompression/PopopxMediaEngine.swift`；视频对应 `writer.metadata = []`，
PDF 逐页重绘且不带页面信息）。文档则改用 LZFSE 容器封装——它只缩小文件，不改动文件内容，所以预览里这种
情况标注为「已压缩」，绝不写成「已清除元数据」。

语音消息仍然绕开这条管线，动图 GIF 被分类器排除，在「文件」里选取的文档按原样复制——这三类都显示
「按原样发送」。Android 与桌面端没有等价实现。

### 通话

语音与视频通话跑在 WebRTC 上，本地渲染与信令都在本仓库。随包发布的 ICE 配置是纯 STUN；TURN 凭据不在本
仓库里：iOS 从 `Info.plist` 读取 `POPOPX_TURN_USERNAME` / `POPOPX_TURN_CREDENTIAL`，这两个值来自被 git
忽略的 `apps/ios/Local.xcconfig`；缺少该文件时应用宁可退回纯 STUN，也不会挂出一个无法认证的中继
（`apps/ios/Shared/Views/Call/WebRTCClient.swift`）。解析器一直都接受 `turn:` / `turns:` 条目，所以你在
设置里自己添加的服务器——或者自建 TURN——会以同样的方式生效（`Shared/Views/Call/WebRTC.swift`）。

### Tor 与代理

任何客户端都不随带 Tor。每个预设端点的 `.onion` 那一半意味着应用*可以*指向隐藏服务地址而不是公网主机，
而在 iOS 上 `Shared/Views/UserSettings/NetworkAndServers/AdvancedNetworkSettings.swift` 暴露了一个 SOCKS5
开关加一个 `.onion` 偏好开关，以 `socksProxy` 形式接通（`apps/ios/POPOPXChat/AppGroup.swift`）。**那个开关
需要你自己提供的代理**，而且默认关闭——所以在移动端，针对被攻破的中继保护 IP 是一件你需要自己配置的事，
不是一个构建替你做好的事。CLI 有对应的选项（`src/Popopx/Chat/Options.hs`）。

### 胁迫抹除

这是两个互不相同的功能，因为它们摧毁的东西不同：

- **胁迫口令**（`Shared/Features/AntiTheftDuress/PopopxDuressAuthManager.swift`）关闭会话、清除 mesh 身份、
  删除数据库、备份、导出、壁纸与存储的数据库口令（`apps/ios/POPOPXChat/FileUtils.swift`），移除
  app/胁迫/助记词三类 Keychain 条目，然后重建一个全新的 profile。
- **恐慌擦除**（`PopopxMeView.swift` 中的红色行，或三连点品牌标记）是 mesh 的两遍覆写。在 iOS 应用里它以
  `applicationDatabaseURL: nil` 构造（`Shared/Model/POPOPXAPI.swift`），因此它清除的是 mesh 密钥、无线电
  状态与 mesh 记录，以及两份媒体明文缓存，最后结束进程。它**不会**删除聊天数据库。请启用与你真正需要
  消失的东西相匹配的那一个。

## 自托管

应用预设的每一台服务器都能在设置中替换而无需重新构建，而你可以运行的二进制就是本项目自己运营的那批：
`node.popopx.chat/` 记录的是在你自己的 Mac 上做这件事。中继密钥是地址的一部分，因此切换中继意味着已有
联系人要换新地址——迁移一个活跃联系人之前，应该先读应用里的切换服务器流程。

## 可核验源码与发布校验

| 核验对象 | 源码或入口 |
|---|---|
| 上游导入点、协议/密码学继承与审计边界 | [`FORK.md`](./FORK.md) — 导入点 `db0768c21`；SMP 与双棘轮继承自上游；Trail of Bits v4.2 只覆盖上游 |
| 预设拓扑与生产主机脱敏 | `src/Popopx/Chat/Operators/Presets.hs`、`src/Popopx/Chat/Operators/PresetNodes.hs`、`src/Popopx/Chat.hs`（`presetDomains = []`）、`scripts/ci/check-no-prod-servers.sh` |
| 多通道路由与去重 | iOS `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Router/PopopxMessageRouter.swift` 与 `.../Route/PopopxMeshDeduplicator.swift`；Android `apps/multiplatform/common/src/commonMain/kotlin/chat/popopx/common/mesh/PopopxOfflineQueue.kt`（`PopopxMessageRouter`）与 `.../mesh/PopopxCrossChannelDedup.kt` |
| Cabin BLE、Noise 与 kill switch | `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Crypto/PopopxNoiseXX.swift`、`.../PopopxMeshUI/PopopxMeshKillSwitch.swift`、`apps/multiplatform/common/src/commonMain/kotlin/chat/popopx/common/mesh/PopopxDirectMeshChat.kt`、`.../mesh/PopopxMeshBridge.kt` |
| Mac Node 配对与本地计算 | `apps/ios/Shared/Features/Discover/MacNodePairingSheet.swift`、`apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Node/PopopxNodeFeedWire.swift`、`.../Node/PopopxNodeUpdateWire.swift`、`https://node.popopx.chat/` |
| 隐私日程协商 | `apps/ios/Shared/Features/ChatRoom/PopopxInputBar.swift`、`apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Schedule/PopopxScheduleWire.swift` |
| C11 嵌入式 SDK（PECS） | `apps/ios/Vendor/PopopxPECSCore/`（固定版本的 vendored 切片；完整 SDK 源码 `https://github.com/popopx-chat/popopx-embedded`）、`docs/embedded/README.md`、`docs/embedded/known-limitations.md`、`docs/HARDWARE_INTEROP_TEST_PLAN.md`、`https://embedded.popopx.chat/` |
| iOS 发布就绪检查 | `scripts/ios/verify-release-readiness.sh`（检查 `Local.xcconfig` 未被跟踪、TURN 凭据存在与版本一致；不是应用签名校验器） |
| Android 发布签名与签名校验 | `apps/multiplatform/android/build.gradle.kts`、`scripts/android/compress-and-sign-apk.sh`；用 `apksigner verify --min-sdk-version 26 --print-certs <apk>` 校验下载的 APK（预期证书 SHA-256 为 `d15c93a420a55b8cb5b445e0da454c6a9f653e458723f5c65b0c7329f4e0be35`） |
| 官方下载、字节数与 SHA-256 | `https://popopx.chat/download/` — Android `1.2.0` 正式签名 APK `POPOPX-v1.2.0-arm64-release-signed.apk`，`313,056,862` 字节，SHA-256 `e72c1c00c5af551c379b6242be83fc2d718c82ebd236b3523e287aee3b788e9c`；用 `sha256sum POPOPX-v1.2.0-arm64-release-signed.apk`（macOS：`shasum -a 256`）校验 |

## 从源码构建

### iOS：原生 Haskell 核心

Xcode 工程链接的静态库是用 Nix 交叉编译的。flake 属性是品牌化过的，所以目标是 `…:lib:popopx-chat`，
绝不是上游的属性名。下面两种写法都能实例化：

```bash
nix build '.#hydraJobs.aarch64-darwin."aarch64-darwin-ios:lib:popopx-chat"' \
  --extra-experimental-features "nix-command flakes" -o ./ios-core
# equivalent short form:
nix build '.#"aarch64-darwin-ios:lib:popopx-chat"' \
  --extra-experimental-features "nix-command flakes" -o ./ios-core
```

`flake.nix` 从一棵 `cleanGit` 树构建，所以**未提交的 Haskell 改动不会出现在产物里**——先提交再重建。
结果是 `pkg-ios-aarch64-swift-json.zip`；把五个 `.a` 文件解到 `apps/ios/Libraries/ios/`。

然后对齐归档文件的最低 OS 与应用的地板值。`scripts/ios/set-minos.py` 接受一个位置参数而非开关，并就地
修补每一个 `LC_BUILD_VERSION`：

```bash
python3 scripts/ios/set-minos.py 17.0 apps/ios/Libraries/ios/*.a
```

第二次运行它会报告 `written=0`，这就是该字段已经持有 17.0 的证明。跳过这一步会让 RTS 构建的成员保留
SDK 版本的戳记，链接器随之输出成千上万条 "built for newer iOS" 警告。

用一次不需要签名的构建来把关结果：

```bash
xcodebuild build -project apps/ios/POPOPX.xcodeproj -scheme "POPOPX (iOS)" \
  -destination 'generic/platform=iOS' ARCHS=arm64 CODE_SIGNING_ALLOWED=NO
```

模拟器构建（CI 使用这一形式）：

```bash
xcodebuild build -project apps/ios/POPOPX.xcodeproj -scheme "POPOPX (iOS)" \
  -configuration Debug -destination 'generic/platform=iOS Simulator' \
  -onlyUsePackageVersionsFromResolvedFile -skipPackagePluginValidation -skipMacroValidation \
  ARCHS=arm64 CODE_SIGNING_ALLOWED=NO
```

libraries 目录被 gitignore：让一次构建可复现的是这个 flake 加上这条命令，不是磁盘上的产物。

### 其他平台

Android、桌面与 CLI 都由本仓库中 `.github/workflows/` 里的工作流构建；`docs/CLI.md` 覆盖命令行客户端，
桌面 DMG 的配方在 `apps/multiplatform/README.md`。

## 隐私

**[PRIVACY.md](./PRIVACY.md)** 是 POPOPX 针对本应用与默认中继集群的策略：应用不采集什么、中继持有什么、
iOS 在磁盘上保护什么，以及这条 fork 无法超出 Apple 或一个自托管用户本身已经蕴含的边界在哪里。
**[PRIVACY-POPOPX.md](./PRIVACY-POPOPX.md)** 是配套记录——谁运营什么、哪段文本是上游的，以及每个论断
所依据的测量或文件。

## 安全漏洞联系

请把 POPOPX Chat 构建中的漏洞报告给 **chat@popopx.chat**。投递到该地址**未经验证**：`popopx.chat` 不发布
MX 记录，POPOPX 也没有为它发布 OpenPGP 公钥，因此除非你从别处提供一把密钥，一份报告会以明文传输。补齐
这个缺口——一条可用的邮件路由与一把公开密钥——是未完成的工作，不是已记录的能力。请**不要**把漏洞作为
GitHub issue 提交。

## 许可证

**代码、美术作品、名称。** 本软件的源代码以 GNU Affero General Public License 第 3 版（AGPLv3）授权——
见 [LICENSE](./LICENSE) 文件。本 fork 创作的美术作品自 2026-11-16 起携带同一份授权，或由接收方选择
CC0-1.0。名称不随这里任何东西而来：商标位于版权许可证之外。上游那一边两者又是另一回事：

- **上游（SimpleX Chat Ltd）**：SimpleX 与 SimpleX Chat 的名称、logo、相关品牌素材，以及应用与网站的图形
  资产（插画、图片、视觉设计等）不在本许可证覆盖范围内，其条款分别见
  [TRADEMARK](https://github.com/simplex-chat/simplex-chat/blob/stable/docs/TRADEMARK.md) 与
  [ASSETS_LICENSE](./assets/ASSETS_LICENSE.md) 两个文件。
- **POPOPX（本 fork）**：POPOPX 与 POPOPX Chat 的名称、字标、logo 以及由此衍生的图标，和 `popopx.chat`
  域名，都不因本文档而被授权给任何人，其条款见 [TRADEMARK-POPOPX](./TRADEMARK-POPOPX.md)。本 fork 创作的
  美术作品是授权而非保留的：[ASSETS_LICENSE](./ASSETS_LICENSE.md)。它只授权本 fork 自己画的那些——
  它不能、也不会释放该文件中列出的与上游一致的文件。

**如果你 fork 本仓库并分发它，请重新建立品牌。** 你保留 AGPLv3 赋予你的对代码的一切权利，并且自 2026-11-16
起对这条 fork 自己创作的美术作品享有同样的权利；你不能带走的是任一项目的名称，或上游的美术作品。所以你的
构建必须携带一个不同的名称以及它自己的字标、图标与标记——我们的其他图画你可以保留，但永远不能当作你自己
产品的身份。[NOTICE](./NOTICE) 列出必须保留的上游署名。
