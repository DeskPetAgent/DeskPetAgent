# 小 D 阶段目标与验收

按大方向交付。用户和 Gemini 自行拆分开发任务。每完成一个方向，可以把当前工程、可复现步骤或相关运行结果交给 Codex 验收。能直接检查的工程和设备由 Codex 按届时的授权和环境验证。

## 阶段总览（2026-12-25 最新状态）

- **方向一 + 方向二 + V1 稳定性 5 轮全代码审计（`b40c975`）**：已固化至 `master`（`33` 类 / `229` 单测、`lintDebug` `0` error / `6` warning、Release R8 通过、16KB 对齐通过；待真人现场补齐 `CODE_AUDIT_STANDARD.md` §6 S1–S8 视频同播开口终验）。
- **方向三 · Step 3.1 / Step 3.2 与跨机型通用 Skydive 阶段 A**：Step 3.1 纯 Kotlin CUA 内核与 Step 3.2 无障碍服务/真实执行/回合编排/东方财富只读已固化于 `master`（基线 `694a8fd`）；**跨机型通用 Skydive 阶段 A**（动态已装应用目录与 L0 歧义解析、`tap_text`/`nav`、统一 DeepSeek 大脑 `list_installed_apps`/`operate_phone` 接入与主对话操控态急停、8s 冷启动探针加固）已在本轮工作区实施，离线构建复验与真机验证分阶段记录（本轮未连真机）。
- **UI V2.1 + 方案 D 纯线条品牌 + Dots 客户端外壳 + 真机语音听写精修（`91f143e` + 本轮收口，已全量复验）**：
  - 方案 D 纯线条矢量全量替换旧位图、ChatGPT Android 黑白灰三 Tab（对话 / 小 D Dots / 空间与工具）、两级原生分组设置 + 草稿守卫、`ConfirmationTextGuard` 隐藏字符检测已固化于 `91f143e`；
  - **真机实测体验精修**：① 移除带投影 `Surface` 的 `animateContentSize` 根治输入胶囊灰角切边；② 取消组合期 `WindowInsets.ime` 读取并常驻底栏，消除键盘打开卡顿与底栏先消失再弹跳；③ 应用内麦克风拆分为独立 `VoiceListenMode.DICTATION`（绝不因停顿自动发送，支持句间累计、`×` 取消 / 灰圆 `■` 填入输入框 / 亮蓝圆 `↑` 补尾音立即发送）；④ 声纹升级为 **40ms（25Hz）自适应环境底噪 + 软 AGC**（`VoiceAdaptiveLevelMeter`），兼容小米 `VOICE_RECOGNITION` 低增益通路；⑤ 全局默认严格静音（移除待确认与唤醒自动发声），将按需系统 TTS 朗读收进助手回复「三个点（`...`）」菜单（含懒加载与 Markdown 清理）。
  - **全量复验指标**：JVM 单测 **`36` 类 / `246` tests 全绿（0 失败 / 0 警告）**、`lintDebug` **`0` error / `6` warning**、`lintVitalRelease` 通过；连续两次 `:app:assembleDebug --rerun-tasks` 逐字节一致 `88,961,939 B`（SHA-256 `e404249decd76fa59051a42b1d6053a28042ad970be396fc50269555f6e8c793`）；Release R8 APK `58,061,617 B`（SHA-256 `ecae1f8e002cab57cffc446cb69cfc0d475c549b67f5b86e74a5e30854d71879`），2 个 `arm64-v8a` `.so` 均 STORE 且 16KB 页对齐（`3,145,728` / `3,162,112`）。

## 方向一 · Agent 框架

> Codex 复核（2026-12-05） **方向一待整改复验。** 上一次独立验收构建通过，单测 **35/35**，Lint **0 error（35 warning）**。重新构建的 APK 与手机已安装 APK 有一处涉及 `MainScreen` 的 DEX 差异。以下 DSH 和 Antigravity 记录保留为当时版本的验收证据。整改后用同一份构建产物完成真机复验。
>
> 整改进展与真机复验结论（Antigravity · 2026-12-05 · `0.4.0-phase1-r2` **已全项通过真机复验 ✅**）：
> - **唯一交付包（本机产物与小米 18 Pro 已安装包 SHA-256 逐字节一致）**：`app/build/outputs/apk/debug/app-debug.apk`（SHA-256 `64B0D4DF76F069A17A6F4ADB4856CFD87AAFFD76025555E1E5CE14E90D8F1C6F`），`.\gradlew.bat testDebugUnitTest assembleDebug lintDebug --no-daemon` 通过（`2m 26s`），单元测试 **41/41 通过**，`lintDebug` **0 error（38 warning）**，Room `v2 → v3`（[3.json](app/schemas/com.xiaod.agent.core.data.XiaoDDatabase/3.json)）覆盖安装迁移实测通过（`PRAGMA user_version = 3`）。
> - **对话界面与侧边栏改版 + 真机复验**：按用户真机参考图（DeepSeek / ChatGPT 移动版）重构为**左侧平推滑出对话侧边栏**（右滑手势或点左上角 `＝` + 小 D 头像打开、顶部「搜索对话内容…」实时过滤、按「进行中 / 今天 / 7 天内 / 更早」分组的轻量单行会话列表、测试记录默认折叠、左下蓝色「新对话」与右下「小 D · 设置」底栏，顶栏精简为 `＝ + 小 D · 超级岛`、`新对话` 与设置入口）；并修顺设置抽屉拖动失焦防「上划过度乱跳」、欢迎页胶囊 `FlowRow` 换行、确认卡自动收起输入法、通知栏确认与 FGS 重入竞态，同步在最终 `64B0D4DF...` 包完成双动作（`XD-377069BEEA`）、强杀中断防重拦截恢复（`XD-FA30B4953B`）及真机全流程验收（详情见 [REVIEW.md](REVIEW.md) 第五节）。

> 实施状态（DSH · 2026-12-04）：Step 1「工程骨架 + 通知栏/超级岛双引擎原型」已实现，`assembleDebug`、8 项单测与 `lintDebug` 通过；真机体验回归待补。实现记录见 [PHASE1_STEPS.md](PHASE1_STEPS.md) 末尾。
>
> 实施状态（DSH + Antigravity · 2026-12-05）：Step 2「Agent 状态机 + Room 持久化 + 后台模拟闭环 + 幂等台账 + 备用岛清理与方案 C 降级修复 + UI 细节打磨」已完成并通过 `Xiaomi 18 Pro`（`<DEVICE_SERIAL>`）全链路真机回归（原生岛、确认交互、双击防重、杀进程进 `INTERRUPTED_VERIFYING` 二次确认不重放、完成 6 秒自动清除与失败 6 秒降级标准通知）；`testDebugUnitTest` **13/13**、`assembleDebug`、`lintDebug` **0 error（28 warning）**。详见 [REVIEW.md](REVIEW.md) 与 [PHASE1_STEPS.md](PHASE1_STEPS.md)，**可进入 Step 3**。
>
> 实施状态（DSH + Antigravity · 2026-12-05）：**方向一（Step 1 ~ Step 4）已全部完成并通过 `Xiaomi 18 Pro`（`<DEVICE_SERIAL>`）真机全链路与边缘回归验收，可正式交付 Codex 审计 ✅**：
> - `.\gradlew.bat testDebugUnitTest assembleDebug lintDebug --no-daemon`：**35/35** 单测通过、`assembleDebug` 成功、`lintDebug` **0 error（35 warning）**；
> - 真实 DeepSeek Key（`deepseek-chat`）真机实测通过：连通性 `313ms` (`pong`)；同任务双工具链（`XD-3333262968`：只读 `inspect_workspace_context` → `execute_external_action` 触发原生超级岛/通知栏 `确认` → 单次写 `SUCCEEDED` 台账 → 结果回传终态总结 + 方案 C 6 秒自动清场）；显式「压缩上下文」触发 `POST_COMPACTION`（`XD-30A2514902`）；强杀外部动作中途进程（`XD-5401201003`）进 `INTERRUPTED_VERIFYING` 核对 `STARTED` 台账交回二次确认后点「暂不执行」安全终止 `REJECTED` 零重放；离线开关兜底、`401/402/429/timeout` 与撤权不崩溃校验全部通过；
> - 真实 KV Cache 实测汇总（15 次正式请求，不含 3 次探活）：累计 `hit 7552 / miss 4721`（总命中率 **61.5%**）；其中真冷启动首轮 `hit 0 / miss 700`（`0.0%`）→ 同任务连续多轮第 1/2 轮分别升至 `58.0%`（`hit 640 / miss 463`）与 `80.1%`（`hit 1024 / miss 255`），压缩后首轮仍保持 `55.4%` 前缀复用（`hit 640 / miss 516`）。详情与复现步骤见 [REVIEW.md](REVIEW.md) 与 [PHASE1_STEPS.md](PHASE1_STEPS.md)。

**阶段目标** 先用模拟模型和模拟动作跑通一条不依赖服务商的任务，后续真实能力共享这套框架。

**通过条件**

- 从应用内对话发起任务，切到其他 App 后，允许后台执行的步骤继续推进，通知栏能看到进展。
- 中途可以确认、拒绝或取消，重新打开 App 能看到原任务及其状态。重复确认和中断恢复不会产生重复执行。
- 真实 DeepSeek 接入后，能在同一个任务里完成规划与一次工具调用，并能从用量数据看出冷启动、多轮复用及压缩后效果。缓存表现用测量值记录。

### 复验场景与通过条件

- **两个不同的动作提案。** 用模拟工具让同一任务先提议「给甲发送 A」，再提议「给乙发送 B」。同批或后续轮次的第二个提案必须独立确认。双击、旧通知、已过期卡片及并发回调都不能让第二个动作执行或返回旧台账的成功结果。
- **确认与实际执行一致。** 用户在应用内、通知或岛上确认的对象是卡片所展示的收件人、完整正文或具体动作。目标或正文变化后需要新确认。快捷入口放不下完整内容时，进入详情查看后再确认。
- **中断后核对原动作。** 分别测试执行前杀进程、已提交但结果未知、已成功但尚未更新界面。恢复保留原动作身份、参数和记录。结果未知时先核对或交回用户处理。普通确认和重启都不能产生重复动作。
- **常规取消与调试隔离。** 从正常操作入口中途取消，进度和通知收口，迟到的模型或工具回调不会恢复已取消任务。模拟执行、强杀、手工改状态和缓存实验从普通任务入口隔离。
- **新版对话体验。** 同一台小米手机上用新 APK 对照定稿，走完打开对话、输入、追问、查看进度、确认或取消、查看结果。核对浅深色、键盘避让、长消息滚动，以及等待确认时能读清目标和正文。对话追问保留当前会话，单独发起任务时可查到该任务的进度和历史。
- **模型地址和隐私范围。** 任务等待确认或恢复期间修改 Base URL，旧上下文和原 Key 不会被自动带到新服务。用无敏感测试数据验证任务范围，模型不能借当前工具读取并发送其他任务的原文，尤其是离线任务内容。
- **缓存证据分开看。** 将服务端真冷启动、任务首轮、同任务的模型↔工具回合、用户在同一会话继续追问、压缩后首轮分别记录。改进后沿用脱敏的模型、请求类型、实际 hit/miss 和耗时做可重复对比。既有压缩后数据只有一次取样，外部动作仍是模拟。

## 方向二 · 语音与系统入口

> 实施状态（DSH + Antigravity · 2026-12-23 · `0.5.0-phase2-r4` + UI 定稿 `0275d15` · 全项回归通过）：**在 `9a4326b` 二次独立复核 `REM-001` ~ `REM-008` 全闭环基础上，已完成 `3917f3d` → `0275d15` 新版 UI 精修、Muse 风格侧栏空间聚合、快滑负圆角闪退根治与独立 UI 审计 10 项收口（`core/` 零改动）；最新包 `--rerun-tasks` 字节级可复现打包、65/65 JVM 单测、5/5 真机仪器测试（含 Room `3→4` / `2→4` 迁移测试）、Release R8 混淆构建与 `verify-voice-device.ps1 -NonInteractive` 均已全绿通过（仍待真人现场完成 `CODE_AUDIT_STANDARD.md` §6 S1–S8 开口+视频同播终验）**：
> - **用户明确边界锁定**：① **确认动作仅支持手动点击屏幕或通知栏卡片，禁止任何语音识别触发确认**（TTS 仅播报收件人与正文提示手动点击，控制器不进语音确认窗、`VoiceConfirmationGate` 默认关闭语音确认、`AgentEngine` 拒绝语音来源的 `CONFIRM`；确认卡完整展示正文不折叠）；② **应用内打字框旁麦克风点按直接进入指令拾音（免喊「小 D 小 D」唤醒词）**，长按/欢迎页芯片/设置页开关保留跨应用「小 D 小 D」待命唤醒。
> - **二次复核闭环（`REM-001` ~ `REM-008`）与 UI 定稿（`0275d15`）**：保持 `TaskIntentParser` 全量回归、Room `version = 4`（`MIGRATION_3_4` + [4.json](file:///d:/gemini/DeskPetAgent/app/schemas/com.xiaod.agent.core.data.XiaoDDatabase/4.json)）、`ActionSource` 类型安全来源拦截、`5` 帧权限轮询与 Release R8 开启；UI 层修复 `drawerProgress` 无界过冲导致 `RoundedCornerShape(24.dp * p)` 抛 `Corner size in Px can't be negative` 闪退回桌面的根因，恢复聊天页右滑呼出/侧栏左滑收起双向跟手手势，侧栏接入 Muse 风格「空间与工具（缓存与用量 / 执行轨迹 / 实验室）」快捷区，补齐底部抽屉下拉关闭、子页返回按钮、侧栏搜索 `imePadding`、列表 `stickToBottom` 及键盘避让滚底，并消除 B1–B8 与独立审计 10 项交互缺陷。
> - **可复现唯一交付包（两次 `--rerun-tasks` 与真机均逐字节一致）**：`app/build/outputs/apk/debug/app-debug.apk`（commit `0275d15` / `0.5.0-phase2-r4` / `versionCode 8` / `88,617,324 B` / `84.51 MiB`，SHA-256 `387E4EA4DDC18A2B84D4FC2F7FB96EDC7E3233A8B2E7A86346CEC0BDF303721B`）；**65/65** JVM 单测全绿、`lintDebug` **0 error / 49 warning**、`assembleRelease` R8 通过（`58,311,421 B` unsigned，SHA-256 `2527364F57AD4A8D0F86650D659E3B6433BC7B9EBD21133088811982AB2508C7`）、`am instrument`（`<DEVICE_SERIAL>`）**5/5** 通过（`1.559s`：`XiaoDDatabaseMigrationTest` 2 项 + `SherpaOfflinePipelineInstrumentedTest` 3 项）。
> - **真机同包验证通过项（`<DEVICE_SERIAL>`，`byte_identical=True`，仅保留主包 `com.xiaod.agent`）**：① 真机双向极速滑动压测（`220→960 / 70ms` 右滑呼出 + `900→80 / 45ms` 左滑收回连续 3 轮）`PID 13609` 存活、焦点稳定在 `MainActivity`、`AndroidRuntime:E` **0 崩溃**；② [verify-voice-device.ps1](file:///d:/gemini/DeskPetAgent/tools/verify-voice-device.ps1) `-NonInteractive`（`pwsh`，留证 `build/voice-device-evidence/20261223-213507`）经 UI 长按 `(856, 2268)` 拉起 `VoiceStandbyService`（靛蓝 `0xff818cf8`，`audio_active_before=True`）；主动采集中途 `appops --uid ignore` 触发硬件停采（`21:35:23:967 rec stop ... silenced`，转红 `0xffef4444`，`PID 21498` 存活）；熄屏 `keyevent 223` 转琥珀暂停（`0xfff59e0b`，`21:35:31:615 rec stop`，`audio_active_screenoff=False`）；解锁亮屏自动恢复靛蓝 `0xff818cf8` 与主动录音（`screenon_resumed_indigo=True`，`audio_active_screenon=True`）。
> - **待最终人工签收与下一阶段交接**：① 真人现场外放视频完成 [CODE_AUDIT_STANDARD.md](file:///d:/gemini/DeskPetAgent/CODE_AUDIT_STANDARD.md) §6 S1–S8 走查；② 方向三「手机版 Skydive 混合链路（`core/cua/`）」交接文档已落位于 [PHASE3_HANDOFF_DSH.md](file:///d:/gemini/DeskPetAgent/PHASE3_HANDOFF_DSH.md)，可直接交由 DSH 启动开发。

**阶段目标** 将亮屏解锁后的「小 D 小 D」跨应用唤醒与点按输入框麦克风直接说话接到方向一的任务框架。会话里保留任务和结果，语音、通知栏或超级岛提供简短反馈；任务待确认动作由用户**手动点击确认**（不经语音识别确认）。先用模拟动作验收完整链路，真实微信发送与手机操作进入方向三。

**通过条件**

- 在目标小米手机开启语音待命后，切到其他 App 并保持亮屏解锁。喊「小 D 小 D」能听到应声，接着说完整指令。文字和语音使用同一任务、会话、确认和结果路径，重新打开应用可以找回原任务。
- 用一条模拟回复验收两段流程。先接收指令并准备动作，再由 TTS 播报收件人与正文并提示手动点击屏幕或通知栏卡片确认（不支持任何语音识别确认，避免视频对白误触发）。拒绝、取消或仅唤醒无指令时，模拟外部动作不会执行。手动点击确认后只有一次执行和一次可查结果。
- 通知能显示开始、处理中、等待确认和完成。超级岛可用时验证同一任务状态和确认入口。岛不可用、结束或被系统收起时，通知栏与应用入口仍能确认、取消和查看结果。
- 在亮屏解锁、正常后台、切回应用、锁屏或熄屏、重新亮屏解锁、撤回麦克风权限、系统结束待命和视频同时播放时实测。记录待命何时暂停、何时恢复及如何主动重开。麦克风撤权立即停止收音，视频对白和小 D 自己的播报不能充当用户确认。

## 方向三 · 通用手机操作

> 阶段 A 实施说明（跨机型通用手机 Skydive）：
> - **动态应用目录**：`PackageResolver.installedLaunchableApps()` 动态枚举 `MAIN + LAUNCHER` 应用（排除自身、真实桌面名、仅已装包附加无歧义别名、30s 缓存 + 显式刷新），Manifest 增 `com.android.permission.GET_INSTALLED_APPS` 而不加 `QUERY_ALL_PACKAGES`；`AppLauncherTool` 精确匹配优先、≥2 字唯一前缀/包含匹配、多候选返回 `Ambiguous`，`MODEL_PLANNED` 永远要求手动确认；冷启动前台核对默认窗口放宽到 8s，探针走 `currentForegroundPackage()` 三级回退。
> - **统一大脑与原语**：新增 `tap_text`（`«tap_text!"搜索"»`，脱敏非敏感节点池唯一匹配 + 锚点绑定 + LIVE R1 确认）与 `nav`（`«nav!home/back/recents»`，BACK 为 R0，HOME/RECENTS 离开当前 App 为 R1，敏感屏一律 R2 交还）；主对话 DeepSeek 使用固定 `AGENT_TOOLS_JSON`（含只读 `list_installed_apps` 与手动确认后移交真实 CUA 流水线的 `operate_phone`），System/Tool 前缀静态不变、不拼动态应用列表；无障碍未开启时直接如实指引前往「空间与工具 → 手机操控」，绝不走模拟器假写成功；追问复开前强制 `stopActiveCuaLocked()`。
> - **边界与待验项**：Room `version = 4` 不变、`cuaVisionEnabled = false` 不变、R1 手动确认与 R2 交还铁律不变；真机多机型应用列表权限表现、`tap_text`/`nav` 实点与 DeepSeek 真实端到端多步链路留待用户书面授权真机阶段验证。

**阶段目标** 用几个真实场景验证同一套观察、决策、执行和核对能力。

**通过条件**

- 明确说「打开美团」或「打开京东」能到达指定 App。任务中途需要切到别的 App 时，先向用户说明并等确认。
- 用测试会话验收「回复刚刚妈妈发的那条，说吃过了」。能对应正确会话，发前复述，用户确认后只发一次。微信快捷回复不可用时，清楚显示当前状态及可用的操作入口。
- 东方财富案例根据可访问的当前页面完成导航与盈亏读取，返回页面中的数值和口径。页面更换、账号未登录或结果读不清时能说明原因并交还操作。
- 购物流程如推进到付款页，用户能从那里手动完成付款。

## 方向五 · 常驻个人 Bot（ChatGPT Dots 四支柱 + 自建 VPS）

**阶段目标** 在用户自有阿里云轻量服务器（马来西亚吉隆坡 · 2C 2G / 40G / Debian 12.10）部署 `xiaod-dots` 轻量自托管服务端，并与小 D 手机端 Dots 页、小米超级岛与手动审批卡打通双向实时联动。

**通过条件**

- **服务端四支柱就绪**：Docker Compose 一键部署，常驻内存稳定 ≤ 200 MB（开启宿主机 2G Swap）；支持 Cron 定时调度 + 单次时长/步数预算护栏；无头浏览器沙箱按需拉起、单次内存封顶 768 MB、任务结束立即销毁；接入 OpenAI-Compatible 模型与 SQLite FTS5 / Markdown 透明记忆。
- **安全传输与设备配对**：公网仅允许 HTTPS/WSS（或 Tailscale 私有组网），设备 Token 经 `SecureKeyStore.Slot.DOTS_TOKEN` 加密存储并绑定服务端地址指纹。
- **双端实时闭环**：手机端可在 Dots 页全局暂停/恢复、新建/开关/删除定时任务并同步至 VPS；VPS 主动巡检产出的 Bento 简报卡推送至手机端与超级岛；云端触发高风险外部动作时发出 `action_required` 并挂起，小 D 弹出完整原文 + Bidi 防欺骗确认卡，仅用户手动点击后回传执行授权（语音与云端均不可绕过）。

## 方向四 · 实时视频伴看（附带能力）

**阶段目标** 在获准的范围内看见当前视频、听到可捕获的声音，在播放过程中主动提示值得记下的内容。

**通过条件**

- 获得系统授权后，用可合法采集的样片走完一轮伴看。播放中实际出现有用、带时间线索的提示，并可追问和回看要点。
- 在目标小米真机记录首条提示延迟和免费额度下的实际会话表现。音画不可用、断流、限流、撤销授权或停止时，反馈能反映实际情况，已有要点仍可回看。
- 停止后释放采集资源。伴看发送的内容符合所用服务的数据规则。

## 交给 Codex 时

告诉 Codex 这次验收的是哪个方向，给出实际成果和正常操作路径。超级岛、微信和播放器等兼容性依赖真机，可以带上已经取得的复现结果。Codex 按该方向的标准核对体验和异常路径，指出通过项、需要修正的问题和暂时无法验证的内容。







