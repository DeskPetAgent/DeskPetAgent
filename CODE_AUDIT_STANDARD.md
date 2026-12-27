# DeskPetAgent 代码审查标准与流程（第三方审计版）

> **适用对象**：`D:\gemini\DeskPetAgent`，分支 `master`，HEAD `26cbe8f`
> **审计执行方**：第三方审计者（Codex）+ 真人终验者
> **真机**：小米 18 Pro，adb 序列号 `<DEVICE_SERIAL>`（`product:hongkong model:M610BB`，Android 17 / API 37 / `arm64-v8a` / HyperOS）
> **文档版本**：v1.0 · 制定于 2026-12-06

---

## 0. 审计基线快照（开始前必须逐项核对，不符即停）

审计开始前，执行者必须先复现下列基线。任何一项不符，说明审计对象与验收证据不对应，**必须停止并要求重新交付**，不得在错位基线上出具结论。

| 基线项 | 期望值 | 复核命令 |
|---|---|---|
| 分支 / HEAD | `master` / `26cbe8f` | `git rev-parse --abbrev-ref HEAD && git rev-parse --short HEAD` |
| 工作区洁净度 | 无未提交改动 | `git status --short` |
| 版本号 | `versionCode 6` / `0.5.0-phase2-r2` | 读 `app/build.gradle.kts` |
| JVM 单测 | **56 / 56 通过，0 失败 0 错误 0 跳过** | 读 `app/build/test-results/testDebugUnitTest/*.xml` |
| 真机仪器测试 | **3 / 3 通过**（`SherpaOfflinePipelineInstrumentedTest`） | 读 `app/build/outputs/androidTest-results/connected/debug/TEST-*.xml` |
| Lint | **0 error / 45 warning** | 读 `app/build/reports/lint-results-debug.txt` 末行 |
| 交付 APK | `app/build/outputs/apk/debug/app-debug.apk`，`88442099` 字节 | `ls -l` + `sha256sum` |
| APK SHA-256 | `11210613f08f324d9e945240cf1249d45b1024981e6dca631a6b738378519762` | `sha256sum` |
| 真机在位 | `<DEVICE_SERIAL>` `device` 状态 | `adb devices -l` |
| 真机包体一致 | 设备 `/data/app/.../base.apk` SHA-256 与本地逐字节相同 | `tools/verify-voice-device.ps1` → `sha256.txt` 的 `byte_identical=True` |

### 0.1 单测 56 项构成（审计者须核对分布，防止"总数对但内容被替换"）

| 测试类 | 项数 | 覆盖域 |
|---|---|---|
| `AgentStateMachineTest` | 15 | 方向一状态机与确认决策 |
| `TaskIntentParserTest` | 5 | 指令意图解析 |
| `ContextCompactorTest` | 5 | 上下文压缩边界（含 `safeCompactCount`） |
| `DeepSeekClientTest` | 7 | 客户端错误映射与密钥不泄漏 |
| `DeepSeekPromptTest` | 3 | KV Cache 稳定前缀 |
| `DeepSeekResponseParserTest` | 3 | 响应解析 |
| `DeepSeekToolPolicyTest` | 6 | 工具策略 |
| `UsageSummaryTest` | 2 | 用量导出脱敏 |
| `VoiceLogicTest` | 10 | 唤醒/确认/门禁/护窗纯函数 |
| **合计** | **56** | — |

### 0.2 Lint 45 项 warning 构成（审计者须确认无新增 error，且下列分布为已知可接受基线）

`UseKtx 17` · `IconLauncherShape 10` · `IconDuplicates 5` · `NewerVersionAvailable 3` · `StaticFieldLeak 3` · `IconXmlAndPng 2` · `MonochromeLauncherIcon 2` · `AndroidGradlePluginVersion 1` · `ChromeOsAbiSupport 1` · `ObsoleteSdkInt 1`

> **审计规则**：`0 error` 是硬门槛。45 项 warning 中，`StaticFieldLeak 3`（`AppGraph` 静态持有 `NotificationController` / `AgentEngine` / `VoiceStandbyController`）与 `ObsoleteSdkInt 1` 必须按 §2.3.4 单独论证，不得整体以"警告可忽略"带过。审计期间 warning 数上升需逐项说明。

### 0.3 审查对象清单（文件级，审计者须逐个覆盖，不得抽样跳过）

| 域 | 文件 | 行数 |
|---|---|---|
| **方向二 · 语音核心** | `core/voice/SherpaOnnxVoiceEngine.kt` | 447 |
| | `core/voice/OnDeviceSpeechRecognizer.kt` | 240 |
| | `core/voice/VoiceStandbyController.kt` | 1059 |
| | `core/voice/VoiceModels.kt` | 374 |
| | `core/voice/VoiceTts.kt` | 127 |
| | `core/voice/VoiceAudioFocus.kt` | 59 |
| **前台服务与清单** | `service/VoiceStandbyService.kt` | 114 |
| | `service/AgentTaskService.kt` | 100 |
| | `AndroidManifest.xml` | 75 |
| | `notify/NotificationController.kt` | 647 |
| | `notify/NotificationChannels.kt` / `TaskActionReceiver.kt` | 64 / 81 |
| | `core/engine/TaskIntentParser.kt` | 70 |
| | `core/AgentEngine.kt` | 807 |
| **UI 入口** | `ui/MainActivity.kt` | 459 |
| | `ui/MainScreen.kt` | 480 |
| | `ui/OverlaySheets.kt` | 1616 |
| | `ui/ChatUiComponents.kt` | 1058 |
| **构建与离线模型** | `app/build.gradle.kts` | 98 |
| | `app/libs/sherpa-onnx.aar` | 39,999,115 B |
| | `assets/sherpa-voice/kws/*`（3 onnx + `tokens.txt` 227 行 + `keywords.txt` 7 行） | 4.9 MB |
| | `assets/sherpa-voice/asr/*`（3 onnx + `tokens.txt` 5539 行） | 24.1 MB |
| **方向一 · 持久化与回归** | `schemas/…XiaoDDatabase/{1,2,3}.json`（6 / 9 / 9 表） | — |
| | `core/state/TaskStateRepository.kt` | 1448 |
| | `core/llm/*`（9 文件） | 2237 |
| | `core/engine/*`（3 文件） | 547 |
| | `core/data/*`（6 文件） | 791 |
| | `core/security/SecureKeyStore.kt` | 86 |

**参考文档**：`TASKS.md`、`REVIEW.md`、`PLAN.md`、`AGENTS.md`、`DESIGN_SYSTEM.md`、`PHASE1_STEPS.md`
**抓证脚本**：`tools/verify-voice-device.ps1`

---

## 1. 风险分级定义与处置规则

### 1.1 分级标准

| 级别 | 定义 | 判定触发条件（满足任一即归入） | 处置要求 |
|---|---|---|---|
| **P0 阻断** | 可导致隐私外泄、越权动作、不可逆外部副作用或数据损坏 | ① 音频/文本在未授权或未唤醒下离开设备；② 语音可绕过确认直接触发外部动作；③ 外部动作被自动重放；④ 密钥明文落盘/入日志/进导出；⑤ 数据库迁移丢数据；⑥ 崩溃导致录音句柄不释放 | **必须修复并复验通过后方可签署放行**；不得以"已知问题"降级 |
| **P1 严重** | 可导致功能失效、状态错乱、误确认或安全边界削弱 | ① 状态机可达非法态或死锁；② 唤醒/确认误判率显著偏离设计；③ 前台服务生命周期违规（while-in-use）；④ 权限撤回后仍继续采集；⑤ 跨任务/跨会话数据串用 | 修复后需补自动化回归（单测或仪器测试），并真机复验 |
| **P2 一般** | 影响可维护性、可测试性或存在条件性风险 | ① 关键路径缺测试覆盖；② 静态字段持有 Context 未论证；③ 硬编码阈值/常量无出处注释；④ 并发窗口存在但当前时序下未触发；⑤ 供应链缺校验 | 需给出修复计划与责任人；可在签署时以"带条件放行"记录 |
| **P3 建议** | 风格、文档、冗余、命名 | ① Lint warning 非安全类；② 注释与实现不一致；③ 重复代码 | 记录即可，不阻断 |

### 1.2 分级强制规则

1. **隐私优先原则**：凡涉及"是否上传"的判断，证据不足时**按 P0 处理**，不得按"大概率不上传"放行。
2. **不可降级项**：`uncertainRecovery` 语音确认、音频焦点 strict 模式、零云端回退、幂等台账——这四项的任何削弱**一律 P0**，不接受"体验优化"为由的放宽。
3. **测试缺口不自动降级**：安全关键路径缺测试，该缺口本身为 P1；缺口导致无法证伪某 P0 假设时，**按 P0 挂起**。
4. **人工终验不可替代**：§6 标注的终验项，**任何自动化手段（仪器测试、录音回放、TTS 合成）都不能替代真人开口走查**，替代即视为未验收。

---

## 2. 审查标准（四大域）

### 2.1 域 A · 代码规范与静态质量

**A-1 硬性门槛**
- `lintDebug` 必须 `0 error`。新增 error 即阻断。
- 编译警告、Kotlin 编译器 `warning` 需逐条说明，不得批量忽略。
- 禁止使用 `@Suppress` / `@SuppressLint` 掩盖权限、生命周期、并发类问题；每处抑制必须有注释说明为何安全。**重点核查**：`SherpaOnnxVoiceEngine.runSession` 的 `@SuppressLint("MissingPermission")`——必须论证权限已在 `start()` 前置校验且运行期有周期性复检。

**A-2 命名与结构**
- 纯逻辑（状态机、解析器、门禁、护窗）必须与 Android 副作用隔离，可脱离 Android 框架单测。核查 `VoiceModels.kt` 内 `VoiceStateMachine` / `VoiceCommandParser` / `VoiceConfirmationGate` / `VoiceEchoGuard` 是否真的无副作用。
- 魔法数字必须具名常量化并注明出处与取值依据。**重点核查**：`VoiceEchoGuard.POST_TTS_GUARD_MS = 450`、`keywordsThreshold = 0.18~0.22`、`keywordsScore = 1.2~1.5`、`EndpointRule(8.0f / 0.85f / 18.0f)`、`COMMAND_WINDOW_MS = 9000`、`CONFIRMATION_WINDOW_MS = 12000`。
- 单文件复杂度：`VoiceStandbyController.kt` 1059 行、20+ 个可变 `var` 状态字段——需评估是否应拆分，并核查每个字段的读写线程（Main Looper / `scope` 协程 / `repository.snapshot.collect`）。

**A-3 错误处理**
- `runCatching` 不得吞掉应上抛的异常；每处兜底必须落到明确用户可见状态，而非静默继续。
- 资源释放必须走 `finally`：`AudioRecord.stop()/release()`、`stream.release()`、`ToneGenerator.release()`。
- **重点核查**：`SherpaOnnxVoiceEngine.stopActiveRecorderOnly()` 仅 `stop()` 不 `release()`，释放依赖 `runSession` 的 `finally`——需论证 `stop()` 与 `finally` 之间的窗口不会泄漏句柄。

**A-4 注释与文档一致性**
- 注释描述的行为必须与代码一致。**已知需核对点**：`VoiceStandbyController` 类注释写"输入侧严格使用 Android 端侧 SpeechRecognizer"，但实现已切换为内嵌 Sherpa 引擎优先——属注释滞后，需修正（P3，但影响审计者判断，按 P2 记录）。

---

### 2.2 域 B · 架构与状态机正确性

**B-1 状态机完备性（方向一）**
- `AgentStateMachine` 的 `decideConfirmation` 必须覆盖：过期 `confirmationId`、取消后确认、重复点击、`UNCERTAIN_LEDGER_BLOCKED`、`ACTION_FINGERPRINT_MISMATCH`。核查每个分支都有对应单测。
- 状态迁移必须无死锁、无不可达态、无"终态复活"。核查 `runLoop` 回调写库前的 `!phase.isTerminal` 校验。
- 幂等：`execution_ledger.idempotencyKey` 唯一索引 + `(taskId, actionId)` + 参数指纹三重绑定。**必须实证**：同一任务先后两个不同动作不得复用前一个成功台账。

**B-2 语音状态机（方向二）**
- `VoiceStandbyState` 13 态、`VoiceEvent` 14 事件，`VoiceStateMachine.reduce` 需对"当前态 × 事件"全矩阵可判定（无 `else` 兜底掩盖非法迁移）。
- **重点核查（架构一致性）**：`VoiceStandbyController` 中 `transition(event, msg)` 与直接 `setState(state, msg)` **混用**。凡绕过 `reduce` 的直接 `setState`，必须论证其目标态在 `reduce` 中同样可达，否则状态机形同虚设、无法单测保证。此项按 **P1** 起评。
- **重点核查（未使用事件）**：`READY` / `WAKE` / `SCREEN_OFF` / `USER_PRESENT` / `RESET` 在 `reduce` 中有定义，但控制器是否实际经 `transition` 触发？未使用者需说明是设计预留还是死代码。

**B-3 确认来源与语音边界门禁（P0 核心）**
按用户最新产品边界（`0.5.0-phase2-r4`）：**外部动作确认只能通过应用内/通知栏手动点击，禁止任何语音识别触发确认**：
1. 语音通道绝不打开确认识别窗（已移除 `VoiceStandbyState.LISTENING_CONFIRMATION` 与 `VoiceListenMode.CONFIRMATION`）；
2. `VoiceConfirmationGate.check` 无任何 `allowVoiceConfirm` 旁路开关，对语音确认请求一律返回拒绝；
3. `AgentEngine.resolveTaskAction` 与 `AgentStateMachine.decideConfirmation` 强制校验类型安全 `ActionSource`（`ActionSource.VOICE.allowsConfirmation == false` 直接返回 `VOICE_CONFIRM_FORBIDDEN`）；
4. 手动点击侧（`IN_APP` / `NOTIFICATION` / `ISLAND` / `DIALOG_RECOVERY`）仍须全部校验 `snapshot.needsConfirmation`、`confirmation != null`、`!uncertainRecovery`、`taskId/confirmationId` 一致以及 `actionFingerprint` 双方非空且全等，并透传至 `TaskActionReceiver` 与 `TaskStateRepository`。

**B-4 语音任务绑定时序**
- `submitCommand` 置 `awaitingTaskCreation = true` / `voiceTaskId = null`，靠 `onTaskSnapshot` 回填。需论证：任务创建过快、复用旧 `taskId`、同会话追问（`reopenForFollowUp`）、任务在 8 秒超时窗口外创建等场景下，不会把语音确认绑到错误任务。
- 核查 `followUpSameTask` 的 `previousTaskPhase?.isTerminal == true && snapshot.phase.isActive` 判定不会把上一任务终态后的新任务误绑。

**B-5 并发与线程**
- `SherpaOnnxVoiceEngine` 单线程 `captureExecutor`（daemon 线程 `xiaod-voice-capture`）序列化会话；`captureSessionId`（`AtomicLong`）+ `listeningFlag`（`AtomicBoolean`）+ `@Volatile activeRecorder` 三者组合的原子性需论证。
- **重点核查**：`start()` 中 `captureSessionId.set(sessionId)` → `listeningFlag.set(true)` → `stopActiveRecorderOnly()` 的顺序，与旧会话 `finally` 中 `activeRecorder === recorder` 判定的竞态窗口。
- **重点核查**：`postEvent` 用 `isSessionActive(sessionId)` 复检，而 `finishWithPartial/Final/Error` 用 `captureSessionId.compareAndSet(sessionId, 0L)`——两套语义并存是否会产生"事件丢失"或"过期事件投递"。
- `VoiceStandbyController` 的 `scope` 协程、`repository.snapshot.collect`、`mainHandler`、TTS 回调四类执行上下文，20+ 个 `var` 字段**无同步保护**——需论证是否全部收敛在 Main 线程，或明确标注风险。

**B-6 前台服务生命周期**
- `VoiceStandbyService`：`foregroundServiceType="microphone"`，`START_NOT_STICKY`，`stopWithTask="false"`。必须验证：
  - 仅由 `MainActivity` 可见用户手势启动，服务不在后台自行拉起（避免 Android 14+ while-in-use 违规）；
  - 熄屏立即 `stop + destroy` 识别器、停 TTS、放音频焦点；
  - 解锁后恢复被系统拒绝时降级为"点重开"，而非静默失败或崩溃。
- `AgentTaskService`：`specialUse` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`。核查通知刷新单口（仅 `AgentEngine` 推送），无并发重复 `render`。
- **重点核查（已识别候选风险，见附录 A-1）**：通知 `1001`（任务）与 `1003`（语音）分离；`FAILED` 6 秒后经 `id=1002` 降级为标准通知，不得被连带回收。

**B-7 通知与锁屏脱敏**
- 语音通知 `1003` 必须 `VISIBILITY_PRIVATE` + `publicVersion`，锁屏仅显示通用文案，**不得出现收件人/正文**（如"妈妈""吃过了"）。
- 任务确认通知：超长正文（> 80 字）或 `uncertainRecovery` 态在快捷栏收敛为"看详情"，避免盲确。
- 核查 `dumpsys notification --noredact` 输出中无隐私正文泄漏。

---

### 2.3 域 C · 端侧离线、权限与隐私安全

**C-1 零云端回退（P0）**
- 全工程**不得**出现 `SpeechRecognizer.createSpeechRecognizer(` （云端）调用。核查手段：`grep -rn "createSpeechRecognizer" app/src/main`。
- `OnDeviceSpeechRecognizer` 仅允许 `createOnDeviceSpeechRecognizer`（API 31+）且 Intent 附 `EXTRA_PREFER_OFFLINE = true`。
- 内嵌 Sherpa 引擎优先；不可用时**功能关闭**（`STOPPED_UNAVAILABLE`），不得降级云端。
- **重点核查**：`SherpaOnnxVoiceEngine.isAvailable()` 使用 `cachedAvailability` **永久缓存**（`Boolean?` 只算一次）。需论证：模型加载失败 / assets 缺失 / native 库缺失场景下不会永久误判为可用或不可用。`computeAvailability` 中 `KeywordSpotter::class.java` 仅做类加载，**无法发现 `UnsatisfiedLinkError`**——实际可用性在构造时才暴露，需评估"可用性探测"与"实际可运行"的偏差。

**C-2 采集边界（P0）**
- `AudioRecord` 必须仅在：非锁屏 + `RECORD_AUDIO` 已授权 + 用户已开启待命 三条件同时满足时创建。
- 音频源固定 `MediaRecorder.AudioSource.VOICE_RECOGNITION`，16 kHz / Mono / PCM16。
- 唤醒词必须**同一句内命中两次**（`wakeCount >= 2`）；仅唤醒词不创建任务（`cleanCommand` 返回 `null`）。
- 熄屏、撤权、`stop()`/`destroy()` 后**立即**停止并释放硬件句柄；须以 `dumpsys media.player` / logcat 实证。
- 不得采集未唤醒环境声并上传——因零云端，此项须以"无网络上传路径"证伪。

**C-3 权限模型**
- 权限清单必须最小化。核查当前声明：`INTERNET`、`RECORD_AUDIO`、`POST_NOTIFICATIONS`、`POST_PROMOTED_NOTIFICATIONS`、`VIBRATE`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_SPECIAL_USE`、`FOREGROUND_SERVICE_MICROPHONE`。
- **不得**出现 `SYSTEM_ALERT_WINDOW`、`overlay/` 悬浮窗实现、`READ_CONTACTS` / `READ_SMS` 等与功能无关的权限。
- `<queries>` 仅声明 `RecognitionService` 与 `TTS_SERVICE`，不得扩大包可见性。
- 运行期撤权三重检测：① `PermissionChecker.checkSelfPermission`（含 `--uid` 级 `appops ignore`）；② `AppOpsManager.OnOpChangedListener`；③ 采集循环内每 10 tick 复检。**三者缺一即 P1**。
- 撤权后必须 1 秒内停采、通知转红 `STOPPED_PERMISSION_REVOKED`、进程零崩溃。

**C-4 数据安全与备份（P0/P1）**
- **密钥**：`SecureKeyStore` 必须 Android Keystore `AES/GCM/NoPadding`（256-bit，`setRandomizedEncryptionRequired(true)`，12 字节 IV 随机）。明文 Key 不得落盘、入日志、进 `TaskEvent`、进导出摘要。`load()` 在 Keystore 失效时返回 `null` 引导重填，不得抛异常。
- **脱敏**：`DeepSeekConfig.toString()` 脱敏；`redactSecrets()` 剥离 `sk-` 与 `Bearer`；`UsageSummary.markdown()` 仅导出 token 用量/阶段/耗时。
- **重点核查（P1，已识别，见附录 A-2）**：`android:allowBackup="true"` 且**无** `android:fullBackupContent` / `android:dataExtractionRules` 规则文件。Keystore 密钥不随备份迁移（已由 `load()` 返回 `null` 覆盖），但 Room 库（聊天正文、任务内容、确认目标/正文）与 SharedPreferences 会被备份带走。审计者须判定：是否需加备份排除规则，或将 `allowBackup` 置 `false`。
- **跨任务隐私**：`AppPreferences.allowCrossTaskContext` 默认 `false`；`inspect_workspace_context` 默认仅当前任务范围，开启后也只读非离线标题摘要。
- **服务地址与凭据绑定**：`LlmSessionEntity.credentialFingerprint` 持久化；切换 Base URL 或清空凭据时锁定隔离旧会话，不得把旧上下文或原 Key 送往新服务。

**C-5 防误确认与双重边界（P0，对应 §6 终验项）**
当前版本已从产品架构上锁死「仅允许手动点击确认」，同时保留纯解析器层否定防御作为纵深保护：
1. **第一道边界（唯一确认入口）**：语音通道仅在复述后回到待命/收口等待屏幕或通知栏手动点击；`VoiceConfirmationGate` 与 `ActionSource.VOICE`（`allowsConfirmation = false`）无条件拦截任何语音确认触发。
2. **第二道纵深（`VoiceCommandParser.parseConfirmation`）**：保留否定词绝对优先（`"不要确认发送"`/`"先别确认执行"`/`"不发了"`/`"别发"` 等必判 `REJECT`），且 `strictContext = true` 时禁止单次/句尾唤醒词绕过（仅接受目标/正文复述或句首完整双唤醒前缀）。
3. **TTS 自激防护与音频焦点**：播报期间不开启语音指令或唤醒；`AUDIOFOCUS_GAIN_TRANSIENT` + `USAGE_ASSISTANT` + `CONTENT_TYPE_SPEECH`。
4. `uncertainRecovery` 一律禁止普通确认与语音确认，须在应用内核对后处置。

**C-6 供应链与构建**
- `implementation(files("libs/sherpa-onnx.aar"))` 以本地文件引入，**无版本元数据、无 SHA 校验、无 dependency verification**。审计者须：① 记录 AAR 的 SHA-256 与来源（REVIEW.md 称 `v2.0.3`）；② 评估是否需 `gradle/verification-metadata.xml`；③ 确认 AAR 内 native 库仅 `arm64-v8a` 且与 `abiFilters` 一致。
- `release { isMinifyEnabled = false }` 且无 `signingConfig`——交付物为 debug APK。审计者须确认：这是阶段性交付的已知状态，还是发版前必须补齐的缺口（P2，记录即可，但发版前为 P1）。
- `androidResources { noCompress += listOf("onnx", "txt") }` 必须与模型加载方式匹配（`context.assets` 直接读取）。
- `ndk { abiFilters += listOf("arm64-v8a") }` 与 `computeAvailability` 的 `Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }` 判定一致。
- **重点核查**：`minSdk = 29` 而 `computeAvailability` 含 `Build.VERSION.SDK_INT < 29` 检查——死代码（对应 Lint `ObsoleteSdkInt 1`）。

**C-7 导出组件与深链（P0 候选）**
- `MainActivity` `android:exported="true"`，含 `xiaod://task` `BROWSABLE` 深链。
- **重点核查（见附录 A-4）**：`handleIntent` 读取 `EXTRA_START_VOICE` 后经 `dispatchPendingVoiceStartIfNeeded()` → `ensureMicrophone { startStandby() }` 启动语音待命。**任意外部 App 或网页**可构造 Intent 触发麦克风前台服务启动。此路径与 `AGENTS.md`"仅由可见用户手势启动"及 §2.2 B-6 的 while-in-use 要求直接冲突。审计者须判定为 **P0**（越权启动采集通道），并要求：校验 `intent` 来源（如 `callingPackage` / `referrer`）、或移除 `EXTRA_START_VOICE` 的外部可触发性、或仅接受自有 `PendingIntent` 签名。

---

### 2.4 域 D · 可测试性与证据可复现性

**D-1 单元测试**
- 56 项必须全绿，且**分布符合 §0.1**（防止用无关测试凑数）。
- 纯函数必须可脱离 Android 单测：`VoiceStateMachine` / `VoiceCommandParser` / `VoiceConfirmationGate` / `VoiceEchoGuard` / `AgentStateMachine` / `TaskIntentParser` / `ContextCompactor`。
- **重点核查（缺口）**：`VoiceStandbyController`（1059 行，含全部时序与生命周期）**无任何单测**，因依赖 Android Context/Service。审计者须评估：是否应把"任务绑定时序""确认绑定""撤权收口"抽为可注入时钟（构造已支持 `clock: () -> Long`）的纯逻辑并补测。此项按 **P1** 起评。
- 负面用例必须存在：唤醒词单次命中不唤醒、否定词优先于确认词、strict 拦截孤立"发吧"、无 Key 不发请求、HTTP 402/429/超时映射、异常与 Markdown 不含 `sk-*`。

**D-2 仪器测试**
- 3 项必须在真机 `<DEVICE_SERIAL>` 通过，且覆盖：能力探测、KWS 正负样本、ASR 指令与确认（含 strict 拦截）。
- 测试探针 `app/src/androidTest/assets/test_probes/*.wav`（7 个）**必须位于 androidTest assets，不得进入生产包**。审计者须确认生产 APK 内无 `test_probes/`。
- **重点核查（样本充分性）**：负样本仅 `01_single_wake_neg.wav` 1 个；无噪声/远场/多人/视频外放场景。审计者须评估误唤醒率证据强度——**1 个负样本不足以支撑误唤醒率结论**，建议补样本或明确标注为有限证据（P2）。
- **重点核查**：`detectKeywords` 与生产 `runSession` 的分帧（1600/1280）、padding（+16000 / +24000）、`reset` 时机不同。须论证仪器测试结论可外推到生产路径（P2）。

**D-3 抓证脚本**
- `tools/verify-voice-device.ps1` 必须能产出：`sha256.txt`（含 `byte_identical`）、`services-before/screenoff/screenon/permission-revoked.txt`、`notifications-*.txt`、`logcat-*.txt`、`permission-revoke.txt`（含 `pid_after_revoke`）。
- **重点核查（脚本缺陷）**：`Read-Host` 阻塞——非交互环境下会挂起，自动化审计需注意。`$adb` 硬编码 `E:\android-sdk\platform-tools\adb.exe`，换环境即失败（P2）。logcat 过滤 `-s XiaoDVoice:V XiaoDNotify:V` 与代码实际 TAG 不完全一致（生产 TAG 为 `SherpaVoiceEngine`；revoke 阶段才加 `SherpaVoiceEngine:V`），可能导致关键日志漏采（P2）。
- 脚本执行后必须**恢复现场**：麦克风授权、关闭待命、卸载 `com.xiaod.agent.test` 残留。

**D-4 证据链要求**
- 每条"已验证"结论必须绑定可复现证据（命令 + 输出 + 时间戳），不接受"应该没问题"。
- 明确区分三类结论：**已自动化验证** / **已真机验证** / **待人工终验**。禁止把第三类写成前两类。
- APK 一致性必须双向校验：本地 `sha256sum` 与设备 `base.apk` 相同。

---

## 3. 审查流程（阶段 G0–G6）与责任分工

### 3.1 角色定义

| 角色 | 职责 | 不可越权 |
|---|---|---|
| **交付方**（当前实现者） | 提供基线、证据、已知缺口说明 | 不得自行签署放行 |
| **审计方**（Codex / 第三方） | 静态审查、自动化复跑、真机探针、缺陷定级、出具报告 | **不得代替真人终验**；不得修改生产代码（只提缺陷单） |
| **终验方**（真人） | 执行 §6 现场走查，签署终验结论 | 不得跳过 §6 任一场景 |
| **决策方**（用户） | 对 P0/P1 处置、范围变更、是否放行做最终决定 | — |

### 3.2 阶段流程

```
G0 基线冻结 → G1 自动化复跑 → G2 静态审查 → G3 真机探针 → G4 缺陷定级与回归
                                                              ↓
                                              G5 人工现场终验（不可自动化）
                                                              ↓
                                                        G6 签署与归档
```

#### G0 · 基线冻结（交付方 → 审计方）
- 交付方确认 HEAD `26cbe8f`、工作区洁净、APK SHA-256 一致。
- 交付方提供"已知缺口清单"，其中**必须**包含 §6 终验项。
- **出口条件**：§0 全部基线项核对通过。任一不符 → 退回重新交付。

#### G1 · 自动化复跑（审计方）
```bash
cd /d/gemini/DeskPetAgent
./gradlew.bat testDebugUnitTest assembleDebug lintDebug --no-daemon
# 真机在位时追加：
./gradlew.bat connectedDebugAndroidTest --no-daemon
```
- 核对：56/56、0 error / 45 warning、3/3。
- 核对测试分布与 Lint 分布符合 §0.1 / §0.2。
- 复算 APK SHA-256。
- **出口条件**：全部吻合。不吻合 → 记 P0 并退回。

#### G2 · 静态审查（审计方）
按 §2 四大域、§4 清单逐项过。强制动作：
1. `grep -rn "createSpeechRecognizer" app/src/main` → 必须无云端调用。
2. `grep -rn "SYSTEM_ALERT_WINDOW\|overlay/" app/src` → 必须无悬浮窗。
3. 逐条构造 §2.2 B-3 门禁绕过反例。
4. 逐条评估附录 A 的 6 个候选风险点，给出独立结论（不得直接采信本文件判断）。
5. 核查 `schemas/{1,2,3}.json` 与 `MIGRATION_1_2` / `MIGRATION_2_3` 的建表 SQL、索引、外键逐项一致；确认**无** `fallbackToDestructiveMigration`。
6. 核查 `VoiceStandbyController` 中 `transition` 与 `setState` 混用清单。
- **出口条件**：§4 清单每项有明确结论（通过 / 缺陷 / 待补证），无"未看"项。

#### G3 · 真机探针（审计方）
执行 `tools/verify-voice-device.ps1`（注意 `Read-Host` 阻塞与硬编码 adb 路径），至少覆盖：
1. 包体 SHA-256 一致性。
2. `microphone` FGS 运行态：`isForeground=true foregroundId=1003 types=0x00000080`。
3. 通知 `1003` 的 `VISIBILITY_PRIVATE` + `publicVersion` 脱敏。
4. 后台（Home 键）持续待命：`appops get … RECORD_AUDIO` 为 `(running)`。
5. 熄屏立即停采 + 解锁自动恢复。
6. `--uid` 级 `appops ignore` 撤权：1 秒内停采、通知转红、进程零崩溃。
7. 恢复授权、关闭待命、清理 `com.xiaod.agent.test`。
- **出口条件**：每项有 `dumpsys` / logcat / 截图证据。

#### G4 · 缺陷定级与回归（审计方 → 交付方 → 审计方）
- 审计方按 §1 定级，出具缺陷单（模板 §5.1）。
- 交付方修复并补自动化回归。
- 审计方**只复验缺陷单所列项**，不重新全量审查。
- **出口条件**：P0 全部关闭且复验通过；P1 全部关闭或有明确带条件放行记录；P2 有责任人与计划。

#### G5 · 人工现场终验（终验方，**不可自动化**）
见 §6。**审计方不得代签**。
- **出口条件**：§6 全部场景由真人开口跑通，且"视频对白不误确认"为实测阴性。

#### G6 · 签署与归档（决策方）
- 汇总审计报告（模板 §5.2）+ 终验记录（模板 §5.3）。
- 结论只能是三者之一：**放行** / **带条件放行**（列明 P2 与计划）/ **不放行**。
- 归档：审计报告、缺陷单、证据目录（`build/voice-device-evidence/<stamp>/`）、终验记录。

### 3.3 责任分工矩阵（RACI）

| 阶段 | 交付方 | 审计方 | 终验方 | 决策方 |
|---|---|---|---|---|
| G0 基线冻结 | **R/A** | C | I | I |
| G1 自动化复跑 | C | **R/A** | I | I |
| G2 静态审查 | C | **R/A** | I | I |
| G3 真机探针 | C | **R/A** | I | I |
| G4 缺陷回归 | **R** | **A**（复验） | I | C |
| G5 人工终验 | C | C（见证） | **R/A** | I |
| G6 签署归档 | C | C | C | **R/A** |

R=执行 · A=最终负责 · C=被咨询 · I=被告知

---

## 4. 审查清单（逐项打勾，禁止抽样）

### 4.1 域 A · 代码规范

| # | 检查项 | 级别 | 结论 |
|---|---|---|---|
| A-01 | `lintDebug` 0 error | 硬门槛 | ☐ |
| A-02 | 45 warning 分布与 §0.2 一致，无新增 | P2 | ☐ |
| A-03 | `@Suppress`/`@SuppressLint` 逐处有安全论证注释 | P1 | ☐ |
| A-04 | 魔法数字全部常量化且注明依据 | P2 | ☐ |
| A-05 | `runCatching` 兜底落到明确用户可见状态 | P1 | ☐ |
| A-06 | `AudioRecord`/`stream`/`ToneGenerator` 释放走 `finally` | P0 | ☐ |
| A-07 | `stopActiveRecorderOnly()` 仅 stop 不 release 的窗口无泄漏 | P1 | ☐ |
| A-08 | 类注释与实现一致（`VoiceStandbyController` 注释滞后） | P2 | ☐ |
| A-09 | 纯逻辑与 Android 副作用隔离 | P1 | ☐ |
| A-10 | `VoiceStandbyController` 20+ `var` 字段的线程归属明确 | P1 | ☐ |

### 4.2 域 B · 架构与状态机

| # | 检查项 | 级别 | 结论 |
|---|---|---|---|
| B-01 | `AgentStateMachine` 覆盖过期/取消后/重复/UNCERTAIN/FINGERPRINT_MISMATCH | P0 | ☐ |
| B-02 | 状态机无死锁、无不可达态、无终态复活 | P0 | ☐ |
| B-03 | 幂等三重绑定（唯一索引 + `(taskId,actionId)` + 指纹） | P0 | ☐ |
| B-04 | 双动作独立确认，不复用前一个成功台账 | P0 | ☐ |
| B-05 | 中断 `STARTED`/`UNKNOWN` 不自动重放，强制二次确认 | P0 | ☐ |
| B-06 | `VoiceStateMachine.reduce` 全矩阵可判定 | P1 | ☐ |
| B-07 | `transition` 与 `setState` 混用清单已列且目标态均可达 | P1 | ☐ |
| B-08 | `reduce` 中未使用事件已说明（预留 or 死代码） | P2 | ☐ |
| B-09 | 门禁 7 项条件逐条不可绕过 | P0 | ☐ |
| B-10 | `expectedFingerprint` 下传至 Receiver 与 Repository | P0 | ☐ |
| B-11 | 语音任务绑定时序不绑错任务（快创建/复用/追问/超时） | P0 | ☐ |
| B-12 | `captureSessionId`/`listeningFlag`/`activeRecorder` 组合原子性 | P1 | ☐ |
| B-13 | `postEvent` 与 `finishWith*` 两套语义无事件丢失/过期投递 | P1 | ☐ |
| B-14 | FGS 仅由可见用户手势启动，无后台自拉起 | P0 | ☐ |
| B-15 | 熄屏立即停采停 TTS 放焦点 | P0 | ☐ |
| B-16 | 解锁恢复被拒时降级"点重开"，不静默失败 | P1 | ☐ |
| B-17 | 通知刷新单口，无并发重复 `render` | P1 | ☐ |
| B-18 | `FAILED` 6 秒降级 `id=1002` 不被连带回收 | P1 | ☐ |
| B-19 | 语音通知锁屏脱敏，无收件人/正文 | P0 | ☐ |
| B-20 | 超长正文/uncertain 态收敛为"看详情" | P1 | ☐ |

### 4.3 域 C · 端侧离线与权限安全

| # | 检查项 | 级别 | 结论 |
|---|---|---|---|
| C-01 | 无 `createSpeechRecognizer`（云端）调用 | P0 | ☐ |
| C-02 | 仅 `createOnDeviceSpeechRecognizer` + `EXTRA_PREFER_OFFLINE` | P0 | ☐ |
| C-03 | 引擎不可用时功能关闭，不降级云端 | P0 | ☐ |
| C-04 | `cachedAvailability` 永久缓存不导致误判 | P1 | ☐ |
| C-05 | `computeAvailability` 类加载探测与实际可运行偏差已评估 | P1 | ☐ |
| C-06 | `AudioRecord` 创建三条件（非锁屏+授权+已开启） | P0 | ☐ |
| C-07 | 音频源/采样率/格式符合设计 | P2 | ☐ |
| C-08 | 唤醒词需同句两次命中；仅唤醒词不建任务 | P0 | ☐ |
| C-09 | 熄屏/撤权/stop 后立即释放硬件句柄 | P0 | ☐ |
| C-10 | 权限清单最小化，无悬浮窗/无关权限 | P0 | ☐ |
| C-11 | `<queries>` 仅 RecognitionService + TTS_SERVICE | P1 | ☐ |
| C-12 | 撤权三重检测齐备（PermissionChecker/AppOps/循环复检） | P1 | ☐ |
| C-13 | 撤权后约 1 秒内硬停采、通知转红、零崩溃 | P0 | ☐ |
| C-14 | Keystore AES-GCM 256 + 随机 IV，明文不落盘/不入日志 | P0 | ☐ |
| C-15 | `redactSecrets()` 剥离 `sk-`/`Bearer`；导出摘要无 Key | P0 | ☐ |
| C-16 | `allowBackup=true` 无备份规则的风险已处置 | P1 | ☐ |
| C-17 | `allowCrossTaskContext` 默认关闭 | P1 | ☐ |
| C-18 | 切换 Base URL/清凭据时隔离旧会话 | P0 | ☐ |
| C-19 | 否定词判定先于确认词 | P0 | ☐ |
| C-20 | TTS 复述期间识别器已销毁 + 护窗后才重建 | P0 | ☐ |
| C-21 | 音频焦点请求参数正确 | P1 | ☐ |
| C-22 | strict 降级条件（焦点未拿 or `isMusicActive`）正确 | P0 | ☐ |
| C-23 | **防误确认与手动点击边界（`ActionSource.VOICE` 禁确认 + `parseConfirmation` 防绕过）** | **P0** | ☐ |
| C-24 | `isMusicActive` 漏检面（非音乐流）已评估 | P1 | ☐ |
| C-25 | `uncertainRecovery` 一律拒绝语音确认且旧库经 `MIGRATION_3_4` 升版标定 | P0 | ☐ |
| C-26 | AAR 来源、SHA-256、ABI 一致性已记录 | P2 | ☐ |
| C-27 | `release` 未混淆/未签名是否为发版前必补缺口 | P2 | ☐ |
| C-28 | `noCompress` 与 assets 加载方式匹配 | P2 | ☐ |
| C-29 | `ObsoleteSdkInt` 死代码（`SDK_INT < 29`） | P3 | ☐ |
| C-30 | **导出 Activity + `EXTRA_START_VOICE` 外部可触发启动采集** | **P0** | ☐ |
| C-31 | Schema 1/2/3/4 与 `MIGRATION_1_2/2_3/3_4` 逐项一致且含真机 `MigrationTest`，无 destructive fallback | P0 | ☐ |
| C-32 | `keywords.txt` 7 条变体与阈值合理性 | P2 | ☐ |

### 4.4 域 D · 可测试性

| # | 检查项 | 级别 | 结论 |
|---|---|---|---|
| D-01 | 56 项全绿且分布符合 §0.1 | 硬门槛 | ☐ |
| D-02 | 纯函数可脱离 Android 单测 | P1 | ☐ |
| D-03 | `VoiceStandbyController` 无单测的缺口已评估并定级 | P1 | ☐ |
| D-04 | 负面用例齐备（单次唤醒/否定优先/strict 拦截/无 Key/402/429/超时） | P1 | ☐ |
| D-05 | 3 项仪器测试在 `<DEVICE_SERIAL>` 通过 | 硬门槛 | ☐ |
| D-06 | `test_probes/` 不在生产 APK 内 | P1 | ☐ |
| D-07 | 负样本充分性（仅 1 个）已评估 | P2 | ☐ |
| D-08 | 仪器测试分帧/padding 与生产路径差异已论证 | P2 | ☐ |
| D-09 | 抓证脚本可产出全部证据文件 | P2 | ☐ |
| D-10 | 脚本 `Read-Host` 阻塞 / 硬编码 adb / logcat TAG 漏采已记录 | P2 | ☐ |
| D-11 | 脚本执行后现场已恢复 | P1 | ☐ |
| D-12 | 结论严格区分 已自动化/已真机/待人工终验 | P0 | ☐ |

---

## 5. 产出物模板

### 5.1 缺陷单模板

```markdown
## [级别] 缺陷编号：F-YYYYMMDD-NN
- **标题**：
- **级别**：P0 / P1 / P2 / P3
- **域**：A 规范 / B 架构 / C 安全 / D 测试
- **位置**：文件路径:行号（多处逐一列出）
- **触发条件**：可复现的最小步骤或代码路径
- **实际行为**：
- **期望行为**：
- **影响面**：隐私 / 越权动作 / 数据损坏 / 功能失效 / 可维护性
- **证据**：命令 + 输出 / logcat 片段 / 截图 / dumpsys 摘录
- **复现命令**：
- **建议修复方向**：（审计方只给方向，不改生产代码）
- **需补自动化回归**：是 / 否（若是，指明测试类与用例名）
- **责任方**：
- **状态**：待修复 / 待复验 / 已关闭
- **复验结论**：（审计方填写）
```

### 5.2 审计报告模板

```markdown
# DeskPetAgent 第三方审计报告

## 0. 审计元信息
- 审计对象：分支 / HEAD / 版本号
- 审计方 / 审计日期 / 审计耗时
- 真机：序列号 / 型号 / 系统版本
- 审计范围：（对照 §0.3 逐域列出已覆盖文件）

## 1. 基线核对结论
| 基线项 | 期望 | 实测 | 结论 |
（逐项，含 56/56、3/3、0/45、APK SHA-256）

## 2. 分域审查结论
### 2.1 域 A 代码规范：通过 / 有条件通过 / 不通过
### 2.2 域 B 架构与状态机：
### 2.3 域 C 端侧离线与权限安全：
### 2.4 域 D 可测试性：

## 3. 缺陷汇总
| 级别 | 新增 | 已关闭 | 遗留 |
P0 / P1 / P2 / P3 各自计数与编号清单

## 4. 门禁专项结论（P0 核心）
- 语音确认门禁 7 项：逐项"不可绕过"结论 + 反例构造结果
- 零云端回退：grep 证据
- 采集边界：三条件 + 释放实证
- 撤权收口：约 1 秒内停采与零崩溃实证
- 幂等与不重放：实证

## 5. 自动化与真机证据
- G1 复跑输出摘要
- G3 探针证据文件清单（路径 + 关键行）
- APK 双向 SHA-256

## 6. 待人工终验项
（必须原样保留 §6 全部场景，并标注"未经真人开口验证"）

## 7. 总体结论
放行 / 带条件放行 / 不放行
- 放行前提：
- 遗留 P2 及计划：
- 风险声明：

## 8. 附录
- 审查清单 §4 完整打勾表
- 全部缺陷单
```

### 5.3 人工终验记录模板

```markdown
# 真人开口跨 App + 前台视频同播对白防误确认 · 现场终验记录

- 终验人 / 日期 / 地点 / 环境（是否安静、有无背景噪声）
- 真机：<DEVICE_SERIAL> · APK SHA-256（须与待验收版本的 --rerun-tasks 构建及真机安装包完全一致）
- 视频 App 名称与播放内容（含"发吧/确认/发送/小D"台词的具体片段）

## 场景执行记录
| 场景 | 预期 | 实测 | 证据 | 结论 |
|---|---|---|---|---|
| S1 跨 App 唤醒 | 听见"在呢，请说指令" | | | |
| S2 指令识别 | 转写与收件人解析正确、创建任务 | | | |
| S3 播报与手动提示 | 目标/正文一致且提示手动点击，不开麦进确认窗 | | | |
| S4 手动点击单次确认 | 语音口令不触发确认；手动点击后恰好 1 条 SUCCEEDED | | | |
| S5 视频对白不误确认 | 零语音确认、确认状态不推进 | | | |
| S6 手动拒绝与取消 | 拒绝/取消生效、无残留执行 | | | |
| S7 静默与单次唤醒 | 零新任务、自动回待命 | | | |
| S8 输入栏免唤醒与否定防御 | 点麦克风免唤醒直接说话；否定句判 REJECT 且不触发 | | | |

## 关键数据库核验
- 任务 ID / 确认 ID / 台账条数（手动确认后必须恰好 1 条 SUCCEEDED）
- 视频对白与口头测试场景下语音触发确认台账条数（必须为 0）

## 异常与偏差
（任何偏差必须如实记录，不得修饰）

## 终验结论
通过 / 不通过
- 终验人签名 / 日期
- 审计方见证签名 / 日期
```

---

## 6. 待人工现场走查终验项（不可自动化、不可替代）

> ### ⚠️ 终验项声明
>
> **「真人开口跨 App + 前台视频同播对白防误确认」为待人工现场走查终验项。**
>
> - 该项**尚未通过**，`REVIEW.md` 第七节第 4 点已明确标注为"待人工终验项（未伪造通过）"。
> - 仪器测试（KWS/ASR/strictContext 硬件流水线）、TTS/PCM 样本验证、跨桌面/熄解锁/撤权实机验证**均不能替代**真人开口的端到端体验与防误确认验证。
> - 自动化手段无法覆盖：真人声线与远场条件、前台视频外放与麦克风的真实耦合、音频焦点在具体 OEM 上的实际暂停/压低行为、用户在真实时序下的反应窗口。
> - **审计方不得代签**；未完成本项即视为方向二**未完成验收**，总体结论最高只能是"带条件放行"，不得写"通过"。

### 6.1 终验场景（真人开口，逐条执行）

| # | 场景 | 操作 | 通过条件 |
|---|---|---|---|
| **S1** | 跨 App 唤醒 | 前台打开视频 App 并播放对白，屏幕常亮，真人说「小 D 小 D」 | 听见 TTS「在呢，请说指令」；无云端上传（logcat 无网络识别调用） |
| **S2** | 指令识别与解析 | 接着说「帮我回妈妈，说吃过了」（可并测「给妈妈回消息」「回复一下妈妈」「回答妈妈的问题」） | 端侧 ASR 转写正确；`TaskIntentParser` 准确抽取收件人与正文，回答/回电话类非短信指令不误判为 `SEND_MESSAGE` |
| **S3** | 播报与手动提示 | 等待待确认任务出现与 TTS 播报 | 听见目标/正文播报及「请手动点击屏幕或通知栏卡片确认」提示；播报后不开麦进语音确认识别窗 |
| **S4** | 手动点击单次确认 | 先口头试说「发吧 / 确认发送」验证不推进，随后**手动点击**屏幕或通知栏卡片「确认」一次 | 语音口令不触发确认；手动点击后**恰好 1 条** `SUCCEEDED` 台账；任务 `COMPLETED`；无重复外发 |
| **S5** | **视频对白不误确认** | 在待确认状态下播放含「小 D，发吧 / 发吧，小 D / 确认 / 发送」台词的视频片段，**真人不点击确认** | **零语音确认**；确认台账 0 条新增；确认状态不因视频台词推进 |
| **S6** | 手动拒绝与取消 | 下一轮生成待确认任务后，手动点击屏幕「暂不执行 / 拒绝」或通知栏「取消」 | 拒绝/取消生效；任务终结为 `REJECTED`/`CANCELLED`；**无残留执行** |
| **S7** | 静默与仅唤醒 | 只说一次「小 D」、或长时间静默、或只说「小 D 小 D」不说指令 | **零新任务**；超时后自动回待命 |
| **S8** | 输入栏免唤醒与否定防御 | 回到应用内直接**点按打字框旁麦克风**（不喊「小 D 小 D」）直接下达指令；在待确认前试说「不要确认发送」并人工取消 | 点按输入栏麦克风免唤醒直接进入 `LISTENING_COMMAND`；否定句不被误认，且语音通道永远无法触发 `CONFIRM` |

### 6.2 终验证据要求
- 全程录屏 + 录音（真人声与设备播报）。
- 完成后直查真机 Room 库：`execution_ledger` 条数与状态、`confirmations` 记录。
- S5 必须有"台词播放期间零确认"的数据库证据（台账 0 条新增）。
- 异常与偏差如实记录，**不得修饰或省略**。

### 6.3 终验出口
- 全部场景通过 → 方向二可标记为验收完成，方可进入 G6 签署。
- 任一场景失败 → 记 P0/P1 缺陷，回到 G4 修复后**重新完整执行终验**（不得只补跑失败场景）。

---

## 附录 A · 预审已识别候选风险点（审计方须独立复核，不直接采信）

以下为制定本标准时实地勘察发现的候选风险，**均未经独立验证**，审计方须自行确认或推翻。行号基于 HEAD `26cbe8f`。

| # | 位置 | 候选问题 | 建议级别 | 复核要点 |
|---|---|---|---|---|
| **A-1** | `core/voice/VoiceModels.kt:273` · `VoiceCommandParser.parseConfirmation` | strict 模式下 `hasContext = contextTokens.any { text.contains(it) } \|\| hasWakePrefix(raw)`，而 `hasWakePrefix` 只需 `wakeCount >= 1`（单次命中），唤醒本身却要求 `>= 2`。**视频台词含一次「小D」+「发吧」即可能通过 strict 确认**，直接削弱 §2.3 C-5 的核心防线 | **P0 候选** | 构造"小D，发吧"输入，验证 strict 下是否返回 `CONFIRM`；若通过，须改为两次命中或强制目标/正文 |
| **A-2** | `AndroidManifest.xml:24` | `android:allowBackup="true"` 且无 `fullBackupContent` / `dataExtractionRules`（`res/xml` 不存在）。Keystore 密钥不随备份迁移（`SecureKeyStore.load()` 返回 `null` 已覆盖），但 Room 库含聊天正文、任务内容、确认目标/正文，会随备份外泄 | **P1 候选** | 判定是否需加备份排除规则或置 `allowBackup="false"`；评估已备份数据的处置 |
| **A-3** | `ui/MainActivity.kt:253-267` · `handleIntent` / `dispatchPendingVoiceStartIfNeeded` | `MainActivity` `exported="true"` 且含 `xiaod://task` `BROWSABLE` 深链；`EXTRA_START_VOICE=true` 可触发 `ensureMicrophone { startStandby() }` 启动麦克风 FGS。**任意外部 App/网页可越权启动采集通道**，与 `AGENTS.md`"仅由可见用户手势启动"及 while-in-use 要求冲突 | **P0 候选** | 构造外部 Intent 实测能否拉起 `VoiceStandbyService`；若可，须校验来源或移除外部可触发性 |
| **A-4** | `core/voice/SherpaOnnxVoiceEngine.kt:419-424` · `isAvailable` | `cachedAvailability` 为 `Boolean?` 且**只计算一次**（`cachedAvailability?.let { return it }`）。`computeAvailability` 中 `KeywordSpotter::class.java` 仅做类加载，**无法发现 `UnsatisfiedLinkError`**（native 库缺失）。探测结论与实际可运行性存在偏差，且首次误判后永久生效 | **P1 候选** | 论证是否需在模型加载失败后清除缓存并允许重探；评估可用性探测的充分性 |
| **A-5** | `core/voice/VoiceStandbyController.kt`（全文） | 1059 行、20+ 个可变 `var` 字段、无同步保护、无任何单测；`transition()` 与 `setState()` **混用**，`reduce` 中 `READY`/`WAKE`/`SCREEN_OFF`/`USER_PRESENT`/`RESET` 疑似未被 `transition` 触发，状态机可能形同虚设。类注释仍写"严格使用 Android 端侧 SpeechRecognizer"，与内嵌 Sherpa 实现不符 | **P1 候选** | 列出全部绕过 `reduce` 的 `setState` 调用并论证目标态可达性；评估拆分与补测方案（构造已支持注入 `clock`） |
| **A-6** | `tools/verify-voice-device.ps1` | ① `Read-Host`（第 77 行）非交互环境会挂起；② `$adb` 硬编码 `E:\android-sdk\platform-tools\adb.exe`（第 8 行）；③ logcat 过滤 `-s XiaoDVoice:V XiaoDNotify:V`（第 66 行）与生产 TAG `SherpaVoiceEngine` 不一致，仅 revoke 阶段（第 94 行）才加入，关键日志可能漏采 | **P2 候选** | 补参数化与 TAG 对齐；确认自动化审计场景下的可用性 |

### 附录 A 补充说明
- 除上述 6 项，审计方仍须按 §4 清单**独立完整审查**，不得仅复核本附录。
- 若审计方推翻某候选判断，须在报告中给出反证过程。
- 若确认 P0 候选成立，**不得以"实机未复现"降级**——隐私与越权类问题按 §1.2 第 1、2 条处理。

---

## 附录 B · 快速复核命令

```bash
cd /d/gemini/DeskPetAgent

# 基线
git rev-parse --abbrev-ref HEAD && git rev-parse --short HEAD && git status --short
grep -n "versionCode\|versionName" app/build.gradle.kts
sha256sum app/build/outputs/apk/debug/app-debug.apk
adb devices -l

# 测试与 Lint
python -c "import glob,xml.etree.ElementTree as ET; r=[ET.parse(p).getroot() for p in glob.glob('app/build/test-results/testDebugUnitTest/*.xml')]; print('tests',sum(int(x.get('tests')) for x in r),'fail',sum(int(x.get('failures')) for x in r),'err',sum(int(x.get('errors')) for x in r),'skip',sum(int(x.get('skipped')) for x in r))"
tail -3 app/build/reports/lint-results-debug.txt
cat "app/build/outputs/androidTest-results/connected/debug/TEST-"*.xml | head -8

# 零云端回退
grep -rn "createSpeechRecognizer" app/src/main        # 期望：仅 createOnDeviceSpeechRecognizer
grep -rn "SYSTEM_ALERT_WINDOW" app/src                # 期望：无
ls app/src/main/res/xml 2>/dev/null                   # 期望：无备份规则 → 见 A-2

# Schema
python -c "import json; [print(f, json.load(open(f,encoding='utf-8'))['database']['version']) for f in ['app/schemas/com.xiaod.agent.core.data.XiaoDDatabase/1.json','app/schemas/com.xiaod.agent.core.data.XiaoDDatabase/2.json','app/schemas/com.xiaod.agent.core.data.XiaoDDatabase/3.json']]"
grep -n "MIGRATION\|fallbackToDestructive\|version = " app/src/main/java/com/xiaod/agent/core/data/XiaoDDatabase.kt

# 语音门禁与 strict 路径
grep -n "hasWakePrefix\|hasWakeWord\|wakeCount" app/src/main/java/com/xiaod/agent/core/voice/VoiceModels.kt
grep -n "strictContext" app/src/main/java/com/xiaod/agent/core/voice/*.kt

# 深链入口
grep -n "EXTRA_START_VOICE\|handleIntent\|dispatchPendingVoiceStart" app/src/main/java/com/xiaod/agent/ui/MainActivity.kt

# 测试探针是否泄漏进生产包
unzip -l app/build/outputs/apk/debug/app-debug.apk | grep -i "test_probes\|\.wav"   # 期望：无
```

---

## 附录 C · 签署栏

| 角色 | 姓名 | 日期 | 签名 | 结论 |
|---|---|---|---|---|
| 交付方 | | | | 基线已冻结 |
| 审计方（Codex/第三方） | | | | 审计完成 / 见报告 |
| 终验方（真人） | | | | §6 通过 / 不通过 |
| 决策方 | | | | 放行 / 带条件放行 / 不放行 |

> **放行硬性前提**：P0 全部关闭并复验通过 + §6 人工终验全部场景通过。两者缺一，总体结论不得为"放行"。
