# 方向一 · Agent 框架（含通知栏与完美超级岛基线）分步施工计划

> 本计划用于将 [PLAN.md](../../PLAN.md) 与 [TASKS.md](../../TASKS.md) 中的「方向一 · Agent 框架」拆解为给 DSH 逐步执行的工程小步。每完成一小步，先由 Antigravity 做代码审查、编译和 Xiaomi 18 Pro 真机验收，通过后再推进下一步；方向一全部完成后统一提交 Codex 审计。

---

## 本机环境基线（DSH 必读）

- **Gradle**：`9.3.1`（本机 `.gradle/wrapper/dists` 已缓存 `gradle-9.3.1-all`）
- **AGP**：`9.1.0`（注意：AGP 9.x 已内置 Kotlin 支持，**不要**在 `app/build.gradle.kts` 中再手动应用 `org.jetbrains.kotlin.android`，仅保留 `com.android.application` 与 `org.jetbrains.kotlin.plugin.compose`）
- **Kotlin**：`2.2.21`（本地已缓存，或兼容 AGP 9.1.0 Compose Compiler 插件）
- **SDK**：`ANDROID_HOME=E:\android-sdk`，`compileSdk = 36`，`targetSdk = 36`，`minSdk = 29`（适配目标真机 Android 17 且覆盖后续音频内录/悬浮窗特性）
- **JDK**：`JAVA_HOME=E:\jdk17\jdk-17.0.20.1+1`（Java 17；命令行执行前需确保 `%JAVA_HOME%\bin` 在 PATH 中）
- **真机**：`Xiaomi 18 Pro`（Android 17 / API 37 / HyperOS OS4.0，`adb` 序列号 `<DEVICE_SERIAL>`）

---

## Step 1：工程骨架 + 视觉主题接入 + 通知栏 & 小 D 完美超级岛原型（✅ 已验收通过）
**目标**：先把原生 Android 工程跑通编译装机，接入 [DESIGN_SYSTEM.md](../standards/DESIGN_SYSTEM.md) 视觉规范，并在真机上直接看到、摸到「标准通知栏 + 小 D 超级岛」的完整联动效果（先用调试按钮模拟状态切换验证手感和外观）。

**交付内容（已完成并真机验收）**：
1. 初始化干净的 Kotlin + Jetpack Compose 单模块 Android 工程（`com.xiaod.agent`），配置好 Gradle `9.3.1` + AGP `9.1.0` + `compileSdk 36`。
2. 接入 `design_assets/` 中的视觉资源（启动图标 `xiao_d_launcher.png`、小 D 头像 `xiao_d_avatar.png`、纯白矢量通知图标 `ic_xiao_d_notification.xml`），完成 2026 Luminis Obsidian 暗夜空间视觉主界面（动态露珠光环 `LivingDewdropOrb`、自然语言指令输入框、可收起状态联调控制条）。
3. 实现双轨「通知 + 超级岛」引擎（由统一状态模型驱动）：
   - **轨 A（默认，原生澎湃超级岛主通道）**：通过 Android 16/17 实时通知准入标记（`POST_PROMOTED_NOTIFICATIONS` + `FLAG_PROMOTED_ONGOING` + `setShortCriticalText`）配合小米 `miui.focus.param`（`param_v2` + `param_island` + `miui.focus.pics`）直通原生 HyperIsland，去除冗余 Google `ProgressStyle` 进度块与 `subText` 杂讯；支持规划/执行/等待确认/在听/完成 20s 提示窗/失败 20s 提示窗与点击深链跳转回指定任务。后续正式发版时将在 `dev.mi.com` 申报企业白名单以解锁浅色自定义焦点通知卡片。
   - **轨 B（可选备用）**：「小 D 灵动超级岛」悬浮胶囊服务（`ForegroundService` + `TYPE_APPLICATION_OVERLAY`），默认关闭，作为未适配机型的兜底。
4. 首页提供自然语言指令栏、快捷意图胶囊与状态联调控制条，支持完整状态推进与通知/超级岛双向同步。

**Step 1 验收状态**：**通过 ✅**（详见 [REVIEW.md](REVIEW.md)）。

---

## Step 2：Agent 核心状态机 + 持久化 + 模拟闭环 + 幂等防重护栏（已实现，待真机验收）
**目标**：按 [TASKS.md](../../TASKS.md) 方向一要求，做出不依赖外部大模型服务商的完整模拟 Agent 任务闭环。

**交付内容**：
1. 严谨的 Agent 任务状态机与领域模型（`TaskRecord` / `TaskStep` / `ConfirmationRequest` / `TaskEvent`）：
   - 状态包含：`CREATED`、`PLANNING`、`RUNNING_BACKGROUND`、`WAITING_CONFIRMATION`、`INTERRUPTED_VERIFYING`、`COMPLETED`、`REJECTED`、`CANCELLED`、`FAILED`。
2. 本地持久化（Room 数据库）：保存对话消息、任务列表、步骤进度、当前唯一有效的 `confirmationId` 与动作幂等执行记录（`idempotencyKey`）。
3. 模拟 Agent 引擎 + ForegroundService 后台执行器：
   - 应用内对话发起任务后，用户切出到其他 App，允许后台执行的步骤继续推进，超级岛与通知栏同步更新；
   - **安全与幂等铁律**：
     - 每个待确认动作绑定唯一 `confirmationId` 和当前目标摘要；用户拒绝、取消或发起新目标修改后，旧 `confirmationId` 立即标记失效；
     - 同一 `confirmationId` 无论用户快速连点、从通知点还是从超级岛点，**只执行一次**；
     - 若任务在外部动作边界发生中断（例如模拟杀进程/重启恢复）且结果未知，状态机进入 `INTERRUPTED_VERIFYING`，先核对模拟执行记录再决定继续还是交还用户确认，禁止盲目重放。
4. 应用内对话主界面 + 任务历史页：重开 App 自动恢复原任务状态、进展时间线与未完成事项。

**Step 2 验收标准**：
- 模拟任务在后台跨 App 推进、等待确认、拒绝、取消、杀进程重开恢复全部可测；
- 单元测试覆盖：旧确认作废、重复点击不重复执行、中断恢复先核对状态不重放。

---

## Step 3：接入真实 DeepSeek API + 工具调用 + KV Cache 实测面板（✅ 已验收通过）
**目标**：接入真实 DeepSeek（OpenAI 兼容接口 + Function Calling 工具调用），验证上下文缓存表现，完成方向一全部通过条件。

**交付内容**：
1. 设置页支持填写与本地安全存储（EncryptedSharedPreferences / Android Keystore）DeepSeek API Key、Base URL 与模型名（默认 `deepseek-chat`），并提供连通性测试与默认脱敏处理（禁止日志打印明文 Key）。
2. DeepSeek Agent Loop 实现：
   - 严格保持稳定前缀（固定 System Prompt + 固定 Tool Schema 顺序）+ 仅尾部追加对话与工具结果，最大化命中 DeepSeek KV Cache；
   - 实现至少 2 个真工具供同一任务调用（例如：本地模拟/查询工具、需要用户确认的模拟敏感动作工具），走通「对话发起 → DeepSeek 规划并调用工具 → 后台推进 → 遇需确认动作暂停并在超级岛/通知栏确认 → 确认后传回工具结果完成整轮任务」；
   - 支持长对话上下文压缩策略并标记压缩后首轮请求。
3. **API 用量与缓存测量面板**：
   - 解析并持久化每次 API 返回的 `usage`（`prompt_tokens`、`completion_tokens`、`prompt_cache_hit_tokens`、`prompt_cache_miss_tokens`）；
   - 应用内直接展示单次任务与多轮对话的冷启动命中率、多轮复用命中率及压缩后表现，支持导出对比摘要供 Codex 审计。

**Step 3 验收标准**：
- 在 Xiaomi 18 Pro 真机用真实 DeepSeek Key 跑通一次含工具调用和超级岛确认的完整任务；
- 用量面板能清楚看到冷启动（miss 高）、连续多轮（hit 显著升高）和压缩后的实测 token 数据。

---

## Step 4：方向一全量回归与 Codex 阶段审计包整理（✅ 已完成，待 Codex 审计）
**目标**：补全自动化测试与边缘异常检查（无 Key、断网、额度不足、切出撤权等），在真机完整走通 [TASKS.md](../../TASKS.md) 方向一全部条件并整理审计报告，提交 Codex 验收。

**已完成结果（2026-12-05 · 小米 18 Pro `<DEVICE_SERIAL>`）**：
- 补全 `DeepSeekClientTest` 无 Key 拦截（401 且不发网络请求）、`402` 余额不足、`429` 限流与 `SocketTimeoutException` 超时保护单测，总单测达到 **35/35 通过**，`lintDebug` **0 error（35 warning）**；
- 真机联调中发现并顺手修复三处隐蔽问题：`DeepSeekPrompt.kt` 明确告知模型「调用 `execute_external_action` 即由系统弹窗确认，勿用纯文本跳过工具」、`TaskStateRepository.resolveConfirmation()` 返回已更新状态的 `ConfirmationRequest`（消除 `STARTED` 台账写入前的状态滞后与冗余警告）、`MainScreen.kt` `UsageRecordRow` 两侧文本防碰撞间距；
- 真实 Key 全链路、超级岛确认、杀进程恢复与拒绝不重放、上下文压缩后 KV Cache 实测、离线兜底与通知撤权不崩溃已全部验收通过，完整证据见 [REVIEW.md](REVIEW.md)。

---

## Step 1 实现记录（DSH · 2026-12-04）

**状态**：工程、双引擎与联调控制台已实现；`assembleDebug`、`testDebugUnitTest`、`lintDebug` 均通过。真机安装与体验回归待 USB 调试重新连接后补做（当前 `adb devices` 为空）。

**工程基线**
- 单模块 `:app`，包名 `com.xiaod.agent`；Gradle Wrapper `9.3.1`、AGP `9.1.0`、Compose Compiler 插件 `2.2.21`。
- `compileSdk/targetSdk = 36`、`minSdk = 29`、JDK 17；未应用 `org.jetbrains.kotlin.android`（走 AGP 9 内置 Kotlin）。
- 首次构建时 Maven Central 长时间挂起，`settings.gradle.kts` 增加阿里云 public 镜像作为兜底（仍保留 Google/Maven Central）。

**已实现**
- **视觉与主题**：按 DESIGN_SYSTEM 接入浅/深色 Material 3 配色、语义状态色、sp 字号与自适应换行；品牌头像、启动图标（含 adaptive icon）与纯白通知小图标接入。
- **统一状态源**：`TaskStateRepository` 维护单份 `TaskSnapshot` 与时间线；确认动作带唯一 `confirmationId`，重复点击、旧任务、旧确认均被拒绝。
- **轨 A**：`Channel_Task_Progress` / `Channel_Task_Confirm`；进度通知、确认通知、展开 Action、taskId 深链；API 36+ `Notification.ProgressStyle`、`setShortCriticalText`、`android.requestPromotedOngoing` 请求；可开关的 `miui.focus.param`（param_v2）实验参数；Live Update 提升设置入口。
- **轨 B**：`IslandService` 前台服务 + `TYPE_APPLICATION_OVERLAY`；`WindowInsets.displayCutout` 读取挖孔中心与高度，紧凑药丸贴合挖孔；无挖孔/横屏回退顶部居中；在听脉冲、执行进度环、待确认自动展开；绿色确认 / 红色拒绝 / 取消 / 进应用；左右轻扫收起；关闭系统动画时状态仍清晰。
- **主界面**：权限状态面板（通知、悬浮窗、Live Update 提升）、超级岛开关、焦点通知实验开关、模拟任务控制台、状态时间线、从通知进入时高亮任务。

**验证结果**
- `./gradlew.bat assembleDebug`：成功（APK：`app/build/outputs/apk/debug/app-debug.apk`）。
- `./gradlew.bat testDebugUnitTest`：8 个用例全部通过（`TaskStateRepositoryTest`）。
- `./gradlew.bat lintDebug`：成功，0 error；剩余为图标形状、依赖新版本提示等 warning。

**最新验收结果（Antigravity 真机实测通过 · 2026-12-05）**：
- `./gradlew.bat testDebugUnitTest assembleDebug lintDebug`：8/8 单测通过，APK 编译成功，0 lint errors。
- 已上线 100% 原创「露珠精灵」图标/头像/镂空状态栏矢量图标。
- 已在 **Xiaomi 18 Pro（HyperOS OS4.0 / Android 17）** 真机成功点亮**原生小米超级岛**（实机截图验证 `35%`、`待确认`、`完成`、`失败` 全部正常上岛，下拉焦点卡片与通知点击定位高亮正常）；自绘胶囊保留为可选备用模式。
- 详情见 [REVIEW.md](REVIEW.md)，**Step 1 正式通过，可进入 Step 2**。

---

## Step 2 实现记录（DSH · 2026-12-05）

**状态**：代码与自动化校验完成；`testDebugUnitTest` 13/13、`assembleDebug`、`lintDebug` 通过（0 error）。真机完整演练需等设备空闲后由 Antigravity 复核，重点补杀进程恢复与通知/超级岛联动实拍。

**领域模型与状态机**
- `TaskPhase` 落地 `CREATED / PLANNING / RUNNING_BACKGROUND / WAITING_CONFIRMATION / INTERRUPTED_VERIFYING / COMPLETED / REJECTED / CANCELLED / FAILED`；`IDLE` 仅作为「当前无任务」的 UI 哨兵，不写入 Room。
- `TaskRecord / TaskStep / ConfirmationRequest / TaskEvent / ExecutionLedger`，确认动作绑定唯一 `confirmationId` 与步骤摘要。
- `AgentStateMachine` 负责纯 Kotlin 判定；`InterruptionVerifier` 负责中断核对决策；`IdempotencyLedgerGate` 供单测复现唯一键拦截。

**Room 持久化**
- Room `2.8.0` + KSP `2.3.6`，6 张表：`tasks / task_steps / confirmations / task_events / execution_ledger / chat_messages`，schema 导出到 `app/schemas/`。
- `execution_ledger.idempotencyKey` 唯一索引；任务、步骤、确认状态、时间线、对话与动作台账全部落库。
- `TaskStateRepository` 启动时加载最新任务；杀进程后从 Room 恢复并进入恢复核对。

**后台执行与安全铁律**
- `SimulatedAgentExecutor` 逐步推进；外部动作执行前先写 `execution_ledger(STARTED)`，成功后写 `SUCCEEDED`；进程中断期间保持 STARTED。
- `AgentTaskService`（`specialUse` 前台服务）承载后台优先级，复用原生澎湃超级岛通知；任务进入终态后保留 6 秒再收口。
- 重启恢复固定先写 `INTERRUPTED_VERIFYING` 并记事件，再核对台账：
  - 台账 `STARTED/UNKNOWN` → 旧确认置 `SUPERSEDED`，生成新的 `confirmationId` 等待用户二次确认，绝不自动重放；
  - 台账 `SUCCEEDED` → 标记步骤完成并安全续跑；
  - 无台账且原为等待确认 → 保留原确认等待；
  - 台账 `FAILED` → 任务终止。
- `AgentEngine.resolveTaskAction(...)` 仍是 App / 通知栏 / 超级岛的统一幂等入口；`TaskActionReceiver` 使用 `goAsync()` 保住广播进程直到 Room 事务完成。
- 调试区提供「模拟中断（杀进程）」：在外部动作 STARTED 后杀进程，重启可验证 `INTERRUPTED_VERIFYING → 重新确认` 链路。

**界面**
- 保留 2026 Luminis Obsidian 主界面、露珠精灵资产与原生超级岛逻辑；新增真实对话流、当前任务步骤卡（含外部动作/待确认标记）、任务历史抽屉与顶部「历史」入口。
- 底部联调控制条继续可折叠，覆盖启动、推进、待确认、模拟中断、在听、完成、失败、取消/重置。
- 任务历史、步骤、对话均来自 Room Flow，重开 App 自动恢复。

**验证**
- `testDebugUnitTest`：`AgentStateMachineTest` 13/13（旧确认作废、重复点击、台账唯一键、取消不重放、中断核对/安全续跑/失败终止）。
- `assembleDebug`：成功；`lintDebug`：0 error，32 warning。
- APK：`app/build/outputs/apk/debug/app-debug.apk`。

**已知边界**
- 单机单任务模型：启动新任务会取消所有残留 active 任务及其旧确认。
- `IDLE` 仅为 UI 哨兵；任务历史不会因「重置当前视图」删除。
- **Antigravity 清理、真机全链路回归与 UI 打磨（2026-12-05）**：
  - 按纯原生路线彻底移除备用悬浮岛（`overlay/`、`SYSTEM_ALERT_WINDOW`、设置页开关），消除 `AgentTaskService` 重复通知刷新；
  - 将 `shortCriticalText()` 收紧回 `0%~100%`/`待确认`/`在听`/`完成`/`失败`，修复 `FAILED` 终态 6 秒降级被服务退出连带清除的问题（改用独立 `TASK_ALERT_NOTIFICATION_ID = 1002` 发送无焦点、无 Live Update 的标准通知）；
  - 在 `MainScreen.kt` 默认折叠「状态联调控制台」、任务态平滑收紧头像球体、去重待确认副标题、新增步骤进度条与「需确认」微标签，并在历史抽屉标记「当前」且去重原句显示；
  - 已在 `Xiaomi 18 Pro`（`<DEVICE_SERIAL>` / HyperOS OS4.0 / Android 17）完成全链路实机回归（见 [REVIEW.md](REVIEW.md)），并复测 `.\gradlew.bat testDebugUnitTest assembleDebug lintDebug --no-daemon`：**13/13** 单测通过、`assembleDebug` 成功、`lintDebug` **0 error（28 warning）**。**Step 2 正式验收通过，可进入 Step 3（DeepSeek 真实模型接入）。**

---

## Step 3 实现记录（DSH · 2026-12-05）

**状态**：代码、Room v2 迁移、UI 与自动化测试完成；`testDebugUnitTest` **31/31**、`assembleDebug`、`lintDebug` 通过（0 error / 35 warning）。**真实 DeepSeek Key 联调与「工具调用 + 超级岛确认」真机完整任务尚未执行**（当前 `adb devices` 为空，且本机不保存可用 Key），因此 Step 3 真机验收待补，不能提前标记通过。

### 1. 安全配置与网络
- `AndroidManifest.xml` 增加 `INTERNET`；未新增 `SYSTEM_ALERT_WINDOW`，未恢复 `overlay/`，原生超级岛与方案 C 的 6 秒终态逻辑保持原样。
- 新增 `SecureKeyStore`：Android Keystore 内生成 AES-256/GCM 密钥，加密后以 Base64 写入独立 SharedPreferences；`load()` 在 Keystore 失效/恢复备份到新设备时安全返回 null。
- `AppPreferences` 保存 Base URL、模型名与离线开关；API Key 只从 Keystore 解密读取。`DeepSeekConfig.toString()` 强制脱敏；日志、TaskEvent、ChatMessage、Markdown 导出均不含 Key。
- 设置抽屉新增「DeepSeek 模型配置」：脱敏 Key 状态、密码输入框（留空保持旧 Key）、Base URL、Model、离线模拟开关、保存/清空、连通性测试和用量面板入口。默认 `https://api.deepseek.com` / `deepseek-chat`；未配置 Key 或强制离线时自动回落 `SimulatedAgentExecutor`。

### 2. DeepSeek Agent Loop
- 新增 `DeepSeekPrompt`：静态 System Prompt + 固定顺序的两个 Tool Schema 作为稳定前缀；任务 prompt、工具结果、摘要只追加在消息尾部，不在前缀拼时间/taskId/步骤。
- 两个工具：
  - `inspect_workspace_context`：只读查询本机 Room 近期任务，自动执行并回传 JSON；
  - `execute_external_action`：发送消息/打开 App/外部写入类敏感动作，必须经 `TaskStateRepository.requestConfirmation` 暂停；确认后才写 `execution_ledger(STARTED)`，模拟执行一次并回传 tool 结果。
- `DeepSeekAgentExecutor` 支持多轮工具循环（上限 8 轮）、Assistant `tool_calls` 与 Tool 结果持久化、失败安全收口；确认回传后由模型生成最终总结。
- 外部工具复用既有确认/台账/恢复链路：
  - 同一 `confirmationId` 即使模型第二次给出不同 actionType，也由台账拦截，不重复外发；
  - 进程在外部动作中途死亡时走 `INTERRUPTED_VERIFYING`，`STARTED/UNKNOWN` 不自动重放，重新确认后才执行；
  - 拒绝/取消会清空待处理工具并终止任务，不执行外部动作。
- `AgentEngine` 按任务模式选择执行器；恢复、FGS 重建、通知/超级岛确认、调试中断与压缩上下文入口均已接入 DeepSeek 模式。

### 3. 上下文压缩与 KV Cache 测量
- `ContextCompactor` 在活跃消息超过 14 条或 12k 字符时，将较早轮次压缩为结构化摘要，保留最近 6 条；原文标记 `compacted=1` 仍可审计，摘要写入 `llm_sessions.contextSummary`。
- 压缩后下一次请求标记 `POST_COMPACTION`；静态 System/Tool 前缀不变。调试控制台新增「压缩上下文」显式触发。
- Room v2 新增：
  - `llm_sessions`：模式、模型、轮次、pending tool calls / index / confirmation、摘要、压缩标记；
  - `llm_messages`：user / assistant(tool_calls) / tool 完整历史与 compacted 标记；
  - `llm_usage_records`：`prompt_tokens / completion_tokens / prompt_cache_hit_tokens / prompt_cache_miss_tokens`、延迟、阶段、轮次、模型、finish reason。
- 新增 `MIGRATION_1_2`，保留 v1 数据；新 schema 导出为 `app/schemas/com.xiaod.agent.core.data.XiaoDDatabase/2.json`。
- 顶部「缓存 / 用量」面板从设置抽屉进入：总调用、整体命中率、hit/miss、冷启动/连续多轮/压缩后三阶段对比、逐次请求明细，以及不含 Key 的 Markdown 摘要复制导出。

### 4. 验证与收口（✅ 已实机全量通过）
- 单测：包含固定前缀/工具顺序/请求体（3）、usage 与 tool_calls 解析（3）、HTTP 客户端路径/鉴权/稳定前缀/无 Key 401/402/429/超时（5）、上下文压缩与防拆散 `tool` 对边界（5）、外部工具确认/台账唯一/拒绝不重放（4）、用量摘要（2）及 `AgentStateMachineTest` 13 项，最终共 **35/35** 通过。
- **Antigravity 代码审查与真机联合修复**：
  - 核验 `MIGRATION_1_2` 与 `2.json` 一致、Keystore 与脱敏无泄漏；
  - 修复 `confirmPendingTool()` 与后台 `runLoop()` 的 `actionMutex` 并发竞态，补充已结束任务「压缩上下文」续跑触发真实 `POST_COMPACTION` 闭环；
  - 修复 `DeepSeekPrompt.SYSTEM_PROMPT` 自我拦截、设置页 `ModalBottomSheet` 上划/IME 乱跳、`TaskStateRepository.resolveConfirmation()` 返回滞后对象以及 `UsageRecordRow` 间距碰撞。
- `assembleDebug`：成功；`lintDebug`：**0 error / 35 warning**。
- APK：`app/build/outputs/apk/debug/app-debug.apk`，`versionCode 3 / versionName 0.3.0-step3`。
- **真机全链路验收（Xiaomi 18 Pro `<DEVICE_SERIAL>`）**：覆盖升级 `v1 → v2`（`user_version = 2`，保留全部 10 条任务）、真实 Key 连通性（`313ms`）、双工具调用 + 原生超级岛/通知确认（`XD-3333262968`）、强杀恢复 `INTERRUPTED_VERIFYING` 后拒绝不重放（`XD-5401201003`）、`COLD_START / MULTI_TURN / POST_COMPACTION` 三阶段缓存命中实测（15 次正式调用总命中率 **61.5%**）及离线/撤权边缘检验全部通过，详见 [REVIEW.md](REVIEW.md)。

---

## 方向二 Step 2.1–2.3 实现记录（DSH · 2026-12-05）

**状态**：代码、权限清单、microphone FGS、端侧识别/TTS/音频焦点、语音确认门禁、通知/超级岛联动与 UI 已落位；`0.5.0-phase2-r1` 自动化验证 **55/55**、Lint **0 error / 43 warning**。**真机矩阵未执行**（`adb devices` 为空），端侧识别可用性与视频同播行为未实测，因此不标记方向二通过。

- **权限/生命周期**：新增 `RECORD_AUDIO`、`FOREGROUND_SERVICE_MICROPHONE`、`VoiceStandbyService`（microphone FGS），仅由 MainActivity 可见用户操作启动；`START_NOT_STICKY`，锁屏/熄屏立即释放识别器与 TTS，解锁尝试恢复；系统限制时降级「点重开」。未新增 `SYSTEM_ALERT_WINDOW` 或 overlay。
- **端侧识别**：严格 `createOnDeviceSpeechRecognizer`，无云端回退；API/服务不可用显示 `STOPPED_UNAVAILABLE`。唤醒词要求一句内两次「小 D/小滴/小迪」，仅唤醒不建任务。
- **两段确认**：语音命令走 `submitUserMessage`；确认卡出现后 TTS 复述 `actionTarget/actionContent`，450ms 回声护窗后才开确认麦；`VoiceConfirmationGate` 校验 taskId / confirmationId / actionFingerprint / uncertainRecovery，通过后交现有 `resolveTaskAction`。播报/确认窗请求 transient audio focus；媒体仍响或焦点失败时切 strict，视频孤立「发吧」不确认。
- **UI/通知**：欢迎页语音芯片、底栏麦克风点按开关/长按单轮、设置页麦克风权限与能力探测卡片、独立语音通知 ID `1003`（锁屏 publicVersion 脱敏，停止待命/重开）；唤醒无任务时复用任务通知的「在听」超级岛，不覆盖任务进度/确认通知。
- **测试**：新增 `VoiceLogicTest` 9 项（状态机/唤醒/确认意图/回声护窗/绑定门禁/uncertain）与 `TaskIntentParserTest` 5 项（含「帮我回妈妈，说吃过了」→ 妈妈/吃过了，以及无联系人时的安全兜底），连同基线 41 项共 **55/55**。
- **待补真机矩阵**：场景 1–4、锁屏/解锁恢复、`appops` 撤权、视频同播、本地/真机 SHA-256 一致性；已知风险为 Xiaomi 是否提供 on-device RecognitionService、`SpeechRecognizer` 是否暂停视频、持续重开功耗与 OEM microphone FGS 限制。若端侧不可用，下一步应接 Sherpa-ONNX/Vosk，而非云端回退。设备矩阵脚本见 `tools/verify-voice-device.ps1`。









