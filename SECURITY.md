# Security policy / 安全政策

[English](#english) · [中文](#安全政策)

## English

### Supported versions

The current release line **1.2.x** receives security fixes. The `master` branch is where fixes land
first; a build older than the current 1.2.x release is not supported, and the practical fix for a
reported issue in an older build is to update.

### Reporting a vulnerability

Write to **security@popopx.chat**. This is a private channel read by the operator of this fork.

- Do **not** open a public issue with vulnerability details.
- Describe the affected version (`Settings → Version and updates` shows it), the platform, the steps
  to reproduce, and the impact you believe it has. If a proof of concept is safe to share, include it.
- **Encryption:** no long-lived OpenPGP key is published yet. Send a first message that contains no
  exploit details and ask for a key; an encrypted channel is arranged before details change hands. If
  you already hold a key you trust for this project, say so and use it.
- **Delivery is not yet verifiable.** As of 2026-12-01 the domain publishes no MX record, so a message
  can be lost silently. If no acknowledgement arrives within 48 hours, assume it was lost: retry, or
  open an issue that asks for a private channel **without** any vulnerability details.

### What to expect

| Step | Target |
|---|---|
| Acknowledgement of your report | within **48 hours** |
| Initial assessment (severity, affected versions, next steps) | within **7 days** |
| Fix or a written plan with a timeline | coordinated with you after the assessment |

We will keep you informed of progress, credit you in the release notes unless you prefer otherwise, and
agree on a disclosure date with you. Please give us the agreed window before publishing.

### Scope

In scope: the code in this repository, the iOS and Android builds it produces, and the relays this
project operates.

Out of scope: the protocol design inherited from the upstream project (report it to upstream as well
if you wish — we coordinate where a fix belongs to both), third-party services (App Store, Google
Play, network operators), social engineering, and denial-of-service testing against production hosts.

### Safe harbour

We will not pursue legal action for good-faith research that stays within scope, avoids privacy
violations and service disruption, and gives us a reasonable window to fix the issue before public
disclosure. There is no bug bounty.

## 安全政策

[English](#english) · 中文

### 受支持的版本

当前发行线 **1.2.x** 接收安全修复；`master` 分支最先落地修复。早于当前 1.2.x 发行版的构建不受支持
——旧版本中报告的问题，实际修复方式就是升级。

### 报告漏洞

请写信至 **security@popopx.chat**。这是由本分支运营者阅读的私密渠道。

- **不要**在公开 issue 中披露漏洞细节。
- 请说明受影响的版本（`设置 → 版本与更新` 中可见）、平台、复现步骤以及你认为的影响；如果概念验证
  可以安全分享，请一并附上。
- **加密**：目前尚未公布长期 OpenPGP 公钥。请在第一封邮件中不要包含利用细节，并索取公钥；在细节
  交换之前会先建立加密信道。如果你已有可信的本项目公钥，请直接说明并使用。
- **投递尚不可验证。** 截至 2026-12-01，该域未发布 MX 记录，邮件可能静默丢失。若 48 小时内未收到
  确认，请视为丢失：重发，或开一个**不含任何漏洞细节**的 issue 请求私密渠道。

### 响应时效

| 环节 | 目标 |
|---|---|
| 确认收到报告 | **48 小时**内 |
| 初步评估（严重程度、受影响版本、下一步） | **7 天**内 |
| 修复，或带时间表的书面计划 | 评估后与你协调确定 |

我们会同步进展；除非你另有偏好，会在发行说明中致谢，并与你商定披露日期。公开之前请给我们约定的
处置窗口。

### 范围

范围内：本仓库的代码、由其构建的 iOS 与 Android 应用，以及本项目运营的中继。

范围外：继承自上游项目的协议设计（如愿意可同时报告给上游——修复归属双方的会协同处理）、第三方服务
（App Store、Google Play、网络运营商）、社会工程，以及针对生产主机的拒绝服务测试。

### 安全港

对于善意研究，只要在范围内、不侵犯隐私、不中断服务，并在公开披露前给我们合理的修复窗口，我们不会
采取法律行动。本项目没有漏洞赏金。
