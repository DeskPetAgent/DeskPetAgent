# 小 D · DeskPetAgent

一个**隐私优先**的原生 Android 个人 AI 助手（Kotlin + Jetpack Compose）。

目标是打造 **「极简旗舰对话 + 端侧离线语音与系统超级岛 + 手机版 Skydive 跨 App 操控（无障碍树 + 按需/高速视觉双通道）+ 24/7 自建 VPS 个人 Bot（Dots）」** 四位一体的个人智能体。

> **当前真实状态（2026-12-27）**
> - **方向一（Agent 框架 / 幂等账本 / 中断核对）**：已完成并经真机实测与 5 轮稳定性审计固化。
> - **方向二（Sherpa-ONNX 端侧离线语音 / 40 柱声纹 / 澎湃超级岛）**：代码、自动化留证与仪器测试通过；真人外放视频同播场景（S1–S8）待人工终验。
> - **UI V2.1–V2.2（ChatGPT 极简黑白灰三 Tab + 纯线条矢量品牌）与方向三（Skydive 阶段 A/B/C R3：跨机型动态应用索引 + 端侧脱敏窗口截屏 + 200ms MediaProjection 高速画面流 + 安全围栏）**：源码已固化（`62` 个 JVM 单测类 / `548` 条单测离线全绿，Lint `0 error`）；**最终第三方独立 R3 复核与真机全链路终验尚未完成（WIP）**。
> - **方向五（VPS Dots 伴生服务端）与方向四（实时视频伴看）**：客户端配置/外壳与底层高速采样通道已就位，远端服务端闭环与伴看管线为下一阶段工作。

---

## 为什么开源

这是一个个人自用项目，工程主体由人与多个 AI 协作完成（架构边界、安全红线、审计验收与真机验证由本人拍板推进）。

开源的核心目的不是「展示完美成品」，而是：
1. **给项目装一个真实的人类 Code Review 入口**：欢迎任何直接犀利的 Issue——无论是架构过度设计、并发竞态、Android 14–17 权限与前台服务边界、安全脱敏缺口还是测试有效性问题。
2. **探索可审计、可自托管、端云协同的手机 GUI Agent 路线**：不绑定海外闭源高价订阅，支持任意 OpenAI 兼容模型（DeepSeek / Qwen-VL / GLM-4V / 本地 4060 或国产异构卡自建服务）。

> **协作与分支声明**：
> - **欢迎自由 Fork 与创建优化分支**：在遵循 [MITNC-1.0](LICENSE) 许可的前提下，欢迎任何人 Fork 本项目、创建自己的优化分支或进行二次开发与性能/架构改进。
> - **上游母体目前仅单人主导开发**：本主仓库（上游母体）当前仅规划由作者本人单人推进与维护，**暂不直接合并外部 Pull Request**；如果你有好的优化建议、Bug 线索或架构批评，非常欢迎直接提 Issue 讨论或分享你的分支链接。

---

## 核心安全红线（架构级不变量）

1. **高风险操作仅支持手动点击确认（铁律）**
   - 任何外部写操作、敏感跨 App 操作、视觉像素点击（`TapPoint`）均强制挂起 R1 确认卡，**语音永远无法触发确认**（`ActionSource.VOICE.allowsConfirmation == false`）。
   - 确认卡 100% 原样完整展示 `actionTarget` 与 `actionContent`（禁止截断、折叠或 Markdown 重解释），并经 `ConfirmationTextGuard` 检测 Unicode Bidi 与隐形控制字符；强杀中断恢复态（`INTERRUPTED_VERIFYING`）互斥隐藏普通确认入口，防止重复派发。
2. **端侧 Fail-Closed 隐私脱敏与敏感交还（R2）**
   - 视觉兜底默认关闭（`cuaVisionEnabled = false`），未显式开启时 **0 截屏、0 图像外发**。
   - 开启后仅在内存完成降采样（短边 ≤ 540px / 长边 ≤ 960px / ≤ 256 KiB）与敏感节点实心黑块涂黑（含新旧遮罩并集与安全外扩，绝不落盘、不进 Room、不打 Logcat）；命中 OS `FLAG_SECURE`、全黑帧或系统权限弹窗（覆盖 AOSP / GMS / 小米 HyperOS / 三星等）立即停机交还真人。
   - 凭据独立分槽加密存储（`SecureKeyStore`），与规范化 HTTPS Base URL 指纹强绑定，日志与异常经线性 $O(n)$ 扫描器脱敏，严禁明文 `http://` 与 `SYSTEM_ALERT_WINDOW`。
3. **严格端侧离线语音**
   - 内嵌 `sherpa-onnx`（`arm64-v8a`）中文离线唤醒（「小 D 小 D」）与流式听写，零云端 ASR 回退；默认严格静音，助手回复仅在「更多（`...`）」菜单中按需朗读。

---

## 代码规模与技术栈

| 维度 | 当前现状 |
| --- | --- |
| **原生代码量** | `app/src/main`：102 个 Kotlin 文件 / **39,209 行**<br>`app/src/test`：62 个单测类 / **18,497 行**（548 条 JVM 单测）<br>`app/src/androidTest`：11 个仪器测试类 / **2,628 行**<br>合计 **175 个 Kotlin 文件 / 60,334 行** |
| **UI 与设计体系** | Jetpack Compose + Material 3，中性黑白灰三 Tab（对话 / 小 D Dots / 空间与工具），40 柱自适应实时点状声纹，纯矢量单线品牌图标 |
| **手机操控（CUA）** | 无障碍结构化树压缩（`AccessibilityTreeCompressor`）+ 紧凑动作协议 RIL + 双通道视觉采集（API 34+ 窗口截屏 350ms + `MediaProjection` 200ms 环形流）+ `dHash` 变化检测 + 落点预览覆盖层（仅 `TYPE_ACCESSIBILITY_OVERLAY`） |
| **数据与状态机** | Room `version = 4`（含 Schema 导出与迁移测试）、幂等执行台账 `execution_ledger`、`CuaConfirmationRegistry` 与代次急停守卫 |
| **离线语音** | 内嵌 Sherpa-ONNX（KWS + Zipformer 流式 ASR）、25Hz 自适应底噪与软 AGC 声纹表 |
| **模型接入** | OpenAI-Compatible BYOK（主对话 DeepSeek + 独立视觉快脑槽位 + 独立 Dots Token 槽位），支持云端 API 或自建私有推理服务（HTTPS） |

---

## 目录结构

```text
app/src/main/java/com/xiaod/agent/
├── core/
│   ├── AgentEngine.kt            # 主任务引擎、确认裁决与急停协调
│   ├── AppGraph.kt               # 手动依赖装配与双脑客户端接线
│   ├── AppPreferences.kt         # 设置持久化与凭据指纹绑定
│   ├── cua/                      # 手机版 Skydive 内核（无障碍树、脱敏涂黑、双通道截屏、RIL 编排、风控与恢复）
│   ├── data/                     # Room v4 数据库、DAO 与迁移
│   ├── llm/                      # DeepSeek / OpenAI 兼容客户端、上下文压缩、O(n) 密钥与图像脱敏
│   ├── model/                    # 领域模型、动作身份指纹与状态定义
│   ├── security/                 # Android Keystore 加密凭据分槽存储
│   ├── state/                    # TaskStateRepository、幂等账本与恢复计划
│   └── voice/                    # Sherpa-ONNX 引擎、语音状态机、回声护窗与自适应声纹
├── notify/                       # 系统通知、澎湃超级岛双轨同步与动作广播接收器
├── service/                      # 前台服务（AgentTaskService / VoiceStandbyService / ScreenVisionStreamService）
└── ui/                           # Jetpack Compose 三 Tab 界面、确认卡、抽屉与矢量图标
```

核心规划与工程文档：

- [AGENTS.md](AGENTS.md) —— 协作约束与核心产品/安全红线
- [PLAN.md](PLAN.md) —— 四位一体总体产品规划与架构边界
- [TASKS.md](TASKS.md) —— 各阶段目标与验证记录
- [DESIGN_SYSTEM.md](DESIGN_SYSTEM.md) —— UI V2.1 极简中性灰阶与纯线条品牌规范
- [KNOWN_ISSUES.md](KNOWN_ISSUES.md) —— 已知技术债与待验证项
- [CODE_AUDIT_STANDARD.md](CODE_AUDIT_STANDARD.md) —— 端侧语音、安全与真机走查标准

---

## 本地构建与测试

环境要求：JDK 17、Android SDK（`compileSdk 36`），在项目根目录配置 `local.properties` 指向本地 `sdk.dir`（如 `sdk.dir=C\:\\Android\\Sdk`）。

```bash
# 运行全部 JVM 单元测试（62 类 / 548 测）
./gradlew :app:testDebugUnitTest --no-daemon

# 静态检查 + 构建 Debug APK
./gradlew :app:lintDebug :app:assembleDebug --no-daemon

# 构建 R8 混淆 Release APK（含 lintVitalRelease）
./gradlew :app:assembleRelease :app:lintVitalRelease --no-daemon

# 仅编译真机仪器测试包（或连接 Android 14+ 真机运行 connectedDebugAndroidTest）
./gradlew :app:assembleDebugAndroidTest --no-daemon
```

> 说明：离线语音模型资产与 `sherpa-onnx.aar`（`arm64-v8a`，16KB 页对齐）已随仓配置，无需手动下载即可完成离线编译。真机语音/无障碍/高速流验证依赖 Android 14+（API 34+）设备。

---

## 已知边界与待办

- **真机终验待补齐**：Skydive 阶段 B/C 与 R3 整改目前已完成离线单测与三包构建，仍需在 Android 14–17 真机完成全链路实测（跨 App 操作、微信测试会话复核、高速画面流稳定性与声学 S1–S8 外放走查）。
- **VPS Dots 服务端与私有端侧视觉节点**：客户端配置与审批闸门已就绪，24/7 轻量 VPS 调度端与本地 PC（OCR + 轻量 VLM）私有推理节点正在规划推进。
- **实时视频伴看**：作为附带能力延后至核心操控与审批链路真机终验之后推进。

---

## 许可协议

本项目源码采用 [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)（`LicenseRef-MITNC-1.0`）发布——对除 Anthropic / Claude 及其关联方与训练管线之外的所有个人和实体授予完整 MIT 许可。第三方组件遵循各自开源许可（如 Sherpa-ONNX 采用 Apache-2.0）。
