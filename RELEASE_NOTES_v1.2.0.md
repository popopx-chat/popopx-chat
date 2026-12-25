# POPOPX Chat 1.2.0 Release Notes — 2026-12-25

## 中文

POPOPX Chat 1.2.0 是 iOS 与 Android 同步发布的正式版本：iOS `1.2.0 (Build 124)`，Android `1.2.0 (Version Code 394)`。

### 双端核心亮点

- **安全通信与本地优先**：端到端加密消息、群组与频道，聊天数据本地加密存储；支持二维码设备关联与端到端加密的跨设备同步。
- **蓝牙 Mesh 与匿名盲中继**：支持近距离离线聊天、多跳转发、离线发送队列与送达/已读状态，并在 BLE 与在线通道之间去重；蓝牙 Mesh 默认关闭，开启后自动联动匿名盲中继（显式关闭选项保持不变）。
- **频道与 Discover**：频道内容、分类与帮助入口支持本地化展示，完善频道创建、订阅者信息与邀请链接体验；邀请链接在聊天和预览中显示为连接卡片。
- **隐私与安全工具**：应用锁与生物识别、胁迫 PIN/紧急擦除、安全查看器、截屏防护，以及本地数据库加密。
- **界面与无障碍**：统一 POPOPX 视觉与引导流程，支持大屏与折叠屏自适应布局、Dynamic Type 语义字体（iOS），并完善阿拉伯语（RTL）、韩语、巴西葡萄牙语等本地化。
- **本地智能助手**：支持设备端/局域网模型路由与逐会话回复草稿，模型输出在发送前经过安全过滤。

### iOS 1.2.0 (Build 124)

- 引导页加入分步操作指引，修复首次启动与引导流程可能卡住的问题。
- 修复数据库备份恢复流程；重新点击 Messages 标签可滚动到未读消息；链接卡片显示联系人昵称。
- 频道页面与服务端下发的频道标题/内容完成本地化，修复频道创建的超时保护、中继配置显示与订阅者数量显示。
- 修复六节点联合测试发现的 Mesh/盲中继缺陷：身份绑定、中继联系人清理、回复路由、合成收件箱已读状态与送达回执持久化。
- 修复聊天输入光标回跳、准备连接重试、连接超时重试、iPad 分享面板锚点，以及频道创建过程中的中继配置显示问题。
- 采用语义字体以支持 Dynamic Type，补齐 App Store 隐私清单、健康数据只读用途说明、UGC 条款与权限文案。
- 新增 App Store 校验所需的健康数据只读用途说明。

### Android 1.2.0 (Version Code 394)

- 完成与 iOS 对齐的五栏主界面、引导页手势指引、未读消息标签滚动、邀请链接卡片与设置下拉框。
- 本地化 Discover 频道内容/分类、帮助入口与服务目录；新增 FOSS 更新器，并在请求受限时优雅降级。
- 完善蓝牙 Mesh 与匿名盲中继：默认关闭、开启联动、反向桥接、离线发送与跳过在线重发、状态持久化、跨设备去重与跨端六节点验证。
- 修复延迟的 Mesh 会话重握手、陈旧中继联系人清理、回复载体路由、桥接 ACK 持久化、在线/离线双路径消息写入本地账本与持久化。
- 修复设置下拉框、标签栏与详情页细节、助手折叠，以及 Discover/E2E 本地化。
- 发布构建强制拒绝 testOnly 的 Release APK，确保正式包不携带 `android:testOnly` 或 `android:debuggable`。

### Android 正式签名 APK

| 项目 | 值 |
| --- | --- |
| 文件 | `POPOPX-v1.2.0-arm64-release-signed.apk` |
| 架构 / 风味 | arm64-v8a，FOSS |
| 文件大小 | `312,983,190` 字节 |
| SHA-256 | `9159ca2680c6a10bad67949295995f4d52fb394a154060a83247b9e6f18efbff` |
| 签名验证 | V1 + V2 + V3 均通过 |
| Manifest | `android:testOnly` 与 `android:debuggable` 均不存在 |

### 升级说明

- 版本号：iOS `1.2.0 (124)`，Android `1.2.0 (394)`。
- 完整工程变更与验证记录见仓库 `CHANGELOG.md`。

---

## English

POPOPX Chat 1.2.0 is the synchronized production release for iOS and Android: iOS `1.2.0 (Build 124)` and Android `1.2.0 (Version Code 394)`.

### Shared highlights

- **Secure messaging, local-first**: end-to-end encrypted messages, groups, and channels with encrypted local storage; QR device linking and end-to-end encrypted cross-device sync.
- **Bluetooth mesh and anonymous blind relay**: nearby offline messaging, multi-hop forwarding, queued offline sends, delivery/read states, and deduplication across BLE and online paths. Bluetooth mesh is off by default; enabling mesh links the anonymous blind relay unless explicitly opted out.
- **Channels and Discover**: localized channel content, categories, and help entries; improved channel creation, subscriber info, and invitation link cards in chats and previews.
- **Privacy and safety tools**: app lock and biometrics, duress PIN / panic wipe, secure viewer, screen-capture protection, and encrypted local database storage.
- **Interface and accessibility**: unified POPOPX visuals and onboarding; adaptive layouts for large and foldable screens; Dynamic Type semantic fonts on iOS; expanded localization including Arabic (RTL), Korean, and Brazilian Portuguese.
- **On-device assistant**: on-device/LAN model routing with per-conversation reply drafts; model output is safety-filtered before sending.

### iOS 1.2.0 (Build 124)

- Added step-by-step onboarding guidance and fixed hangs in first launch and onboarding completion.
- Fixed database backup/restore; re-tapping Messages scrolls to unread messages; link cards show contact nicknames.
- Localized channel titles/content and subscriber counts; fixed channel creation timeout fencing, relay configuration visibility, and subscriber count display.
- Fixed six-node mesh/blind-relay defects: identity binding, relay-contact cleanup, reply routing, synthetic inbox read state, and delivery-receipt persistence across restarts.
- Fixed composer caret jumps, prepared-connect retries, connect timeout retries, iPad share-sheet anchoring, and stale relay configuration during channel creation.
- Adopted Dynamic Type semantic fonts and completed App Store compliance updates: privacy manifest, Health read-only usage description, UGC terms, permission copy, and What's New.
- Added the read-only health usage description required by App Store validation.

### Android 1.2.0 (Version Code 394)

- Completed the iOS-aligned five-tab shell, onboarding hand guides, unread-tab scrolling, invite link cards, and settings dropdowns.
- Localized Discover channel content/categories, help links, and service catalog; added the FOSS updater with graceful degradation on rate limits.
- Hardened Bluetooth mesh and anonymous blind relay: off by default, linked when enabled, reverse bridge, queued offline sends, skipping online resend after BLE handoff, persistent state, cross-device dedup, and cross-platform six-node validation.
- Fixed delayed mesh session rehandshake, stale relay-contact cleanup, reply carrier routing, bridged ACK persistence, and ledger persistence for online/offline dual-path messages.
- Fixed settings dropdowns, tab bar and detail-page polish, assistant folding, and Discover/E2E localization.
- Release builds now reject testOnly APKs, ensuring signed release artifacts carry neither `android:testOnly` nor `android:debuggable`.

### Signed Android APK

| Item | Value |
| --- | --- |
| File | `POPOPX-v1.2.0-arm64-release-signed.apk` |
| ABI / flavor | arm64-v8a, FOSS |
| Size | `312,983,190` bytes |
| SHA-256 | `9159ca2680c6a10bad67949295995f4d52fb394a154060a83247b9e6f18efbff` |
| Signature verification | V1 + V2 + V3 all passed |
| Manifest | Neither `android:testOnly` nor `android:debuggable` is present |

### Upgrade notes

- Versions: iOS `1.2.0 (124)`, Android `1.2.0 (394)`.
- See `CHANGELOG.md` for the full engineering history and verification record.
