# Android UI 规范（Glisse Liquid Glass 与六大核心流程）

本文件定义 Android 端（`apps/multiplatform`，Compose Multiplatform，目标 API 36）当前生效的界面与交互基线。所有新增控件、页面与流程必须遵守本文的层级、尺寸、状态与风味隔离约束；`desktopTest` 中的 `PopopxRoundUiContractTest` 与 `PopopxRawLinkRemovalTest` 把关键约束钉在源码级。

## 1. 根层级与导航

`chat.popopx.common.App` 的根 `Box` 从下到上固定为：

1. 主界面 `MainScreen()`：底部五 Tab（消息 / 联系人 / 厢语 Cabin / 发现 / 我）+ 独立页面返回栈。
2. Toast 宿主：`PopopxToastHost`，消费状态栏安全区。
3. 模态层 `ModalManager.shared.showCustomModal`：原生弹层统一走 `ModalView`，系统返回键与页面返回栈一致地关闭。
4. 高风险锁层 `PopopxAppLockOverlayHost()`：应用锁 / 防盗窃 / 胁迫 PIN 擦除链路，覆盖主界面、模态与 Toast。
5. 桌面会话独占锁 `DesktopSessionLockOverlay`：当 `PopopxDesktopSessionLock.isLocked(desktopSession)` 为真时置顶，吞掉 `BackHandler`，屏蔽全部聊天操作；显示桌面设备名、局域网端点、`mm:ss`（超一小时为 `h:mm:ss`）已连接时长与「断开连接」确认；确认后调用 `disconnectDesktop { ModalManager.closeAllModalsEverywhere() }`。

规则：

- 应用锁层必须高于模态层；桌面会话锁必须高于应用锁层且与普通交互互斥。
- 根 `Surface` 不直接铺满裁切内容：横向安全边距取 `WindowInsets.safeDrawing ∪ displayCutout ∪ waterfall ∪ mandatorySystemGestures` 再加最小 12dp 地板，并通过 `consumeWindowInsets` 向子层传递。
- 顶部栏消费 `statusBarsPadding()`；底部 Tab 栏消费 `WindowInsets.navigationBars.asPaddingValues()` 与 `windowInsetsBottomHeight(WindowInsets.navigationBars)`；聊天输入区消费 `.navigationBarsPadding()` 与 `.imePadding()`，避免目标 API 36 edge-to-edge 下内容被系统栏、切口、曲面 waterfall 或输入法遮挡。
- 厢语 Cabin 为全屏页面，进入后隐藏五 Tab 底栏。
- 防盗窃设置页与敏感会话/安全查看器保留 `WindowManager.LayoutParams.FLAG_SECURE`；`MainActivity` 按 `privacyProtectScreen.get()` 设置，运行时经 `androidApplyScreenProtection` 增删该标志；防盗窃设置页以 `DisposableEffect` 进入时强制开启、离开时恢复偏好。

## 2. Glisse Liquid Glass 视觉体系

主题令牌：

- 圆角：`PopopxRadiusCard = 16dp`，`PopopxRadiusControl = 12dp`，`PopopxRadiusChip = 8dp`，`PopopxRadiusSheet = 20dp`。
- 间距：`PopopxSpace { xxs=4, xs=8, s=12, m=16, l=24, xl=32, xxl=48 }`，页面 gutter 取 `m`。
- 尺寸：`PopopxSize.hitTarget = 48dp`，`PopopxSize.button = 48dp`，`PopopxSize.control = 44dp`，`hairline = 0.5dp`，`stroke = 1dp`，`focusRing = 1.5dp`。

材质层级（`PopopxGlassTier`）：`Clear` / `Regular` / `Tinted` / `Elevated`，每层提供亮/暗动态色值。`PopopxGlassStyle` 由填充、霜底 fallback、模糊半径、边缘高光、边线、阴影与 top-lit 标记组成，并暴露 `opaqueFill = fill.compositeOver(fallback)`，用于不能读取背板模糊的弹层/卡片以保证文字对比度。

Android 实现（`ui/glass/PopopxGlass.kt`）：

- 多层柔和阴影：`shadow(4.dp, ...)` + `shadow(16.dp, ...)`，颜色来自当前层 `style.shadow`。
- 实时背景模糊：`rememberGraphicsLayer()` + `Modifier.popopxGlassBackdrop(...)` 记录底栏背板，前景用 `renderEffect = BlurEffect(...)`；不支持的设备回退到 `style.fallback` + 半透明霜填色 + 边缘 rim，不丢内容也不阻塞主线程。
- 1dp 镜面发丝边：`popopxGlassRim` / `popopxGlassRimOverlay` 绘制 top-lit 高光边与描边。
- 非 Android（桌面基线）保留 `if (!appPlatform.isAndroid)` 旧材质常量，避免桌面基线漂移；新增视觉仅作用于 Android。

可复用原语（`ui/glass/PopopxGlisse.kt`）：

- `GlisseGlassCard`：默认 15dp 横向内边距、14dp 纵向内边距，承载玻璃卡片与业务内容。
- `CommerceSurface`：商业卡片统一容器，内部渲染 `GlisseGlassCard`。
- `GlissePillBadge`：胶囊状态/设备名徽章。
- `GlisseActionButton`：主操作按钮，`heightIn(min = PopopxSize.hitTarget)` 强制 48dp 热区。
- `glisseOpaqueSurface(tier)`：弹层等不透背板场景的实体化底色。

对比度与降级要求：正文与背景满足 WCAG AA；低端设备回退路径不得出现文字透底、丢阴影或帧率塌陷；`GlisseGlassCard` / `CommerceSurface` / `GlissePillBadge` / `GlisseActionButton` 为唯一标准入口，禁止在页面内复制一套近似样式。

## 3. 交互基线

- **48dp 热区**：所有 `IconButton` / `IconToggleButton`、图标按钮、箭头、关闭按钮与自定义可点图标控件热区均 ≥ 48dp × 48dp。`PopopxControls.kt` 中 `PopopxGhostButton` / `PopopxActionButton` / `PopopxChip` / `PopopxPickerRow` / `PopopxToggleRow` 等统一 `heightIn(min = PopopxSize.hitTarget)`；`SendMsgView` 的发送/实时消息按钮、`ChatItemView.GoToItemInnerButton` 均使用 48dp 令牌。视觉图形可在热区内保持 36dp/18dp 等尺寸，但可点布局不得小于 48dp。
- **同步单飞**：下单、兑换、连接授权、下载等有外部副作用的动作必须在首次指针事件内同步置忙并拦截重入，不以重组后状态代替同步栅栏。例如支付面板 `actionBusy` 对复制/跳转/结账全分支守卫；兑换页 `if (submitting.value) return`；商业连接 `Phase.Busy` 与 `confirming`；防盗窃写入 `if (busy) return`；商业服务断开 `busyDisconnectId` / `disconnectBusy`。
- **行内红条校验**：表单校验错误以错误图标 + 红色文字/红底条直接渲染在提交按钮正上方，而不是仅 Toast。示例：防盗窃 PIN 页 `AntiTheftCallout(feedback!!, danger = true)` 紧邻 `PopopxPrimaryButton`；兑换页 `inlineError` 红条紧邻 `SubmitButton`；商业连接失败条紧邻 `GlisseActionButton`。
- **阶段标签**：忙碌按钮通过 `loading` / 文案切换表达进行中；表单字段在忙碌期 `enabled = !busy`；失败后保留原因并可重试。

## 4. 双风味隔离

- `android/build.gradle.kts` 仅 `playImplementation("com.android.billingclient:billing:9.1.0")`（及 play 专属 GMS）引入 Play Billing；`foss` 不携带。
- `android/src/play` 的 `popopxBillingChannel()` 返回 `GOOGLE_PLAY`；`android/src/foss` 返回 `VOUCHER`。
- `PopopxMembershipViews.kt` 以 `val externalLane = admission.externalLane && channel == PopopxBillingChannel.VOUCHER` 统一判定：仅 voucher 外购通道渲染 BTCPay 两档续费卡（`PopopxBotTierCards`，SKU `badgeTiers = [BADGE_MONTHLY, BADGE_ANNUAL]`，1 个月 `1m` $6.99 / 12 个月 `12m` $49.99）与兑换码入口；Google Play 风味整组 BTCPay 续费卡隐藏。`BADGE_QUARTERLY`、`BADGE_LIFETIME` 与旧积分包仅保留旧订单解析兼容，不再展示为可购档位且本地无旧标价。
- 五语资源（`base / zh-rCN / ar / ko / pt-rBR`）不得出现「Google Play 商店不可用」或等义文案；`foss` 展示 BTCPay 续费与兑换，不得引导至 Play 商店。
- 隐私与后台：不新增未授权网络、隐私或后台采集；权限白名单与合并清单保持既有基线；`FLAG_SECURE` 仅用于安全页面。

## 5. 六大核心流程

1. **本机 AI 引擎**：Discover → AI 引擎以 Glisse 卡片展示模型，`MNN-Pocket-0.3B`（174,149,042 B，极速轻量推荐）固定排第一，其后 `Qwen3 1.7B`、`Qwen3 4B`；空闲模型高亮可点下载，下载中/失败保留失败原因与重试文案（`ai_engine_retry`）。聊天输入区「问本机助理」信息条使用 `PopopxWhisperBarCollapse` + `rememberSaveable(sessionKey, saver = ...)`，右下箭头可稳定折叠为单行玻璃胶囊，状态跨重组/旋转保持，仅用户显式点击展开；`ComposeView` 仅在非支付 bot 会话挂载。
2. **商业卡片与我的商业服务**：识别 `popopx://service/<id>?fp=<sha256>&channel=<token>&gateway=<url>`，URI 参数优先于本地配置（`gateway` 别名 `host` 归一化）；通过 `PopopxBusinessConnectSheet` 验证公钥指纹与 Ed25519 签名后确认落地。`PopopxBusinessCardUi` 经 `CommerceSurface` 渲染 `popopx.business.card.v1` 全部八类卡片：`merchant_profile` / `catalog_item` / `order_summary` / `booking_slot` / `quote_approval` / `ai_task_progress` / `after_sales_ticket` / `video_content`。合规硬闸：`digital_entitlement` / `ai_compute` / `video_content` 命中外部支付字段即拒（`compliance_external_payment`），动作端点只允许网关相对 `/api/v1/business/…`。视频号：`video_content` 卡（免费/付费封面、时长、锁定徽标）走 `PopopxTicketUrlResolver` 严格解析签名 `/h5/video/<id>?ticket=…` 播放器并在 `PopopxEcoWebView` 安全查看器内播放；付费视频以 `required_item_id` 加购解锁；订单状态 `pending_confirmation / confirmed / processing / fulfilled / cancelled / refunded` 本地化显示，`PopopxBusinessCardStatusPolicy` 在远端卡语义内容变化时清除旧提示（忙碌/签名重签同内容保留）。服务台自动刷新 mine / catalog / videos / orders；我 →「我的商业服务」聚合已连企业、已授权 scopes、我的订单，并支持一键断开/撤销（单飞守卫 + best-effort 网络调用，`disconnect` 携带 `reason=user_initiated` 并以 2xx 回执确认吊销后清空本地记录与密钥）。
3. **BTCPay 两档 + 订单请求卡 + 原生支付**：付费墙仅两档续费（1 个月 `1m` $6.99 / 12 个月 `12m` $49.99），旧 3 个月/终身与旧积分包订单保持解析兼容。外发订单请求 token `popopx://btcpay?kind=order…` 不在会话中裸露原始协议串，渲染 Glisse「订购请求」卡；入站 `POPOPX order created` 文本解析为「支付订单」卡（USD 金额 + BTC/Sats + 立即支付），并严格解析尾部可选 `POPOPX_ORDER_CARD <JSON>` 结构化块（`order_id / plan / amount_usd / currency / expires_at / order_uri / payment_channels` 与正文逐字段交叉校验，任何漂移整卡拒绝；无 JSON 的旧卡片原样兼容）。点击经 `ModalManager.start.showCustomModal` 打开原生支付面板：SHKeeper `payment_channels` 动态多币种页签（USDT-TRC20 / USDT-POLYGON / BTC / LTC 等，精确加密金额、收款地址、二维码 `qr_uri`、复制地址、外部钱包跳转 `LocalUriHandler`），旧 Lightning / on-chain 页签保留为无结构化通道回退，全部带 `actionBusy` 单飞并保留应用内结账；面板不轮询，入站签名回执（ECDSA P-256）自动激活账本并使状态原位翻转为「已完成支付 · 徽章已激活」。
4. **桌面 QR 配对 + 全屏独占锁**：全局扫码路由在 `PopopxScanRouter` 首先识别 `xrcp:` 桌面配对邀请（支持 `xrcp:/`、`#/?`、`user@host:port`、`v=` 形状），聊天列表与新建聊天入口均进入 `ConnectDesktopView` 握手流程；失败提示携带具名 Mac `IP:port`（`remoteCtrlAttemptedEndpoint` → `remote_ctrl_connection_stopped_desc_named`）。连接 `Connected` 后根层 `DesktopSessionLockOverlay` 全屏独占、吞 Back、显示设备名/端点/计时与断开确认。
5. **防盗窃双密码 + 12 词恢复助记词**：防盗窃 PIN 页「设置常规密码与胁迫密码」提交流程含校验、忙碌单飞、按钮禁用与行内红条；写入走六门链。助记词页进入时若未配置自动生成（不设门槛），支持查看/抄写网格、一键复制（`words.joinToString(" ")`）、隐藏与重新生成，均带忙碌防护与行内错误提示。
6. **消息首页干净闭环**：`POPOPX Config Service` / `popopx-sys-cfg` / `POPOPX System Config` 从消息列表、联系人「最近」条、A–Z 列表、服务账号区与选择器 100% 隐藏（保留后台静默接收与老设备自愈回填）；新账号冷启动同时展示「私密笔记（Private Notes）」与「新手引导卡片（Onboarding Guide）」，互不排他。

## 6. 规范审计与回归

- `PopopxRawLinkRemovalTest`：一次性邀请与长期卡片不暴露原始 `smp://` 折叠/按钮；已移除多语键在五语齐删且键集一致；无占位式「开发中/敬请期待/空 `onClick`」残留；五语占位符多重集完全一致且不含试用营销文案。
- `PopopxRoundUiContractTest`：钉住 Glisse 令牌/原语/降级、根层级顺序与安全区/FLAG_SECURE、双风味隔离与五语无 Play 不可用文案、生产 `IconButton` 48dp 扫描（配平衡括号扫描器正/负控）、单飞与行内错误位置、桌面配对入口与端点提示、六大流程关键接线、Cabin 组与离线屏。
- 既有套件覆盖：`PopopxMnnPocketModelTest`、`PopopxWhisperBarCollapseTest`、`PopopxMembershipLayoutSourceTest`、`PopopxBotCommerceTest`、`PopopxBusinessCardTest`、`PopopxBusinessLinkTest`、`PopopxBotInvoiceTest`、`PopopxScanRouterTest`、`PopopxDesktopSessionLockTest`、`PopopxAsyncActionGuardTest`、`PopopxAdaptiveInsetsTest`、`PopopxTabBarVisibilityTest`、`PopopxMeshOfflineParityTest`、`PopopxSysCfgVisibilityTest` 等。

终字节校验：全量 `:common:desktopTest --rerun` 零失败零错误；五门禁（smp-links、brand-clean、preset-domain-invariant、no-prod-servers、i18n-complete）5/5；`foss` 注入包需通过占位复原哈希、dex 新鲜度探针与零泄露门禁；`master` / `stable`、`v1.2.0` tag、`docs/embedded`、`apps/ios` 均不在本线改动范围内。
