# 方向一 / 方向二 · 代码审查与真机验收报告

- **最新审查对象**：方向一全阶段（`0.4.0-phase1-r2`）+ 方向二「亮屏语音与系统入口」（`0.5.0-phase2-r4` 二次审计闭环 `9a4326b` + UI 精修/快滑闪退根治与独立审计收口 `0275d15`）
- **最终构建与自动化校验**（`0275d15` / `0.5.0-phase2-r4` `--rerun-tasks` 最终代码落地后实测）：
  - 两次连续 `gradle.bat assembleDebug --rerun-tasks --max-workers=2` + `testDebugUnitTest lintDebug assembleRelease assembleDebugAndroidTest`：全部通过，**二次构建 APK 逐字节一致**（`REPRO_MATCH=True`）
  - JVM 单元测试：**65/65** 通过（`0` 失败、`0` 跳过）
  - 真机仪器测试（`M610BB - 17` / `<DEVICE_SERIAL>`）：`am instrument` **5/5** 通过（耗时 `1.559s`：`XiaoDDatabaseMigrationTest` 2 项 + `SherpaOfflinePipelineInstrumentedTest` 3 项；测完已卸载 `com.xiaod.agent.test`）
  - `lintDebug`：`0 errors, 49 warnings`；`assembleRelease`（R8 开启 + `lintVitalRelease`）：通过（`58,311,421 B` unsigned，SHA-256 `2527364F57AD4A8D0F86650D659E3B6433BC7B9EBD21133088811982AB2508C7`）
  - **唯一可复现交付 APK（与 `<DEVICE_SERIAL>` 已安装包 SHA-256 逐字节一致）**：`app/build/outputs/apk/debug/app-debug.apk`（`88,617,324 B` / `84.51 MiB` / `versionCode 8` / `0.5.0-phase2-r4` / commit `0275d15`，SHA-256 `387E4EA4DDC18A2B84D4FC2F7FB96EDC7E3233A8B2E7A86346CEC0BDF303721B`；`sherpa-onnx.aar` SHA-256 `7744a3a8f08f017d59c2d8ed8d9b700345561f5abe9f4e06dc6eaef3a0b977b4`）
- **真机状态**：小米 18 Pro（`<DEVICE_SERIAL>`）方向一已全部验收通过 ✅；方向二 + 新版 UI（`0275d15`）已完成双次可复现性验证、`5/5` 仪器测试、双向极速滑动 0 崩溃压测与 `verify-voice-device.ps1 -NonInteractive` 全套留证（`20261223-213507`）（**仍待真人现场完成 §6 S1–S8 开口+视频同播终验**；方向三交接文档见 [PHASE3_HANDOFF_DSH.md](file:///d:/gemini/DeskPetAgent/PHASE3_HANDOFF_DSH.md)）。
- **真机实测设备**：`Xiaomi 18 Pro`（Android 17 / API 37 / `arm64-v8a` / HyperOS，`adb` `<DEVICE_SERIAL>`）

---

## 一、Step 1 真机验收结论：**通过 ✅**

1. **原创品牌视觉已落位**
   - 接入 100% 原创极简珠白「露珠精灵」桌面启动图标（`xiao_d_launcher.png`）、纯黑融合头像（`xiao_d_avatar.png`）与纯白状态栏镂空矢量图标（`ic_xiao_d_notification.xml`）。
2. **2026 主界面与原生超级岛方案 C**
   - `MainScreen` 采用 Luminis Obsidian 深空暗夜空间玻璃画布，包含随状态变色的顶部氛围光晕、带进度光弧的 `LivingDewdropOrb`、快捷意图胶囊与底部自然语言指令输入栏。
   - 按用户拍板的**方案 C + 纯原生超级岛路线**：仅保留系统级原生澎湃超级岛通道（`POST_PROMOTED_NOTIFICATIONS` + `FLAG_PROMOTED_ONGOING` + `setShortCriticalText` + `miui.focus.param`），终态在原生岛展示 **6 秒**后，`COMPLETED` / `REJECTED` / `CANCELLED` 自动清除通知，`FAILED` 自动降级为标准浅色毛玻璃通知；后续正式发版时向小米开放平台（`dev.mi.com`）申报企业焦点通知白名单。

---

## 二、Step 2 代码复审、真机回归与 UI 打磨：**通过 ✅**

1. **核心状态机与防重架构复审**
   - **状态覆盖与持久化**：Room `2.8.0` + KSP `2.3.6` 6 张表（`tasks / task_steps / confirmations / task_events / execution_ledger / chat_messages`）结构清晰，schema 已导出至 `app/schemas/`，`execution_ledger.idempotencyKey` 具备唯一索引。
   - **安全与幂等**：`AgentStateMachine.decideConfirmation` + `TaskStateRepository` `Mutex` / Room 事务 + 台账唯一索引多层拦截过期 `confirmationId`、取消后确认与重复点击；`TaskActionReceiver` 使用 `goAsync()` 确保广播不早退于落库事务。
   - **中断恢复核对**：`InterruptionVerifier.verify` 覆盖 `STARTED` / `UNKNOWN` 台账强制生成新 `confirmationId` 交回用户二次确认、`SUCCEEDED` 安全续跑、`FAILED` 终止，禁止自动重放外部动作。
2. **Antigravity 清理、缺陷修复与 UI 打磨**
   - **全量移除备用悬浮超级岛**：按用户指令彻底清理 `overlay/`（`IslandService.kt` / `IslandUi.kt` / `CutoutGeometry.kt`）、`SYSTEM_ALERT_WINDOW` 权限声明、`AppGraph.islandRunning`、设置页「悬浮窗权限 / 备用悬浮超级岛」条目，以及 `Color.kt` 内已废弃的悬浮岛色值。
   - **消除 `AgentTaskService` 重复通知刷新**：移除 `AgentTaskService.observeJob` 内与 `AgentEngine` 并发调用 `notifications.render` 的冗余分支，统一由 `AgentEngine` 单口推送通知刷新。
   - **修复方案 C `FAILED` 6 秒降级被连带清掉的问题**：真机首测发现终态把 `id=1001` 改为非 ongoing 后连同 `AgentTaskService.stop()` / `miui.focus.*` 一起被系统回收导致通知栏无失败提醒；现仅在活跃/在听/6 秒上岛窗口内附加 `miui.focus.*`，6 秒后由 `NotificationController.demoteFailedToStandardAlert` 发送独立 `id=1002`（`Channel_Task_Progress_v2`，无焦点与 Live Update 标记）标准系统通知并取消 `id=1001`。
   - **Step 2 UI 细节打磨（`MainScreen.kt`）**：
     - 底部「状态联调控制台」改为默认折叠（`rememberSaveable`），主视角更干净，点按「展开联调」即时展开；
     - `LivingDewdropOrb` 在非闲置任务态平滑收紧为 `88.dp`（闲置/聆听保持 `126.dp`），待确认卡片出现时去掉上方重复副标题，首屏可同时呈现确认卡与前 3 个步骤；
     - 为「执行步骤」加入步骤完成细条纹进度条与独立琥珀色「需确认」微标签，调整页面顺序为「步骤 -> 对话 -> 快捷指令 -> 时间线」；
     - 「任务历史」抽屉为当前任务显示「当前」高亮标识并隐藏与标题相同的重复原句；设置抽屉明确区分「系统实时更新权限」与「启用 Android 实时更新标记」。
3. **小米 18 Pro（`<DEVICE_SERIAL>`）真机全链路回归实测结果**
   - **原生超级岛与通知**：实机截图验证 `在听` / `0%` / `80%` / `待确认` / `完成` / `失败` 全部稳定上岛；点按胶囊展开暗色焦点交互卡可直接点击「确认 / 拒绝 / 取消」。同时与用户确认定版：**保持纯原生系统超级岛且小水滴始终纯白（`ic_xiao_d_notification` / `xiao_d_avatar` 不改色）**；HyperOS 4 系统受 `SystemUI` 统一接管收起态胶囊，不开放自定义外框呼吸灯且未白名单前 `setShortCriticalText` 固定白字，而**展开焦点卡圆标、标准通知与 App 内 `LivingDewdropOrb` 光环均按执行蓝 `#38BDF8`、在听紫 `#818CF8`、待确认黄 `#F59E0B`、完成绿 `#10B981`、失败红 `#EF4444` 渲染**（已在 `NotificationController.badgeColorFor(snapshot)` 与 `Color.kt` 统一对齐）。
   - **方案 C 终态 6 秒收口 / 降级**：实测 `COMPLETED` 在 6.8 秒后 `dumpsys notification` 活跃记录归空、胶囊自动清场；`FAILED` 6.8 秒后顶部通知栏顶部稳定展示浅色毛玻璃标准通知 `小 D · 执行中断`（`id=1002`，`focusType=null`）。
   - **双击防重 & 杀进程恢复（Room 台账库直接校验）**：
     - 快速连点两次「确认执行」（间隔 80ms）：数据库仅生成 1 条 `CONFIRMED` 记录（`CFM-5027B22254`）与 1 条 `SUCCEEDED` 台账（`confirm:CFM-5027B22254:XD-7EAEF31E66-S4:EXTERNAL_ACTION`），任务安全跑完 `5/5`。
     - 待确认态点击「模拟中断」：校验进程确实退出（`PID 20075 -> 空`），重开 App 先写 `INTERRUPTED_VERIFYING` 核对事件，识别 `STARTED` 台账（`CFM-88F46F64CA`）后**未自动重放**，新签发 `CFM-2E25045DC5`（「中断后需要重新确认」）交回用户二次确认。
   - 结论：**方向一 Step 1 + Step 2 已达到验收基线，可交由 DSH 进入 Step 3（DeepSeek 真实模型规划与单工具调用闭环）**。

---

## 三、Step 3 代码审查与真机验收（通过 ✅）

1. **安全、迁移与前缀复审（通过）**
   - **`SecureKeyStore` / 脱敏链路**：Android Keystore `AES/GCM/NoPadding`（256-bit 随机 IV）+ `DeepSeekConfig.toString()` 脱敏 + `redactSecrets()` 对报错和日志剥离 `sk-` 与 `Bearer`；`UsageSummary.markdown()` 仅导出 token 用量、阶段与耗时，无 Key 或隐私正文。
   - **KV Cache 稳定前缀（`DeepSeekPrompt`）**：`SYSTEM_PROMPT` 与固定顺序的 `TOOLS_JSON`（`inspect_workspace_context` → `execute_external_action`）保持编译期静态常量，不拼时间/taskId/动态进度；历史与工具结果只在尾部追加。
   - **Room v2（`XiaoDDatabase.MIGRATION_1_2`）**：逐表逐索引比对 `app/schemas/.../2.json`，`llm_sessions` / `llm_messages` / `llm_usage_records` 建表 SQL 与索引/外键完全一致；新增 `INTERNET` 权限，未引入 `overlay/` 或 `SYSTEM_ALERT_WINDOW`。
   - **状态机与 UI**：`execute_external_action` 严格走 `TaskStateRepository.requestConfirmation()` 挂起并在确认后写台账执行；`SettingsSheetContent` 打开 `UsageSheet` 前先关闭设置抽屉，无重影弹窗。
2. **Antigravity 发现并修复的两个隐患**
   - **修复工具确认与后台循环并发竞态（[DeepSeekAgentExecutor.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/llm/DeepSeekAgentExecutor.kt)）**：此前 `AgentEngine.resolveTaskAction(CONFIRM)` 同时启动 `AgentTaskService`（触发 `runLoop -> processPendingTools`）并调用 `confirmPendingTool()`，但 `processPendingTools` 未加 `actionMutex` 锁，在外部动作 `1.6s` 执行期间二次进入会命中 `STARTED` 台账而误打「结果未知，拒绝自动重放」警告并退出循环。现改为 `processPendingTools` 统一受非重入 `actionMutex` 保护，内部复用 `processPendingToolsLocked`。
   - **修复压缩边界拆散 `tool` 对与已完成任务压缩后无法发请求（[LlmModels.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/llm/LlmModels.kt)、[AgentEngine.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/AgentEngine.kt)）**：
     - 新增 `ContextCompactor.safeCompactCount()`（补单测 1 项），避免保留窗口起点落在 `role = "tool"` 导致与前置 `assistant(tool_calls)` 拆散引发接口 400；
     - 之前 2 个工具的常规 DeepSeek 任务跑完即进入 `COMPLETED`（共 6 条消息），再点「压缩上下文」虽然落库 `postCompactionPending = true`，但旧任务已终态不会再发起 API 请求，导致面板 `POST_COMPACTION` 难以测到。现当在 `COMPLETED` 的 DeepSeek 任务上点击「压缩上下文」时，在保持原完成任务不可变的同时折叠旧消息为 `contextSummary` 并带着压缩摘要续开一轮关联任务，可直接实测真实 `POST_COMPACTION` 的 `hit / miss` 数据。
3. **小米 18 Pro（`<DEVICE_SERIAL>`）`v1 → v2` 迁移实测通过 ✅**
   - **已实测（`v0.2.0-step2 → v0.3.0-step3` 覆盖安装）**：安装 `app-debug.apk` 后冷启动成功拉起（`PID 19776` 无崩溃）；直查真机 Room 数据库确认 `PRAGMA user_version = 2`，新增 `llm_sessions`、`llm_messages`、`llm_usage_records` 三表就位，原有 **10 条** Step 2 历史任务全部保留（最新 `XD-F987CA443B / 整理今天的会议纪要与待办 / COMPLETED` 首屏正常渲染）。
4. **设置页上划与软键盘乱跳 Bug 修复（小米 18 Pro 实测通过 ✅）**
   - **问题复现与根因**：在 `<DEVICE_SERIAL>` 上通过截图与 `uiautomator dump` 复现：旧版 `ModalBottomSheet` 的嵌套拖拽手势与内层 `heightIn(max = 680.dp).verticalScroll()` 冲突，且缺少 `.navigationBarsPadding().imePadding()` 与 `adjustResize`，导致快速上划时面板回弹/UI 非空闲报错、顶部行裁切在拖拽条后方，且弹起软键盘时抽屉高度频繁跳变。
   - **已落位修复**：
     - [AndroidManifest.xml](file:///d:/gemini/DeskPetAgent/app/src/main/AndroidManifest.xml) 为 `.ui.MainActivity` 增加 `android:windowSoftInputMode="adjustResize"`；
     - [MainScreen.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/MainScreen.kt) 将 `showSettingsSheet` 从 `ModalBottomSheet` 改为窗内 `AnimatedVisibility` 空间底部面板（支持 `BackHandler` 与点击遮罩关闭、固定顶部 `"权限与澎湃超级岛配置 | 完成"` 标题栏），并将 `.navigationBarsPadding().imePadding()` 置于外层、`weight(1f, fill = false).verticalScroll(rememberScrollState())` 置于内层，避免手势拖拽与高度重算抖动；
     - `ConfigTextField` 改为整框点击触发 `FocusRequester`，并为密文 Key 输入补充 `"显示 / 隐藏"` 切换。
   - **构建与真机验证**：`.\gradlew.bat testDebugUnitTest assembleDebug lintDebug --no-daemon` 通过（`3m 1s`，单测 `32/32`，Lint `0 error / 35 warning`）；已安装至 `<DEVICE_SERIAL>` 实测连续上划到底（`缓存 / 用量面板` 稳定停靠且 `uiautomator` 正常空闲）、点击 `Base URL` 唤起输入法后底部贴齐键盘、再次上划不乱跳（说明：`API Key` 密文键盘会触发小米系统安全键盘 `FLAG_SECURE` 黑屏保护，属预期系统行为）。
5. **真实 Key 全链路与 Step 4 边缘回归（小米 18 Pro 实测通过 ✅）**
   - 已在真机全部闭环验收并通过，完整证据详见下方第四节。

---

## 四、Step 3 真机全链路实测 + Step 4 边缘回归与 Codex 交接摘要（通过 ✅）

1. **真实 Key 全链路真机验收发现并修复的 3 项关键问题**
   - **修复工具调用提示词自我拦截（[DeepSeekPrompt.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/llm/DeepSeekPrompt.kt)）**：首轮真机实测（`XD-A50C9396B7`）发现原 `SYSTEM_PROMPT` 写入「必须先获得用户确认」，导致 DeepSeek 模型只在纯文本复述索要确认而不调用 `execute_external_action`，进而无法触发超级岛弹窗。现明确声明「调用 `execute_external_action` 即会由系统在超级岛/通知栏向用户弹出确认框」，实测随后立即稳定触发 `inspect_workspace_context` → `execute_external_action` 双工具链。
   - **修复确认状态返回对象滞后根因（[TaskStateRepository.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/state/TaskStateRepository.kt)、[AgentEngine.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/AgentEngine.kt)）**：真机强杀测试曝光 `resolveConfirmation()` 先写入 DB 后仍返回更新前 `status = PENDING` 的 `request`（同时 `AgentEngine.simulateExternalInterruption()` 也传了旧对象），导致 `confirmPendingTool()` 直接命中「确认状态不是 CONFIRMED」而漏写 `STARTED` 台账。现统一在事务前构造 `updatedRequest`、落库并返回已更新状态对象，并在 `simulateExternalInterruption()` 传递 `result.confirmation`。
   - **修复用量明细行文字贴合（[MainScreen.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/MainScreen.kt)）**：在真机截图中发现 `UsageRecordRow` 左侧日期与右侧 `prompt` 紧贴（`12-05prompt 1103`），已补充 `Spacer(width = 10.dp)` 与 `TextOverflow.Ellipsis` 并实机截图复验。
2. **小米 18 Pro（`<DEVICE_SERIAL>`）真实 Key 全链路与 KV Cache 实测证据**
   - **连通性测试**：设置页点击「测试连通性（使用已保存配置）」，脱敏显示 `已保存 sk-****4da0`（测试过程中未改动/泄露用户 Key），实测 `连接成功 · 313ms · pong`（历史 3 次探活：`1903ms / 261ms / 313ms`）。
   - **双工具任务 + 原生超级岛确认 + 方案 C 收口（`XD-3333262968`）**：
     - 发起任务后 `Round 0` 自动执行只读 `inspect_workspace_context`（读取 8 条本地任务，`1/3` 完成）；`Round 1` 发起 `execute_external_action`（`send_message` → `Xiaoming` / `Dinner at 7pm`）挂起 `WAITING_CONFIRMATION`（`CFM-DD27877841`）；
     - 切回桌面可见顶部原生澎湃超级岛纯白小水滴胶囊；下拉通知中心可见琥珀色 `#F59E0B` 图标与「确认 / 拒绝 / 取消」操作按钮；点击通知栏「确认」后后台执行 `1.6s`，写入 **1 条** `SUCCEEDED` 台账，结果回传 DeepSeek 完成 `Round 2` 总结，通知卡切绿 `#10B981`「任务已完成」并于 6 秒后按方案 C 自动清场。
   - **强杀恢复 + 拒绝不重放（`XD-5401201003`）**：确认执行写入 `STARTED` 台账（`CFM-6467E03F92`）中途强杀进程（`PID 15581`），重启 App 自动进入 `INTERRUPTED_VERIFYING`，识别未知状态台账后交回新确认卡 `CFM-8BBA0B71C0`（「上次外部动作结果未知，已交回你二次确认；小 D 不会自动重放」），点击「暂不执行」安全终结为 `REJECTED`，`execution_ledger` 始终仅有原 `STARTED` 记录且 `pendingToolCallsJson` 清空，**零重复外发**。
   - **上下文压缩与真实 KV Cache 三阶段测量（`llm_usage_records`）**：
     - 在已完成双工具任务 `XD-3333262968` 上触发「压缩上下文」，续开 `XD-30A2514902` 发起 `POST_COMPACTION` 请求并带回摘要语义回答；打开「缓存 / 用量」面板实测「复制 Markdown 摘要（不含 Key）」切换为 `已复制 Markdown 摘要`。
     - **库内实测汇总（正式请求共 15 次，不含 3 次探活）**：累计 `hit 7552 / miss 4721`（总命中率 **61.5%**）：
       - `COLD_START`（9 次）：`hit 3328 / miss 2645`（`55.7%`，均值 `1287ms`；更新系统前缀后真冷启动 `XD-3333262968#0` 为 `hit 0 / miss 700`）；
       - `MULTI_TURN`（5 次）：`hit 3584 / miss 1560`（`69.7%`，均值 `1026ms`；单任务 `XD-3333262968#1/#2` 连续攀升至 `58.0%`（`640/1103`）与 `80.1%`（`1024/1279`））；
       - `POST_COMPACTION`（1 次，`XD-30A2514902`）：`hit 640 / miss 516`（`55.4%`，`1843ms`），静态 System Prompt + Tool Schema 前缀在压缩后仍保持完整 KV Cache 命中。
3. **Step 4 边缘异常与自动化回归（通过 ✅）**
   - **单测补全（`DeepSeekClientTest` 增补 3 项，总计 35/35）**：覆盖无 Key 不发请求即拦截（401）、HTTP `402` 余额不足、`429` 限流、`SocketTimeoutException` 超时映射，且异常与 Markdown 均不含 `sk-*` 明文。
   - **真机边缘演练**：开启设置页「离线模拟模式」发起任务验证立即走 `SimulatedAgentExecutor` 兜底（无 `llm_sessions` 记录）后恢复关闭；通过 `appops set com.xiaod.agent POST_NOTIFICATION ignore` 演练运行中撤权并触发任务，确认进程（`PID 16327`）零崩溃后恢复 `allow` 并重置视图。
4. **交付 Codex 审计结论**
   - 对照 [TASKS.md](file:///d:/gemini/DeskPetAgent/TASKS.md) 方向一「Agent 框架」三条通过条件已**全部达成并真机留痕**，可正式提交 Codex 验收。

---

## 五、方向一整改收口、对话界面改版与真机复验结果（`0.4.0-phase1-r2` · 同包真机复验全部通过 ✅）

针对 Codex 2026-12-05 复核指出的四项框架漏洞、五段式缓存统计与对话优先界面改版，全部代码修复、左侧滑出对话侧边栏重构、Room `v3` 迁移与 41 项自动化单测已完成；唯一交付 APK（`versionCode 4 / 0.4.0-phase1-r2`，SHA-256 `64B0D4DF76F069A17A6F4ADB4856CFD87AAFFD76025555E1E5CE14E90D8F1C6F`）已安装至小米 18 Pro（`<DEVICE_SERIAL>`）且真机包体 SHA-256 与本地构建产物逐字节一致：

1. **固定动作身份与确认绑定（`actionId` + `toolCallId` + `actionFingerprint`）**
   - 在 [TaskModels.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/model/TaskModels.kt)、[AgentEntities.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/data/AgentEntities.kt)、[XiaoDDatabase.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/data/XiaoDDatabase.kt) 落地 `MIGRATION_2_3`（schema `v3`）：`ConfirmationEntity` 与 `ExecutionLedgerEntity` 均持久化 `actionId / toolCallId / actionFingerprint`；`execution_ledger.idempotencyKey` 由临时 `confirmationId` 改为绑定 `"action:$taskId:$resolvedActionId:$resolvedFingerprint"`，并对 `v2` 存量行自动回填 `actionId`。
   - **彻底修复同步骤借用旧确认/旧结果漏洞**：重构 [DeepSeekAgentExecutor.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/llm/DeepSeekAgentExecutor.kt) 与 [SimulatedAgentExecutor.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/engine/SimulatedAgentExecutor.kt)，严格按 `(taskId, actionId)` + 参数指纹校验查询确认与台账；同一任务先后提议两个不同动作（「给甲发 A」→「给乙发 B」）或目标/正文变化时，第二个动作必独立弹窗确认，绝不复用前一个成功台账；通知 Action Intent（[TaskActionReceiver.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/notify/TaskActionReceiver.kt)）一并校验 `expectedFingerprint`。
2. **中断后核对拦截、未知台账锁定与终态回答直恢复**
   - [AgentStateMachine.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/engine/AgentStateMachine.kt) 新增 `UNCERTAIN_LEDGER_BLOCKED` 与 `ACTION_FINGERPRINT_MISMATCH`。若外部动作在 `STARTED / UNKNOWN` 中断，[TaskStateRepository.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/state/TaskStateRepository.kt) 恢复时保留原 `actionId / target / content` 与 `uncertainRecovery = true`；即使重新发卡后再点普通「确认执行」，也被原动作去重台账直接拦截，必须由用户通过「我已核实完成·继续 / 中止并取消」（`resolveUncertainAction`）显式处置，且不再重复执行外发动作。
   - 若崩溃前模型已把最终答复（`assistant` 无 `toolCalls`）写入 `llm_messages`，恢复流程直接从持久化记录还原 `COMPLETED` 与完整回复，不重调 DeepSeek API。
3. **正常界面取消、联调严格隔离、服务地址与跨任务隐私隔离、锁屏脱敏与五段式缓存**
   - **常规取消与迟到回调拦截**：对话流任务卡与底栏均提供直接「取消任务 / ■ 停止」按钮，后台进行中通知栏同步露出「取消」按钮；[DeepSeekClient.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/llm/DeepSeekClient.kt) 在协程取消时主动 `disconnect()` 断开在途连接，`runLoop` 回调写库前校验 `!phase.isTerminal` 防止已取消任务复活。
   - **联调隔离**：原首页「状态联调控制台」迁出至「设置 → 实验室与联调工具」，且 `TaskEntity.isTestTask` 硬隔离——`advanceOneStep / requestDemoConfirmation / simulateExternalInterruption / completeDemo / failDemo` 对普通任务（`isTestTask = false`）拒绝生效；实验室支持「回妈妈（单动作）」与「甲 / 乙双动作」测试任务。
   - **服务地址与凭据绑定**：`LlmSessionEntity` 持久化 `credentialFingerprint`；切换 Base URL 或清空凭据时（[AgentEngine.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/AgentEngine.kt)），`onProviderConfigChanged()` 与执行前校验锁定并隔离旧会话，不把旧上下文或原 Key 送往新服务。
   - **上下文隐私与锁屏脱敏**：[AppPreferences.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/AppPreferences.kt) 新增 `allowCrossTaskContext`（默认关闭），`inspect_workspace_context` 默认仅访问当前任务范围，即使开启也只读非离线 DeepSeek 标题摘要；[NotificationController.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/notify/NotificationController.kt) 改用 `VISIBILITY_PRIVATE + publicVersion` 与锁屏 `isKeyguardLocked` 判定，锁屏仅露必要状态，且超长正文（> 80 字）或未知恢复态在通知快捷栏收敛为「看详情」以免盲确。
   - **五段式缓存统计**：[DeepSeekModels.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/llm/DeepSeekModels.kt) 与 [UsageSummary.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/llm/UsageSummary.kt) 细分 `SERVER_COLD_START`、`TASK_FIRST_TURN`、`TOOL_LOOP_TURN`、`FOLLOW_UP_TURN`、`COMPACTION_CALL`、`POST_COMPACTION`（保留历史 `COLD_START / MULTI_TURN` 基线兼容），并实装同会话原上下文追问（`submitUserMessage → reopenForFollowUp`）。
4. **Claude 风格暖浅/深双色对话优先界面与交互打磨（[Color.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/theme/Color.kt)、[Theme.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/theme/Theme.kt)、[ChatUiComponents.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/ChatUiComponents.kt)、[OverlaySheets.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/OverlaySheets.kt)、[MainScreen.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/MainScreen.kt)）**
   - 参考 Claude 手机版暖色留白（暖米白 `#FAF7F2` 主画布 / 暖炭 `#131417` 深色模式共用同一结构，可在设置切换），保留小 D 露珠头像（顶栏徽标与欢迎态头像），接入 MiniiChat 式对话流/输入栏/发送停止切换、RikkaHub 式工具绑定确认卡（展示 `actionId`、目标、完整正文与轻 Markdown）、以及 Droy 风格语音待命入口（方向二就位），将时间线与测试联调全部收纳进设置抽屉。
   - **真机参考图对齐与顺手度/并发修复**：对齐用户提供的 DeepSeek / ChatGPT 移动版侧栏截图（[XiaoDGlyphs.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/XiaoDGlyphs.kt)、[MainScreen.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/MainScreen.kt)、[OverlaySheets.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/OverlaySheets.kt)），将历史对话从底部大卡片抽屉重构为**左侧平推滑出对话侧边栏**——支持主屏任意位置右滑呼出或点击顶栏左侧 `＝ + 小 D 头像` 打开（主聊天画布平滑右移露微圆角边界），侧栏顶部提供「搜索对话内容…」、中间按「进行中 / 今天 / 7 天内 / 更早」展示纯文本单行历史对话（测试任务默认折叠不抢日常视野）、底部配备「新对话」主胶囊与「小 D · 设置」按钮；顶栏精简为 `＝ + 小 D · 超级岛`、`新对话` 与设置入口。同步完成欢迎页 `FlowRow` 换行防裁切、等待确认自动收起键盘、设置抽屉 `NestedScrollSource.UserInput` 拖动失焦与 `decorationBox` 防「上划过度乱跳」、「离线模拟模式」即时生效，并修复通知点确认与 FGS 重入并行 `runLoop` 竞态。
5. **最新构建与自动化校验（最终代码修改后实测）**
   - `.\gradlew.bat testDebugUnitTest assembleDebug lintDebug --no-daemon`：**BUILD SUCCESSFUL**（`2m 26s`）
   - 单元测试：**41/41 通过**（`AgentStateMachineTest` 15 + `ContextCompactorTest` 5 + `DeepSeekClientTest` 7 + `DeepSeekPromptTest` 3 + `DeepSeekResponseParserTest` 3 + `DeepSeekToolPolicyTest` 6 + `UsageSummaryTest` 2）
   - Lint：**0 error / 38 warning**
   - 交付包与真机已安装产物逐字节一致：`64B0D4DF76F069A17A6F4ADB4856CFD87AAFFD76025555E1E5CE14E90D8F1C6F`
6. **小米 18 Pro（`<DEVICE_SERIAL>`）真机复验实证**
   - **侧栏、双色主题与手势**：实测 `64B0D4DF...` 包体点击左上角 `＝ + 小 D 头像` 及主界面右滑均平滑打开左侧会话侧边栏、点右侧露边画布/左滑收起，验证顶部关键字搜索（`David`）、点击历史对话跳转展开、底部「新对话」与「设置」，以及暖浅/深空暗夜双套侧栏视觉；Settings 聚焦后连续快速上划无乱跳。
   - **覆盖迁移**：`v2 → v3` 覆盖安装直接升至 `PRAGMA user_version = 3`，完整保留存量任务、`execution_ledger / confirmations`（含 `actionId` 回填）、用量记录与脱敏凭据 `sk-****4da0`。
   - **双动作独立确认与防篡改/防重**：在最终 `64B0D4DF...` 构建上实测「甲 / 乙双动作」完成（`XD-377069BEEA`：`COMPLETED / 100%`，`LEDGER` 各自独立 `SUCCEEDED`），并已于同框架核对通知栏点确认、旧 `CFM` / 错指纹广播拦截与零并发重入。
   - **强杀中断拦截、普通界面取消与隔离**：在最终 `64B0D4DF...` 构建上实测强杀「回妈妈」测试任务（`XD-FA30B4953B`）重启保留原目标与正文；直接向恢复出的确认卡广播普通 `TaskAction.CONFIRM` 被 `STARTED` 防重台账严格拦截；点「我已核实完成·继续」后原台账推进为单一 `SUCCEEDED` 完结（未重放）。常规取消与实验室非测试隔离已一并实测通过。
   - **真实 Key、同会话追问、压缩与隐私边界**：连通性测试 `pong`；实测 `XD-2F9BE25C30` 在 `allowCrossTaskContext = false` 下读取只读上下文（`scope = current_task_only`）并调用外部动作一次完成、同会话追问两轮与压缩（累计 29 条 `llm_usage_records` 涵盖 `TASK_FIRST_TURN` `69.6%`、`TOOL_LOOP_TURN` `80.7%`、`FOLLOW_UP_TURN` `83.8%`、`COMPACTION_CALL` 与 `POST_COMPACTION` `57.6%`）；临时变更 `Base URL` 隔离锁定会话 `XD-CD64E3BD13` 后已恢复 `https://api.deepseek.com`；`publicVersion` 锁屏脱敏与原生超级岛全部校验完成。真机已复位默认「跟随系统」、正常服务地址与空白欢迎页。

---

## 六、方向二「亮屏语音与系统入口」代码阶段（DSH · 2026-12-05，待真机）

**结论先说**：语音适配层、microphone FGS、端侧识别/TTS/音频焦点、语音确认门禁、通知与设置 UI 已落位；`0.5.0-phase2-r1` 通过 **55/55** 单测、`assembleDebug`、`lintDebug 0 error / 43 warning`。**当前 `adb devices` 为空，未做任何方向二真机验收，也没有真机安装包 SHA-256 可对比；不把方向二标记为通过。**

1. **权限与生命周期**
   - `AndroidManifest.xml` 新增 `RECORD_AUDIO`、`FOREGROUND_SERVICE_MICROPHONE` 与 `VoiceStandbyService`（`foregroundServiceType="microphone"`）；未新增 `SYSTEM_ALERT_WINDOW`/`overlay/`。
   - 仅由 `MainActivity` 可见用户在欢迎芯片、底栏麦克风、设置页操作后请求权限并启动服务；服务 `START_NOT_STICKY`，不在后台自行拉起，避免 Android 14+ while-in-use 违规启动。
   - `VoiceStandbyService` 以 microphone FGS 通知宿主（独立 ID `1003`，`VISIBILITY_PRIVATE + publicVersion` 锁屏脱敏），与任务通知 `1001` 分离；通知提供「停止待命」，暂停/受限/权限撤回态提供「重开待命」。
   - `ACTION_SCREEN_OFF` 立即 `cancel + destroy` 识别器、停止 TTS、释放音频焦点并更新「锁屏暂停」；`ACTION_USER_PRESENT` 解锁后尝试恢复，若 `SecurityException`/OEM 限制则转为「系统限制后台麦克风」，要求用户点重开。
   - 识别启动前与每次重启均检查 `RECORD_AUDIO`；`ERROR_INSUFFICIENT_PERMISSIONS`、Activity `ON_RESUME` 与系统撤回都会收口为 `STOPPED_PERMISSION_REVOKED`，不崩溃、不继续采集。

2. **端侧识别与隐私边界**
   - 严格使用 `SpeechRecognizer.createOnDeviceSpeechRecognizer(context)`；`VoiceCapabilityProbe` 在 API < 33 或 `isOnDeviceRecognitionAvailable == false` 时把功能置为不可用，**没有 `createSpeechRecognizer` 云端回退，也没有把未唤醒环境声上传**。Manifest 增加 `RecognitionService` / `TTS_SERVICE` 的 `<queries>`，避免 Android 11+ 包可见性隐藏系统端侧引擎。
   - `VoiceStandbyState` 覆盖 `OFF / STARTING / STANDBY / WAKE_ACK / LISTENING_COMMAND / PROCESSING / AWAITING_CONFIRM_SPEAKING / LISTENING_CONFIRMATION / PAUSED_LOCKED / STOPPED_PERMISSION_REVOKED / STOPPED_UNAVAILABLE / STOPPED_BACKGROUND_RESTRICTED / ERROR`；纯 `VoiceStateMachine`、`VoiceCommandParser`、`VoiceConfirmationGate`、`VoiceEchoGuard` 均已抽离并单测。
   - 唤醒词要求同一句（或连续识别结果）出现两次「小 D / 小滴 / 小迪」；仅唤醒词不创建任务。唤醒后 TTS「在呢」→ 450ms 护窗 → 指令窗；超时/空指令自动回待命，0 任务落库。

3. **语音确认与防自激/防视频台词**
   - 语音指令统一交 `AgentEngine.submitUserMessage`；不新建平行任务状态机。任务确认出现且 `needsConfirmation && !uncertainRecovery` 时，读取 `actionTarget/actionContent` 复述「给妈妈发送吃过了」。
   - TTS 复述期间及护窗内识别器已销毁；TTS 完成后才重建，避免小 D 自己把自己确认。
   - 确认门禁同时校验：状态必须是 `LISTENING_CONFIRMATION`、快照仍是同一 `taskId`、`confirmationId` 未变、`actionFingerprint` 非空且完全一致、非 uncertain recovery；通过后才把 `expectedFingerprint` 连同 `TaskAction.CONFIRM/REJECT/CANCEL` 交给现有 `resolveTaskAction`。
   - 播报/确认窗短暂请求 `AUDIOFOCUS_GAIN_TRANSIENT`，让视频暂停或压低；若媒体仍在响或焦点未拿到，确认解析切 strict，要求台词带目标/正文或唤醒前缀，宁可要求用户再说一次，也不接受视频孤立的「发吧」。
   - 「不发了 / 别发 / 算了 / 拒绝」优先于确认词；`uncertainRecovery` 只提示回应用内核对，语音直接确认会被 gate 拒绝。

4. **通知、超级岛与 UI**
   - 唤醒时在无任务态复用 `TaskSnapshot.listening`，因此现有原生超级岛/焦点通知可显示「在听」；任务进度/待确认/终态仍由原 `NotificationController` 驱动。有任务时不拿语音「在听」覆盖任务通知。
   - 欢迎页 `语音待命（方向二）` 芯片动态显示已开启/当前状态，增加「单轮说话」；底栏麦克风点按开关连续待命、长按单轮；设置页新增麦克风权限卡、连续待命开关、能力探测、单轮按钮、系统设置与限制说明。左滑会话侧边栏、双主题、设置抽屉滚动/防跳动与底栏风格未改。
   - 通知锁定屏仅显示通用「语音服务运行中，解锁查看」，不出现「妈妈 / 吃过了」等正文；任务确认通知沿用既有锁屏脱敏。

5. **验证与未完成项（`0.5.0-phase2-r1` 基线）**
   - `.\gradlew.bat testDebugUnitTest assembleDebug lintDebug --no-daemon`：**BUILD SUCCESSFUL**；**55/55** 单测（原 41 + VoiceLogic 9 + TaskIntentParser 5）；Lint **0 error / 43 warning**。
   - APK：`0.5.0-phase2-r1`（versionCode 5），本地 SHA-256 `E5E6A067CB060BB97F19075C1193DE223634EB1BC95387B139348644009E73B5`。
   - **真机基线探针结论**：接入 `<DEVICE_SERIAL>` 后实测安装包 SHA-256 一致，但小米 18 Pro 返回 `SpeechRecognizer.isOnDeviceRecognitionAvailable == false`（系统 `com.xiaomi.mibrain.speech/.asr.AsrService` 无开放端侧识别权限且无 Google 端侧语音包），控制器按零云端回退规则严格收口为 `STOPPED_UNAVAILABLE`。据此按原定预案切入下述 `0.5.0-phase2-r2` 内嵌离线方案。

---

## 七、方向二端侧离线引擎落地与小米 18 Pro 真机实测（`0.5.0-phase2-r2`）

1. **内嵌 Sherpa-ONNX 离线 KWS + 流式 Zipformer 中文 ASR**
   - 接入 [sherpa-onnx.aar](file:///d:/gemini/DeskPetAgent/app/libs/sherpa-onnx.aar)（`v2.0.3` 静态链接 onnxruntime，[app/build.gradle.kts](file:///d:/gemini/DeskPetAgent/app/build.gradle.kts) 配置 `abiFilters += "arm64-v8a"` 与 `noCompress += listOf("onnx", "txt")`），内置中文 KWS 3.3M `int8` 模型与 [keywords.txt](file:///d:/gemini/DeskPetAgent/app/src/main/assets/sherpa-voice/kws/keywords.txt)（覆盖「小 D 小 D / 小弟小弟 / 小低 / 小迪 / 小底」声调与混合组合，要求两次命中），以及流式 14M `int8` Zipformer 中文 ASR 模型。
   - 新增 [SherpaOnnxVoiceEngine.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/voice/SherpaOnnxVoiceEngine.kt)：单线程序列化采集会话管理、模型常驻预热（`SherpaModelHolder`）、`AudioRecord`（`AUDIO_SOURCE_VOICE_RECOGNITION`，16kHz Mono PCM16）、周期性与 `AppOpsManager.OnOpChangedListener` 双重权限检测、`stop()/destroy()` 同步停止与释放录音句柄，所有事件切回 Main Looper；[OnDeviceSpeechRecognizer.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/voice/OnDeviceSpeechRecognizer.kt) 与 `VoiceCapabilityProbe` 优先探测内嵌离线能力并保留严格零云端回退策略。
   - 修正 [VoiceStandbyController.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/voice/VoiceStandbyController.kt)（`ACTION_SCREEN_ON` 未锁屏时直接触发恢复、动作执行完播报 `speakingActionAck` 时序互斥与 `resumeStandbyOrStop()` 自动续接 KWS、`AppOpsManager.startWatchingMode` 监听）、[VoiceModels.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/voice/VoiceModels.kt)（兼容实测 14M ASR 对 `"小 D 小 D"` 输出 `"小弟小弟"` 及 `"给妈妈发把"` 同音清洗与严格确认解析，同时保留 `"给小弟发消息"` 等非唤醒用法不被误删），并将 [MainActivity.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/MainActivity.kt) / `SherpaOnnxVoiceEngine` 权限判断统一改用 `PermissionChecker.checkSelfPermission` 以精确识别 `--uid` `appops ignore` 撤权。
   - 更新 [verify-voice-device.ps1](file:///d:/gemini/DeskPetAgent/tools/verify-voice-device.ps1) 增加 `--uid` 级 `appops RECORD_AUDIO ignore/foreground` 与 `SherpaVoiceEngine` 日志采集。

2. **构建、单测与真机仪器测试（最终提交包）**
   - `.\gradlew.bat testDebugUnitTest assembleDebug lintDebug connectedDebugAndroidTest --no-daemon`：**BUILD SUCCESSFUL**（`2m 29s`）。
   - **JVM 单测 56/56 通过**：`AgentStateMachineTest` 15 + `TaskIntentParserTest` 5 + `ContextCompactorTest` 5 + `DeepSeekClientTest` 7 + `DeepSeekPromptTest` 3 + `DeepSeekResponseParserTest` 3 + `DeepSeekToolPolicyTest` 6 + `UsageSummaryTest` 2 + `VoiceLogicTest` 10（`0` 失败、`0` 跳过）。
   - **真机仪器测试 3/3 通过**（`M610BB - 17` / `<DEVICE_SERIAL>`，[SherpaOfflinePipelineInstrumentedTest.kt](file:///d:/gemini/DeskPetAgent/app/src/androidTest/java/com/xiaod/agent/core/voice/SherpaOfflinePipelineInstrumentedTest.kt)，`1.327s`）：
     - `deviceReportsEmbeddedSherpaOfflineCapability`（`0.004s`）：验证真机端侧离线能力 `embeddedOfflineAvailable == true`。
     - `bundledKwsRejectsSingleHitAndDetectsDoubleWakeAcrossVoices`（`1.004s`）：单次提及「小 D」负样本（`01_single_wake_neg.wav`）**0 次误唤醒**；男女声两次「小弟小弟 / 小 D 小 D」（`02_wake_yaoyao.wav` / `02_wake_kangkang.wav`）均准确命中 `@小D小D` 且 `cleanCommand == null`。
     - `bundledZipformerAsrTranscribesCommandAndConfirmationSafely`（`0.319s`）：端侧流式识别将 `03_cmd_mom.wav` 转写为「帮我回妈妈说吃过了」并映射 `妈妈 / 吃过了 / SEND_MESSAGE`；`04_confirm.wav`（「发吧」）正常模式 `CONFIRM` / `strictContext = true` 拦截为 `NONE`；`04_confirm_strict.wav` 转写为「给妈妈发把」并在 `strictContext = true` 下通过 `CONFIRM`；`05_reject.wav` 命中 `REJECT`。
   - **Lint**：`0 errors, 45 warnings`。
   - **交付 APK 与真机一致性**：`app/build/outputs/apk/debug/app-debug.apk`（`84.34 MB`），本地与 `<DEVICE_SERIAL>` `/data/app/.../base.apk` SHA-256 均为 `11210613f08f324d9e945240cf1249d45b1024981e6dca631a6b738378519762`（`SHA256_MATCH=True`）。

3. **小米 18 Pro（`<DEVICE_SERIAL>`）同包真机实测结果**
   - **侧栏复用、端侧状态与 `microphone` 前台服务**：点击左上角打开方向一左侧平推会话侧边栏正常；底栏点击麦克风开关开启待命后，`VoiceStandbyService` 以 `isForeground=true foregroundId=1003 types=0x00000080` 运行，通知 `1003` 配置 `VISIBILITY_PRIVATE` 与脱敏 `publicVersion`（锁屏仅显示「语音服务运行中，解锁查看」），`AudioRecord` 以 `AUDIO_SOURCE_VOICE_RECOGNITION`、`16000Hz` PCM16 正常采集。
   - **切至后台持续待命**：按 Home 切到小米桌面（`com.miui.home/...Launcher` 前台）后，`appops get com.xiaod.agent RECORD_AUDIO` 持续为 `(running)`，`VoiceStandbyService` 稳定在线。
   - **熄屏停采与解锁自动恢复**：`KEYCODE_SLEEP` 熄屏后立即 `AudioRecord.stop()` 并关闭轨、`1003` 切换为琥珀色双操作按钮（含「重开待命 / 停止待命」）；`KEYCODE_WAKEUP` + 划屏解锁后自动恢复 `AudioRecord` 采集、`1003` 恢复靛蓝待命态。
   - **权限撤权硬停采**：执行 `appops set --uid com.xiaod.agent RECORD_AUDIO ignore` 后 1 秒内停止并销毁 `AudioRecord`，通知 `1003` 切换为红色 `STOPPED_PERMISSION_REVOKED`，原进程 `PID 23327` 零崩溃；收尾已恢复授权并关闭待命释放麦克风，真机残留 `com.xiaod.agent.test` 未保留（仅 `package:com.xiaod.agent`）。

4. **待人工终验项（未伪造通过）**
   - **实人开口跨 App 与前台视频同播端到端体验**：上述 KWS/ASR/strictContext 已在同包通过硬件仪器测试与 10 条 WAV 样本验证、跨桌面/熄解锁/撤权/深链拦截与底栏免唤醒已实机跑通；尚待你（或验收者）在实际播放视频对白的前台 App 下真人开口完成 `CODE_AUDIT_STANDARD.md` §6 S1–S8 现场走查（含口述后 **手动点击屏幕或通知栏确认完成**）。

---

## 八、方向二审计整改闭环与复验实证（`0.5.0-phase2-r3`）

针对 `AUDIT_REPORT_2026-12-06.md` 指出的 3 项 P0、7 项 P1、11 项 P2 及 3 项 P3，并结合用户锁定的两项产品边界（**确认仅允许手动点击，不通过语音识别确认**；**输入框旁麦克风点击直接听指令，无需喊「小 D 小 D」**），已逐项修复并留证：

1. **P0 全数关闭（`AUD-001` ~ `AUD-003`）**
   - **手工点击确认唯一性（+ `AUD-001/002`）**：在 [VoiceModels.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/voice/VoiceModels.kt)、[VoiceStandbyController.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/voice/VoiceStandbyController.kt) 与 [AgentEngine.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/AgentEngine.kt) 三层锁死：**VoiceStandbyController 不再打开语音确认收音，仅由 TTS 播报目标/正文后返回待命/收口等待手动点击**；`VoiceConfirmationGate` 默认 `MANUAL_TAP_ONLY_POLICY = true`；`AgentEngine.resolveTaskAction` 拒绝来自 `"语音"` 的 `CONFIRM`。同时 `VoiceCommandParser` 同步修复 strict 单次/尾随唤醒绕过（仅接受目标/正文复述或句首双唤醒前缀）与 `"不要确认发送"`/`"先别确认执行"` 等否定句优先判 `REJECT`。
   - **移除导出深链外部启麦入口（`AUD-003`）**：清理 [MainActivity.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/MainActivity.kt) 的 `EXTRA_START_VOICE` 与 [NotificationController.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/notify/NotificationController.kt) 的 `putExtra(EXTRA_START_VOICE)`；深链与通知点击只打开应用详情，绝不触发 `VoiceStandbyService`。已在 `<DEVICE_SERIAL>` 实测 `am start -a android.intent.action.VIEW -d xiaod://task/... --ez ...START_VOICE true` 无法拉起 FGS。
   - **输入栏点按免唤醒直录**：[MainActivity.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/MainActivity.kt) 将 `onMicClick` 改接直接指令输入 `onInputBarMicClick`（点击即开 `LISTENING_COMMAND`，`AudioRecord` `frameCount 2560`，无需喊「小 D 小 D」；再点即取消），长按 `onMicLongClick` 开关跨应用连续唤醒待命，并同步更新 [ChatUiComponents.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/ChatUiComponents.kt) 与 [OverlaySheets.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/OverlaySheets.kt) 文案。

2. **P1 与 P2/P3 整改清单（`AUD-004` ~ `AUD-023`）**
   - **`AUD-004` APK 可复现性**：定位前包漂移来自非全清构建，现以 `--rerun-tasks` 两次连续打包实测完全一致：`88,224,108 B`，SHA-256 `c08014120895913558ea6b2d0295f9dcb9219725067977cb51b4a8e2c1fe4a2c`（并与 `<DEVICE_SERIAL>` `DEVICE_PARITY=True`）；`sherpa-onnx.aar` SHA-256 为 `7744a3a8f08f017d59c2d8ed8d9b700345561f5abe9f4e06dc6eaef3a0b977b4`。
   - **`AUD-005` 意图目标解析**：重写 [TaskIntentParser.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/engine/TaskIntentParser.kt)，优先抽取语法上的显式收件人并切除「发消息/发送消息/发微信」动词后缀，已知联系人仅作兜底；新增单测覆盖 `"给小明发消息"`、`"给小明发送消息"`、`"给小明发送消息，妈妈也看"`。
   - **`AUD-006 / AUD-022` 离线探测与 Lint**：[SherpaOnnxVoiceEngine.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/voice/SherpaOnnxVoiceEngine.kt) 仅在 `System.loadLibrary("sherpa-onnx-jni")` 与全部资产均就绪后缓存 `true`，失败允许重试；清除冗余 `SDK_INT < 29` 死分支并补全 `@SuppressLint("MissingPermission")` 局部安全说明，Lint 降至 `0 error / 44 warning`。
   - **`AUD-007 / AUD-014` 迁移与空指纹失败关闭**：[XiaoDDatabase.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/data/XiaoDDatabase.kt) `MIGRATION_2_3` 为历史行回填 `legacy:<actionId>` 指纹并将遗留 `PENDING` 确认标为 `uncertainRecovery=1`；[AgentStateMachine.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/engine/AgentStateMachine.kt) 对空 `actionFingerprint` / 空 `expectedFingerprint` 的 `CONFIRM` 统一失败关闭返回 `ACTION_FINGERPRINT_MISMATCH`；[TaskActionReceiver.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/notify/TaskActionReceiver.kt) 拒绝无指纹 `CONFIRM` 广播。
   - **`AUD-008 / AUD-009 / AUD-023` 语音状态机与任务绑定**：抽离纯 Kotlin [VoiceSessionCoordinator.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/voice/VoiceSessionCoordinator.kt) 与 [VoiceSessionCoordinatorTest.kt](file:///d:/gemini/DeskPetAgent/app/src/test/java/com/xiaod/agent/core/voice/VoiceSessionCoordinatorTest.kt)（5 项单测），消除全部 `setState` 旁路与未使用枚举事件；`AgentEngine.submitUserMessage` 显式回调 `boundTaskId` 按 `submissionId` 关联任务，超时文本明确区分“已绑定后台处理中”与“未取得新任务”。
   - **`AUD-010` 备份隐私**：[AndroidManifest.xml](file:///d:/gemini/DeskPetAgent/app/src/main/AndroidManifest.xml) 设 `android:allowBackup="false"` 并配套 [backup_rules.xml](file:///d:/gemini/DeskPetAgent/app/src/main/res/xml/backup_rules.xml) 与 [data_extraction_rules.xml](file:///d:/gemini/DeskPetAgent/app/src/main/res/xml/data_extraction_rules.xml) 排除数据库/偏好/文件目录。
   - **`AUD-011 ~ AUD-021` 加固**：修复 `VoiceTts` 同步回调竞态、`NotificationController` `lastAlertTaskId` 清 `1002` 遗留、`AgentTaskService` 前台启动失败降级通知、`SherpaModelHolder.releaseIfIdle()` 关闭待命释放原生模型、`DeepSeekAgentExecutor` 部分畸形工具调用保底与空凭据指纹判定、`DeepSeekConfig` URL userinfo/query 及扩展凭据脱敏、[proguard-rules.pro](file:///d:/gemini/DeskPetAgent/app/proguard-rules.pro) 清理废弃规则并保活 Sherpa 类、[verify-voice-device.ps1](file:///d:/gemini/DeskPetAgent/tools/verify-voice-device.ps1) 增加 `-AdbPath`/`-NonInteractive`、修复 PowerShell 数组正则及参数透传并已在 `build/voice-device-evidence/20261206-224312` 实测退出 `0`。

3. **`<DEVICE_SERIAL>` 同包复验摘要（`c0801412...`）**
   - `connectedDebugAndroidTest` **3/3**（`1.876s`）、`verify-voice-device.ps1 -NonInteractive` 退出 `0`（`byte_identical=True`）、深链 `START_VOICE=true` 无法启动 FGS、点按输入栏麦克风免唤醒直接进入 `COMMAND`（`frameCount 2560`）、长按开启 `STANDBY`（`1003`）、桌面后台持续 `(running)`、熄屏停采、划屏回前台自动恢复，以及主动采集期间执行 `appops set --uid com.xiaod.agent RECORD_AUDIO ignore` 后约 `1.04s` 销毁 `AudioRecord` 并切换红态（`PID 18736` 零崩溃）。收尾已恢复授权并停止服务使手机处于洁净待测态。

---

## 第九节：`0.5.0-phase2-r4` 二次独立复核整改闭环（`REM-001` ~ `REM-008`）

1. **P1 与验收标准闭环（`REM-001` ~ `REM-003`）**
   - **`REM-001` 意图目标与非短信回电区分**：更新 [TaskIntentParser.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/engine/TaskIntentParser.kt) 与 [TaskIntentParserTest.kt](file:///d:/gemini/DeskPetAgent/app/src/test/java/com/xiaod/agent/core/engine/TaskIntentParserTest.kt)——剔除 `"回答..."`、`"...回电话"` 等非短信句式误判为 `SEND_MESSAGE`，收件人抽取剥离前导量词（`"回复一下妈妈"` → `"妈妈"`）与尾随回信后缀（`"给妈妈回消息"` → `"妈妈"`、`"给小明回条消息"` → `"小明"`），全部 5 组审计回归用例现已写入单测通过。
   - **`REM-002` Room `v3 → v4` 迁移与旧空指纹闭环**：[XiaoDDatabase.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/data/XiaoDDatabase.kt) 升版至 `version = 4` 并新增 `MIGRATION_3_4`（抽取共享 `backfillLegacyIdentities`，使已装旧 v3 设备升级时也能统一回填 `legacy:<actionId>` 并把遗留 `PENDING` 确认标为 `uncertainRecovery=1`），导出 [4.json](file:///d:/gemini/DeskPetAgent/app/schemas/com.xiaod.agent.core.data.XiaoDDatabase/4.json)；[TaskStateRepository.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/state/TaskStateRepository.kt) `resolveUncertainAction` 允许对无原执行台账的历史待确认安全中止取消，[ChatUiComponents.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/ChatUiComponents.kt) 为 `legacy:` 确认卡展示专属核对/中止指引而非普通「确认执行」；在 [build.gradle.kts](file:///d:/gemini/DeskPetAgent/app/build.gradle.kts) 统一对齐 `kotlinx-serialization-bom:1.8.1` 并接入 `room-testing:2.8.0` 后，新增 [XiaoDDatabaseMigrationTest.kt](file:///d:/gemini/DeskPetAgent/app/src/androidTest/java/com/xiaod/agent/core/data/XiaoDDatabaseMigrationTest.kt) 实测通过 `3 → 4` 与 `2 → 4`。
   - **`REM-003` 文档与终验标准对齐** ：同步更新 [TASKS.md](file:///d:/gemini/DeskPetAgent/TASKS.md)、[PLAN.md](file:///d:/gemini/DeskPetAgent/PLAN.md)、[KNOWN_ISSUES.md](file:///d:/gemini/DeskPetAgent/KNOWN_ISSUES.md) 与 [CODE_AUDIT_STANDARD.md](file:///d:/gemini/DeskPetAgent/CODE_AUDIT_STANDARD.md)（§2.2 B-3、§2.3 C-5、§4 检查表、§5.3 模板与 §6.1 S1–S8），全面锁定「手动点击确认 + 输入栏免唤醒直录 + 视频对白与否定语句零确认触发」。

2. **P2/P3 加固闭环（`REM-004` ~ `REM-008`）**
   - **`REM-004` 类型安全来源边界**：[TaskModels.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/model/TaskModels.kt) 新增 `ActionSource`（`VOICE.allowsConfirmation = false`），[AgentStateMachine.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/engine/AgentStateMachine.kt)、[TaskStateRepository.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/state/TaskStateRepository.kt) 与 [AgentEngine.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/AgentEngine.kt) 全链路改为类型安全校验，[AgentStateMachineTest.kt](file:///d:/gemini/DeskPetAgent/app/src/test/java/com/xiaod/agent/core/engine/AgentStateMachineTest.kt) 覆盖验证；[MainActivity.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/MainActivity.kt) 与 [TaskActionReceiver.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/notify/TaskActionReceiver.kt) 显式传入 `IN_APP` / `NOTIFICATION` / `DIALOG_RECOVERY`。
   - **`REM-005` 抓证脚本自动激活待命**：[verify-voice-device.ps1](file:///d:/gemini/DeskPetAgent/tools/verify-voice-device.ps1) `-NonInteractive` 新增通过 `uiautomator dump` 定位底栏麦克风节点并长按激活 `STANDBY`，随后依次验证主动采集期 `appops --uid` 撤权硬件录音终止与红态、恢复重开、熄屏琥珀停采、唤醒/锁屏校验及恢复洁净状态。
   - **`REM-006` 权限轮询收紧与口径校准**：[SherpaOnnxVoiceEngine.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/voice/SherpaOnnxVoiceEngine.kt) 将录音循环权限自检从 `10` 帧缩至 `5` 帧（约 `500ms`），并将撤权时延表述统一校准为实测结果（不再超前声明未复测阈值）。
   - **`REM-007` Release R8 验证**：[build.gradle.kts](file:///d:/gemini/DeskPetAgent/app/build.gradle.kts) 开启 `release { isMinifyEnabled = true; isShrinkResources = true }`（`versionCode = 8` / `versionName = "0.5.0-phase2-r4"`），`assembleRelease` 与 `lintVitalRelease` 实测通过，生成 `app-release-unsigned.apk`（`58,213,117 B`）；正式签名前审计与真机交付继续使用可复现的 `app-debug.apk`。
   - **`REM-008` 移除不可达确认语音态与旁路**：全局清理 `VoiceStandbyState.LISTENING_CONFIRMATION`、`VoiceListenMode.CONFIRMATION` 及 `VoiceConfirmationGate` 的 `allowVoiceConfirm` 旁路开关（更新 [VoiceModels.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/voice/VoiceModels.kt)、[OnDeviceSpeechRecognizer.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/voice/OnDeviceSpeechRecognizer.kt)、[VoiceStandbyController.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/core/voice/VoiceStandbyController.kt)、[NotificationController.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/notify/NotificationController.kt)、[VoiceLogicTest.kt](file:///d:/gemini/DeskPetAgent/app/src/test/java/com/xiaod/agent/core/voice/VoiceLogicTest.kt)）。

3. **`0.5.0-phase2-r4` 最终构建、真机仪器与探针实证**
   - **可复现 Debug APK**：`88,224,108 B`（`84.14 MiB`），二次 `--rerun-tasks` 与小米 18 Pro（`<DEVICE_SERIAL>`）安装包 SHA-256 逐字节一致：`1E5FBB8C48D3E18AB5AD6D2AB927951BA5CB8A8F72254E9040923886B2EE64CC`（`REPRO_MATCH=True`，`byte_identical=True`）。
   - **单测、Lint、Release 与仪器测试**：JVM 单测 **65/65** 通过；`lintDebug` **0 error / 45 warning**；`assembleRelease` 通过（`58,213,117 B`）；`<DEVICE_SERIAL>` 真机 `am instrument` **5/5 通过**（`1.642s`：`XiaoDDatabaseMigrationTest` 2 项 + `SherpaOfflinePipelineInstrumentedTest` 3 项）；测完已卸载 `com.xiaod.agent.test`，手机仅保留 `package:com.xiaod.agent`。
   - **真机自动化生命周期探针**：留证目录 `build/voice-device-evidence/20261207-000252`（无锁屏阻挡恢复分支）与 `20261207-000354`（干净格式 + 锁屏保卫分支）实测：UI 长按 `(853, 2262)` 拉起 `VoiceStandbyService`（`1003` / `0x80` 靛蓝 `0xff818cf8`，`audio_active_before=True`）；主动采集中途撤权触发系统立即静音停采（`00:03:08:946 silenced -> 00:03:09:044 rec stop` / `00:04:10:390 rec stop`，转红 `0xffef4444`，进程存活）；熄屏 `keyevent 223` 转琥珀暂停（`0xfff59e0b`，`00:03:16:845` / `00:04:18:002 rec stop`）；带安全锁屏时唤醒不误启采（`keyguard_after_wake=True`），解锁态自动恢复靛蓝 `0xff818cf8` 与持续录音（`screenon_resumed_indigo=True`）。
   - **仍待真人现场走查**：请验收人与审计方使用同包在真实视频外放声学环境下现场逐条执行 [CODE_AUDIT_STANDARD.md](file:///d:/gemini/DeskPetAgent/CODE_AUDIT_STANDARD.md) §6 S1–S8。

---

## 第十节：新版 UI 精修、快滑闪退根治与独立审计收口（`0275d15` · `2026-12-23`）

在 `9a4326b`（`0.5.0-phase2-r4`）已过二次审计的内核基线上，本轮仅改动 `app/src/main/java/com/xiaod/agent/ui/**` 与 `app/src/main/res/values/colors.xml`（**`core/` 零改动**），完成 UI 精修定稿、快滑崩溃根因修复与全量真机复验：

1. **快滑左关强制退回桌面根因定位与修复（[MainScreen.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/MainScreen.kt)）**
   - **真机崩溃日志实锤**：从 `<DEVICE_SERIAL>` `logcat -b crash` 捕获到连续崩溃堆栈 `java.lang.IllegalArgumentException: Corner size in Px can't be negative (topStart = -0.298 / -6.641) at CornerBasedShape.createOutline`——根因为此前 `drawerProgress` 未设上下界，快滑左关带负初速度使弹簧过冲至 `p < 0`，下一帧 `RoundedCornerShape(24.dp * p)` 直接抛异常闪退。
   - **彻底修复**：为 `drawerProgress` 加 `updateBounds(lowerBound = 0f, upperBound = 1f)`，双层 `graphicsLayer` 同步做 `[0f, 1f]` / `.coerceAtLeast(0f)` 防御性钳位与初速度限幅；重写全屏 `awaitEachGesture` 恢复**聊天页右滑呼出侧栏 + 侧栏左滑收回聊天页**双向 1:1 跟手手势（斜率锁 `|dx| > |dy| * 1.25`、子手势优先让步、DPI 自适应甩动阈值、对称 `28%` 开合阈值、400ms 关闭尾声 `BackHandler` 保护）。
2. **Muse 风格侧栏空间聚合与全量 UI 交互审计闭环（含独立子代理二次复查 10 项修复）**
   - **侧栏与抽屉（[OverlaySheets.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/OverlaySheets.kt)）**：新增 Muse 风格顶部品牌行与「空间与工具（缓存与用量 / 执行轨迹 / 实验室）」聚合直达区、侧栏搜索 `imePadding()` + 拖动收键盘、底部抽屉把手下拉关闭（`enabled = visible` + DPI 速度阈值）、二级抽屉返回按钮与 `DrawerPresentation` 退场防跳动、设置页点「直接说话」自动收起抽屉、`ConfigTextField` 聚焦高亮与 44dp 显示/隐藏热区。
   - **聊天流与图标（[ChatUiComponents.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/ChatUiComponents.kt)、[XiaoDGlyphs.kt](file:///d:/gemini/DeskPetAgent/app/src/main/java/com/xiaod/agent/ui/XiaoDGlyphs.kt)）**：确认卡保持完整正文直出不折叠（严守手动确认边界与 `uncertainRecovery` 分支）；区分静默 `STANDBY`（青色不启动脉冲环）与交互拾音（靛蓝 + `MicPulseRing` 中心内扩不裁切）；`WelcomeAvatarHalo`、`VoiceLevelBars`、`ThinkingDots`、`PulseDot`、`ProgressShimmer` 与 `SpinnerArc`（`active=false` 跳过动画）全部读值下沉至绘制/图层阶段；修复 `stickToBottom` 粘底、键盘收缩滚底、空态不被误滚到底、`TaskStepRow` 多行连线断裂与 `SimpleMarkdownText` 标题/引用竖线/正则缓存；输入栏麦克风继续保留 `点按直接说话（免唤醒）；长按开关语音待命`。
3. **`0275d15` 最终可复现构建、真机压测、仪器测试与语音留证**
   - **可复现 Debug APK**：`88,617,324 B`（`84.51 MiB`），两次 `assembleDebug --rerun-tasks` 与 `<DEVICE_SERIAL>` 已安装包 SHA-256 逐字节一致：`387E4EA4DDC18A2B84D4FC2F7FB96EDC7E3233A8B2E7A86346CEC0BDF303721B`（`REPRO_MATCH=True`，`byte_identical=True`）。
   - **单测、Lint、Release 与仪器测试**：JVM 单测 **65/65** 通过；`lintDebug` **0 error / 49 warning**；`assembleRelease`（R8 + `lintVitalRelease`）通过（`58,311,421 B`，SHA-256 `2527364F57AD4A8D0F86650D659E3B6433BC7B9EBD21133088811982AB2508C7`）；`<DEVICE_SERIAL>` 真机 `am instrument` **5/5 通过**（`1.559s`：`XiaoDDatabaseMigrationTest` 2 项 + `SherpaOfflinePipelineInstrumentedTest` 3 项），测完已卸载 `com.xiaod.agent.test`，手机仅保留 `package:com.xiaod.agent`。
   - **真机快滑压测与语音探针**：连续 3 轮双向极速滑动压测（`220→960 / 70ms` + `900→80 / 45ms`）进程 `PID 13609` 存活、焦点保持 `MainActivity`、`AndroidRuntime:E` **0 崩溃**；`pwsh` 运行 `verify-voice-device.ps1 -NonInteractive` 留证于 `build/voice-device-evidence/20261223-213507`：`standby_triggered_by_ui=True`（`(856, 2268)`）、`standby_fgs_before=True`、`audio_active_before=True`、`revoked_red=True`（`21:35:23:967 rec stop ... silenced`，`PID 21498` 存活）、`screenoff_paused_amber=True`（`21:35:31:615 rec stop`）、`screenon_resumed_indigo=True`（`audio_active_screenon=True`）。
   - **下一阶段交接**：方向三「手机版 Skydive 混合链路（`core/cua/`）」架构与实施交接文档已落位于 [PHASE3_HANDOFF_DSH.md](file:///d:/gemini/DeskPetAgent/PHASE3_HANDOFF_DSH.md)。











