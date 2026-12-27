# 方向三交接文档（致 DSH）：小 D「手机版 Skydive」混合链路实施指南

> 交接时间：2026-12-23
> 工程根目录：`D:\gemini\DeskPetAgent`（仅在此目录内开发，**勿触碰外层 `D:\gemini`**）
> 当前已验基线：`master` commit `0275d15`（`0.5.0-phase2-r4` / `versionCode = 8` / Room `v4`）
> 测试真机：`Xiaomi 18 Pro`（Android 17 / API 37 / HyperOS / `arm64-v8a`，ADB 序列号 `<DEVICE_SERIAL>`）

---

## 1. 当前已验证基线与环境工具（直接复用）

### 1.1 基线验收快照（`0275d15`，全绿可复现）
- **唯一可复现 Debug APK**（两次 `assembleDebug --rerun-tasks` 与真机逐字节一致）：
  - 路径：`app/build/outputs/apk/debug/app-debug.apk`
  - 大小：`88,617,324 B`（`84.51 MiB`）
  - SHA-256：`387E4EA4DDC18A2B84D4FC2F7FB96EDC7E3233A8B2E7A86346CEC0BDF303721B`
- **Release R8 APK**（`isMinifyEnabled = true` / `isShrinkResources = true` + `lintVitalRelease` 通过）：
  - 路径：`app/build/outputs/apk/release/app-release-unsigned.apk`
  - 大小：`58,311,421 B`，SHA-256：`2527364F57AD4A8D0F86650D659E3B6433BC7B9EBD21133088811982AB2508C7`
- **自动化验证**：
  - JVM 单测：**65/65** 通过
  - `lintDebug`：**0 error / 49 warning**
  - 真机 5 项仪器测试（`am instrument`）：**5/5** 通过（`1.559s`：`XiaoDDatabaseMigrationTest` 2 项 + `SherpaOfflinePipelineInstrumentedTest` 3 项），已清理 `com.xiaod.agent.test`
  - 真机语音生命周期探针（`build/voice-device-evidence/20261223-213507`）：`byte_identical=True`、`standby_triggered_by_ui=True`、撤权即停转红、熄屏转琥珀停采、解锁自动复采全通
  - UI 定稿亮点：已根治侧栏快滑负圆角闪退、恢复双向 1:1 侧栏滑动、侧栏接入 Muse 风格「空间与工具（缓存与用量 / 执行轨迹 / 实验室）」聚合区

### 1.2 本机工具与踩坑备忘
- **Gradle 9.3.1 可执行文件**（优先直接调用，避免 wrapper 联网卡死）：
  `%USERPROFILE%\.gradle\wrapper\dists\gradle-9.3.1-all\9ot9r568e8zfvvd4mn8rbu1j0\gradle-9.3.1\bin\gradle.bat`（建议带 `--max-workers=2`）
- **ADB**：`E:\android-sdk\platform-tools\adb.exe`（设备 `<DEVICE_SERIAL>`）
- **仪器测试防 HyperOS 卸载弹窗**：使用 `gradle.bat assembleDebugAndroidTest --max-workers=2` + `adb install -r` 主包与测试包 + `adb shell am instrument -w com.xiaod.agent.test/androidx.test.runner.AndroidJUnitRunner`，测完执行 `adb uninstall com.xiaod.agent.test`。
- **语音留证脚本须用 `pwsh`（PowerShell 7）运行**：`.\tools\verify-voice-device.ps1 -Serial <DEVICE_SERIAL> -AdbPath E:\android-sdk\platform-tools\adb.exe -NonInteractive`（Windows PowerShell 5.1 下 `$ErrorActionPreference = "Stop"` 会把 `adb pull` 的 stderr 进度误判为终止异常）。
- **未跟踪的历史审计/参考文件保留即可**（勿误提交进功能 commit）：`AUDIT_*.md`、`UI_POLISH_PLAN.md`、`README.md`、`LICENSE`、`.github/`。

---

## 2. 必须守住的产品与安全红线（开发方向三严禁破坏）

1. **外部写入 / 跨 App 切换仅支持手动点击确认，严禁任何语音识别触发确认**：
   - `ActionSource.VOICE.allowsConfirmation == false`，`VoiceConfirmationGate` 无条件拒绝语音确认；
   - 语音只允许**发起任务**与**随时急停/取消**，绝不允许确认发送/提交；
   - `InlineToolConfirmationCard` 必须完整展示目标与正文（不得折叠隐藏待执行载荷）。
2. **`uncertainRecovery` 与幂等台账不变量**：
   - 所有真实外部动作（如发微信）必须绑定稳定 `actionId + toolCallId + actionFingerprint` 落 `execution_ledger`；
   - 崩溃/中断在 `STARTED / UNKNOWN` 态恢复时必须走 `uncertainRecovery = true` 的人工核对/中止分支，永不自动重放。
   - 如需修改 Room 表结构，必须升级 `version`、编写 `Migration`、导出 `app/schemas/.../<ver>.json` 并补真机迁移仪器测试。
3. **付款页 / 密码页 / 生物识别绝对人工接管（R2 红线）**：
   - 购物或财务流程到达付款页、密码键盘或 `FLAG_SECURE` 受保护界面时，立即中止自动化、禁止截屏上报并交还用户手动完成。
4. **隐私与权限边界**：
   - 端侧离线语音继续保留 `libs/sherpa-onnx.aar`（仅 `arm64-v8a`，禁止回退云端 `SpeechRecognizer`）；
   - **不申请 `SYSTEM_ALERT_WINDOW` 备用悬浮超级岛**；日常进度与急停继续走原生澎湃超级岛 + 通知栏，若需 Dry-Run 落点高亮标注，使用无障碍服务自带的 `WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY`（`FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE`）；
   - 输入框麦克风无障碍文案保持包含 `点按直接说话`（兼容 `tools/verify-voice-device.ps1`）。

---

## 3. 方向三总体架构：FlashCUA × Freefall × Freedive 混合链路

结合用户拍板方向——融合 **FlashCUA**（紧凑动作流 + 流水线）、**`walidboulanouar/freefall`**（双层快慢脑 + 端侧隐私遮罩 + Dry-Run）与 **`LarryWg/freedive`**（Android 无障碍编号树 + 视觉兜底 + 屏上标注），并在模型层**全面采用国内低门槛/免费方案**（无需 Google \$30 充值门槛）。

### 3.1 模型与成本分层（国内免门槛双引擎配置）

| 角色 | 推荐模型 / 接入方式 | 用途与成本说明 |
| :--- | :--- | :--- |
| **L0 端侧零延迟路由** | 纯本地 Kotlin 规则（0ms，0 Token） | 「打开美团」「打开京东」直查 `PackageManager` 拉起；微信可用原生 `RemoteInput` 快捷回复直通。 |
| **L2 慢脑（规划 / 汇总 + 纯无障碍树默认执行）** | **用户已有 DeepSeek API Key**（沿用 `DeepSeekClient` 与稳定前缀 KV Cache） | 意图规划、跨 App 决策、最终结果汇总；80% 依赖无障碍树纯文本的手机操作可直接复用 DeepSeek，**0 新增充值**。 |
| **L1 快脑 / 视觉兜底（按需启用，OpenAI 兼容可切换）** | ① **智谱 `glm-4v-flash`**（`bigmodel.cn`，API 永久免费，首选零成本视觉兜底）<br>② **阿里云百炼 `qwen3-vl-flash` / `qwen3-vl-plus`**（新人 100 万免费额度，GUI 坐标定位强）<br>③ **火山方舟 豆包 Vision / UI-TARS**（按量低价，中文 App 定位准）<br>④ 自定义 OpenAI 兼容 Base URL + Key | 仅在无障碍树缺失（WebView / Canvas / 东方财富图表）或用户主动切换视觉快脑时调用；在设置页新增独立的「视觉 / 操控模型配置（可选）」与快捷预设，密钥同样走 `SecureKeyStore`（Android Keystore AES-GCM）加密保存与脱敏。 |
| **方向四预留（视频伴看实时音画流）** | 阿里云百炼 **`Qwen-Omni-Realtime`** 或 火山方舟 **`SeedRealtime 1.0`**（亦保留 Gemini Live 接口抽象） | 统一抽象 `RealtimeCompanionClient` 接口，后续方向四复用同一套 `MediaProjection` + `AndroidSecureMask` 采集管道。 |

### 3.2 三家核心机制落位清单

1. **取 FlashCUA 之长（低延迟协议与流水线）**：
   - **紧凑动作 DSL（类 RIL）**：在单步页面操控回合使用极简行协议替代冗长 JSON 包装（单步 4~8 tokens），例如：
     - `«tap#14»`（点击无障碍编号节点 `#14`）
     - `«tap@511,413»`（视觉兜底归一化坐标 `0..1000` 点击）
     - `«scroll!down,0.6»` / `«back»`
     - `«type#7!"吃过了"»`
     - `«read!"今日持仓盈亏 +1,284.50 元"»`
     - `«confirm!send_message|妈妈|吃过了»`（强制进 R1 手动确认）
     - `«handoff!payment_page»`（强制进 R2 真人接管）
   - **安全分级流式解析 & 预采样流水线**：仅 **R0 只读/页内导航动作** 允许在 UI 过渡动画期间异步预采下一版无障碍树并递增 `screenRevision`；遇到 **R1（外部写入/跨 App 切换）** 或 **R2（支付/密码）** 立即清空队列、冻结流水线。
2. **取 `walidboulanouar/freefall` 之长（双层快慢脑 + 隐私遮罩 + 干跑模式）**：
   - **`AndroidSecureMask`（端侧发包前硬拦截）**：
     - 树级脱敏：`isPassword == true`、命中密码/短信验证码/身份证/银行卡号规则的节点一律替换为 `[MASKED_SECRET]`；
     - 帧级遮罩：若启用视觉兜底截图，在编码前把敏感节点 `boundsInScreen` 涂黑；遇到 `FLAG_SECURE` 或支付页特征（微信支付、支付宝收银台、美团/京东收银台、密码键盘）直接判 **R2 交还真人**，不发图、不点击。
   - **Dry-Run 干跑预览模式**：默认在实验室/设置提供 `ExecutionMode.DRY_RUN` / `LIVE` 开关，干跑时仅用高亮圆环标出计划点击目标与动作文本，不执行真实手势，方便先验收规划准确度再切真点。
3. **取 `LarryWg/freedive` 之长（Android 原生无障碍 + 校验 + 屏上标注）**：
   - **`XiaoDAccessibilityService`**：提取压缩后的编号 UI 树（含 `packageName`、`screenRevision`、可交互节点 `#1..#N` 与 `bounds`），优先使用 `performAction(ACTION_CLICK / ACTION_SET_TEXT)`，无障碍点击无效时按归一化坐标走 `dispatchGesture`。
   - **执行前校验 + 执行后核对**：执行前核对当前 `packageName` 与 `screenRevision` 未跳变；执行后监听 `TYPE_WINDOW_STATE_CHANGED / TYPE_WINDOW_CONTENT_CHANGED` 稳定（或超时退让）再采下一状态，避免页面未加载完盲点。
   - **无障碍标注层**：通过 `TYPE_ACCESSIBILITY_OVERLAY` 绘制 400ms 非拦截点击落点高亮/干跑预览（**无需 `SYSTEM_ALERT_WINDOW`**）。

---

## 4. 建议代码目录与分步开发计划

建议在 `app/src/main/java/com/xiaod/agent/core/cua/` 下分 3 个清晰增量交付，**每步均需可独立编译、过 JVM 单测并在小米 18 Pro 真机验收**：

```text
app/src/main/java/com/xiaod/agent/core/cua/
├── CuaModels.kt                 # UiNodeItem / UiScreenSnapshot / ScreenRevision / RilAction / ActionRisk(R0/R1/R2) / ExecutionMode
├── RilActionParser.kt           # FlashCUA 紧凑 RIL 解析器（支持单行/多行流式解析、防注入与畸形兜底）
├── AndroidSecureMask.kt         # Freefall 端侧密码/验证码/卡号脱敏 + 支付页/敏感窗口 R2 识别 + Bitmap 涂黑
├── AppLauncherTool.kt           # L0 本地直达打开指定 App（美团、京东、微信、东方财富等映射与已安装校验）
├── XiaoDAccessibilityService.kt # Freedive 风格无障碍树压缩、编号映射、安全点击/输入/滑动与窗口稳定等待
├── GuideOverlayRenderer.kt      # TYPE_ACCESSIBILITY_OVERLAY 干跑/点击落点短时高亮（零 SYSTEM_ALERT_WINDOW）
├── WeChatReplyBridge.kt         # NotificationListener/RemoteInput 快捷回复优先 + 无障碍会话核对回退
├── ScreenProjectionCapture.kt   # MediaProjection 降采样 + 帧差按需视觉兜底（复用于方向四）
└── CuaPipelineExecutor.kt       # 统一接入 AgentEngine / DeepSeekAgentExecutor / Confirmation / ExecutionLedger
```

### Step 3.1：纯 Kotlin CUA 内核 + 多模型配置 + JVM 单测（无硬件依赖，先跑绿）
1. 实现 `CuaModels.kt`、`RilActionParser.kt`、`AndroidSecureMask.kt`、`AppLauncherTool.kt`（包名解析接口可单测）；
2. 在 `AppPreferences.kt` / `SecureKeyStore.kt` 与 `OverlaySheets.kt` 设置页新增可选「视觉 / 快脑模型配置」（支持预设：复用 DeepSeek 纯文本 / 智谱 `glm-4v-flash` / 阿里云百炼 `qwen3-vl-flash` / 火山方舟 / 自定义，凭据同样加密脱敏，切换 Base URL 沿用凭据指纹隔离规则）；
3. 补齐 JVM 单测（`RilActionParserTest`、`AndroidSecureMaskTest`、`CuaRiskGateTest`）：覆盖畸形指令、密码/验证码脱敏、付款页强制 R2、跨 App 切换与发消息强制 R1 手动确认、R0 动作 `screenRevision` 过期拦截。

### Step 3.2：无障碍服务 + 打开 App + 东方财富只读查询 + Dry-Run 真机验收
1. 注册 `XiaoDAccessibilityService`（`AndroidManifest.xml` + `res/xml/xiaod_accessibility_config.xml`），在设置页权限区增加「无障碍服务权限」状态行与小米 HyperOS **Android 13+「应用信息 → 允许受限设置」**引导提示；
2. 接入 `AppLauncherTool` 与 `GuideOverlayRenderer`（`TYPE_ACCESSIBILITY_OVERLAY`），在侧栏「空间与工具」新增「手机操控（干跑 / 实操）」状态入口（复用 Muse 风格侧栏）；
3. 小米 18 Pro 真机实测验收 [TASKS.md](file:///d:/gemini/DeskPetAgent/TASKS.md) 方向三场景：
   - 明确说「打开美团」或「打开京东」准确直达指定 App；
   - 任务中途需切换至未点名 App 时，先挂起确认卡征求手动同意后再跳转；
   - 东方财富实测：只读观察当前页面、步进导航并按页面原样读出今日持仓盈亏与口径；遇未登录/切页/读不清时如实说明并交还操作（严禁编造数字）。

### Step 3.3：微信回复闭环 + 购物付款页交还真人 + 全量回归
1. 实现 `WeChatReplyBridge`：优先检测可用原生 `RemoteInput` 快捷回复，不可用时清楚展示当前状态与可用入口并支持无障碍定位测试会话；
2. 严格执行「定位正确会话 → 复述收件人与完整正文 → 手动点击确认 → `execution_ledger` 去重只发一次 → 强杀中断不重放」；
3. 购物流程推进至任意付款/收银台页时触发 `AndroidSecureMask` R2 拦截，立即停止自动化并提示用户手动完成支付；
4. 运行全量回归：`assembleDebug` 双次 `--rerun-tasks` SHA-256 校验、JVM 单测、`lintDebug`、`assembleRelease` R8、真机仪器测试与 `verify-voice-device.ps1 -NonInteractive`，更新 `TASKS.md` 与 `REVIEW.md`。

---

## 5. 小米 HyperOS（Android 17）方向三真机开发提前避坑
1. **无障碍受限设置解锁**：侧载 Debug APK 在 HyperOS 上首次开启无障碍会被系统灰掉，须先进入「应用信息 → 右上角 `⋮` → 允许受限设置」，再回无障碍列表开启。请在设置页文案里明确给出这步指引。
2. **后台保活与进程中断**：无障碍服务若被系统关闭或用户锁屏，必须在 `onUnbind` / `onInterrupt` / `ACTION_SCREEN_OFF` 立即终止 `CuaPipelineExecutor` 活跃循环并落安全状态，禁止空转。
3. **微信 / 东方财富控件树差异**：部分列表或图表节点可能缺少 `text` 而把信息放在 `contentDescription` 或子节点里，树压缩器需同时采集 `text`、`contentDescription`、`viewIdResourceName`（去包名前缀）、`clickable/scrollable/editable` 与 `boundsInScreen`。
4. **不要破坏现有语音与 UI 验收点**：方向三完成后，须确保方向一（双动作确认、强杀恢复、缓存统计）与方向二（离线 Sherpa 唤醒、输入栏免唤醒直录、手动确认边界、侧栏双向滑动）全部无回归。
