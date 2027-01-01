# 小 D · DeskPetAgent

> [!WARNING]
> **极早期实验状态声明（Pre-Alpha / Experimental）**：本仓库目前处于**极早期个人研发与实验验证阶段**，代码架构、数据模型、权限交互与协议均可能随时发生破坏性变更；部分核心模块尚未完成完整第三方独立终审与全链路真机终验。本项目仅面向具备 Android 与安全风险认知的开发者用于学习、研究与代码评审，**切勿直接用于生产环境、主力敏感账号或无人值守自动操作**。完整条款请务必先阅读文末 [免责声明与风险提示](#免责声明与风险提示重要)。

一个**安全与隐私优先**的原生 Android 个人 AI 助手（Kotlin + Jetpack Compose）。

核心愿景是打造 **「手机安全内核与执行权威 + 本地私有视觉快脑（PC 侧车 / 端侧小模型路由）+ 端侧离线语音与超级岛 + 24/7 自建 VPS 个人 Bot（Dots）」** 协同运转的**手机版 Skydive** 个人智能体。

> **当前真实状态（2027-01-01）**
> - **方向一（Agent 框架 / 幂等账本 / 中断核对）**：核心状态机、Room v4、确认指纹绑定与 5 轮稳定性审计已固化。
> - **方向二（Sherpa-ONNX 端侧离线语音 / 40 柱声纹 / 澎湃超级岛）**：端侧唤醒、流式听写、防误提交加固与超级岛双轨同步已实现；真人外放视频同播场景（S1–S8）待完整终验。
> - **UI 模块化与跨端视觉契约**：本分支已完成巨型 Compose 文件拆分（`ui/chat/` 9 个模块 + `ui/sheets/` 10 个模块）、活文档瘦身与跨端视觉协议定稿（[vision_protocol_v1.md](docs/contracts/vision_protocol_v1.md) + [golden_vectors.json](docs/contracts/golden_vectors.json)）；离线基线为 `69` 个 JVM 测试类 / `585` 项单测通过，Lint `0 error`。
> - **方向三（手机版 Skydive 与本地私有视觉快脑）**：PC 侧私有视觉推理、离线合成数据管线、定向微调与安全交付门禁正在独立迭代中；Android 端 R3 正式仪器复验、`LOCAL_ONLY + SHADOW` 手机↔PC 只观察闭环与核心真机样板（打开 App / 美团逛店至支付前交还 / 微信确认后发一次 / 只读核验）为当前最高优主线（**WIP，尚未完成真机全链路终验**）。
> - **方向五（VPS Dots 服务端）与方向四（实时视频伴看）**：客户端外壳与底层高速采样通道已就位，服务端闭环与伴看能力保持后置，优先收口核心操控与安全真机闭环。

---

## 为什么开源

这是一个个人自用项目，工程主体由人与多个 AI 协作完成（架构边界、安全红线、审计验收与真机验证由本人拍板推进）。

开源的核心目的不是「展示完美成品」，而是：
1. **给项目装一个真实的人类 Code Review 入口**：欢迎任何直接犀利的 Issue——无论是架构解耦、并发竞态、Android 14–17 权限与前台服务边界、安全脱敏缺口还是测试有效性问题。
2. **探索私密、可审计、可自托管的手机 GUI Agent 路线**：不把手机原始敏感截图发往公网云端，支持本机 8GB 消费级显卡自建私有视觉侧车及任意 OpenAI 兼容模型（BYOK）。

> **协作与分支声明**：
> - **欢迎自由 Fork 与创建优化分支**：在遵循 [MITNC-1.1](LICENSE) 许可的前提下，欢迎任何人 Fork 本项目、创建自己的优化分支或进行二次开发与性能/架构改进。
> - **上游母体目前仅单人主导开发**：本主仓库（上游母体）当前仅规划由作者本人单人推进与维护，**暂不直接合并外部 Pull Request**；如果你有好的优化建议、Bug 线索或架构批评，非常欢迎直接提 Issue 讨论或分享你的分支链接。

---

## 核心安全红线（架构级不变量）

1. **模型永不持有执行权，高风险操作仅支持真人手动点击确认（铁律）**
   - 任何外部写操作、敏感跨 App 操作与不可逆写动作均强制挂起 R1 确认卡，**语音、模型与远端服务永远无法触发确认**（`ActionSource.VOICE.allowsConfirmation == false`）。
   - 确认卡 100% 原样完整展示 `actionTarget` 与 `actionContent`（禁止截断、折叠或 Markdown 重解释），并经 `ConfirmationTextGuard` 检测 Unicode Bidi 与隐形控制字符；强杀中断恢复态（`INTERRUPTED_VERIFYING`）互斥隐藏普通确认入口，依托 `execution_ledger` 杜绝重复派发。
2. **端侧 Fail-Closed 隐私脱敏与敏感页硬交还（R2）**
   - 视觉兜底默认关闭（`cuaVisionEnabled = false`），未显式开启时 **0 截屏、0 图像外发**；高速变化流仅在端侧计算轻量 `dHash`，**零整屏位图缓存、流像素绝不外发**。
   - 开启按需视觉后仅在内存完成降采样（短边 ≤ 540px / 长边 ≤ 960px / ≤ 256 KiB）与敏感节点实心黑块涂黑（含新旧遮罩并集与安全外扩，绝不落盘、不进 Room、不打 Logcat）；命中 OS `FLAG_SECURE`、全黑帧、支付/收银台、登录/验证码或系统权限弹窗（覆盖 AOSP / GMS / 小米 HyperOS / 三星等）立即停机交还真人。
   - 凭据独立分槽加密存储（`SecureKeyStore`），与规范化 HTTPS Base URL 指纹强绑定，日志与异常经线性 $O(n)$ 扫描器脱敏，严禁明文 `http://` 与 `SYSTEM_ALERT_WINDOW`。
3. **严格端侧离线语音**
   - 内嵌 `sherpa-onnx`（`arm64-v8a`）中文离线唤醒（「小 D 小 D」）与流式听写，零云端 ASR 回退；默认严格静音，助手回复仅在「更多（`...`）」菜单中按需朗读。

---

## 代码规模与技术栈（本公开分支快照）

| 维度 | 当前现状 |
| --- | --- |
| **原生代码量** | `app/src/main`：119 个 Kotlin 文件 / **40,783 行**<br>`app/src/test`：69 个单测类 / **19,566 行**<br>`app/src/androidTest`：12 个仪器测试类 / **2,861 行**<br>合计 **200 个 Kotlin 文件 / 63,210 行** |
| **UI 与设计体系** | Jetpack Compose + Material 3，中性黑白灰三 Tab（对话 / 小 D Dots / 空间与工具），40 柱自适应实时点状声纹，纯矢量单线微倾水滴品牌图标 |
| **手机操控（CUA）** | 无障碍结构化树压缩（`AccessibilityTreeCompressor`）+ 紧凑动作协议 RIL + 双通道视觉采集（API 34+ 窗口截屏 350ms + `MediaProjection` 200ms 环形流）+ `dHash` 变化检测 + 落点预览覆盖层（仅 `TYPE_ACCESSIBILITY_OVERLAY`） |
| **数据与状态机** | Room `version = 4`（含 Schema 导出与迁移测试）、幂等执行台账 `execution_ledger`、`CuaConfirmationRegistry` 与多代次急停守卫 |
| **离线语音** | 内嵌 Sherpa-ONNX（KWS + Zipformer 流式 ASR）、25Hz 自适应底噪与软 AGC 声纹表 |
| **模型与跨端契约** | OpenAI-Compatible BYOK（主对话 + 独立视觉快脑槽位 + 独立 Dots Token 槽位）与版本化跨端视觉协议（[vision_protocol_v1.md](docs/contracts/vision_protocol_v1.md)） |

---

## 目录结构

```text
app/src/main/java/com/xiaod/agent/
├── core/
│   ├── AgentEngine.kt            # 主任务引擎、确认裁决与急停协调
│   ├── AppGraph.kt               # 手动依赖装配与客户端接线
│   ├── AppPreferences.kt         # 设置持久化与凭据指纹绑定
│   ├── cua/                      # 手机版 Skydive 内核（无障碍树、脱敏涂黑、双通道截屏、RIL 编排、风控与恢复）
│   ├── data/                     # Room v4 数据库、DAO 与迁移
│   ├── llm/                      # OpenAI 兼容客户端、上下文压缩、O(n) 密钥与图像脱敏
│   ├── model/                    # 领域模型、动作身份指纹与状态定义
│   ├── security/                 # Android Keystore 加密凭据分槽存储
│   ├── state/                    # TaskStateRepository、幂等账本与恢复计划
│   └── voice/                    # Sherpa-ONNX 引擎、语音状态机、回声护窗与自适应声纹
├── notify/                       # 系统通知、澎湃超级岛双轨同步与动作广播接收器
├── service/                      # 前台服务（AgentTaskService / VoiceStandbyService / ScreenVisionStreamService）
└── ui/
    ├── chat/                     # 模块化对话流、确认卡、中断核对卡、输入胶囊与声纹（9 个文件）
    ├── sheets/                   # 模块化侧栏、手机操控、模型/视觉/语音/Dots 设置与诊断抽屉（10 个文件）
    └── theme/                    # 中性黑白灰设计 Token 与矢量图形

docs/
├── contracts/                    # 跨端视觉协议规范（vision_protocol_v1.md）与黄金测试向量（golden_vectors.json）
├── standards/                    # UI 设计规范、安全/语音审计标准与已知问题清单
└── archive/                      # 早期阶段归档记录
```

核心规划与工程文档：

- [AGENTS.md](AGENTS.md) —— 协作约束与核心产品/安全红线
- [PLAN.md](PLAN.md) —— 总体产品规划、本地快脑架构与算力/安全边界
- [TASKS.md](TASKS.md) —— 各阶段任务书与验证记录
- [vision_protocol_v1.md](docs/contracts/vision_protocol_v1.md) —— Android ↔ PC 本地视觉快脑共享协议规范与黄金向量
- [DESIGN_SYSTEM.md](docs/standards/DESIGN_SYSTEM.md) —— UI V2.1 极简中性灰阶与纯线条品牌规范
- [KNOWN_ISSUES.md](docs/standards/KNOWN_ISSUES.md) —— 已知技术债与待验证项
- [CODE_AUDIT_STANDARD.md](docs/standards/CODE_AUDIT_STANDARD.md) —— 端侧语音、安全与真机走查标准

---

## 本地构建与测试

环境要求：JDK 17、Android SDK（`compileSdk 36`），在项目根目录配置 `local.properties` 指向本地 `sdk.dir`（如 `sdk.dir=C\:\Android\Sdk`）。

```bash
# 运行全部 JVM 单元测试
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

## 已知边界与下一步重点

- **内核解耦与跨端契约升级（进行中）**：正在推进 Android 端核心域进一步单向解耦、跨端结构化视觉契约升级（显式九元上下文与本地单步定位器边界），以及 `LOCAL_ONLY + SHADOW` 真机只观察联合验证。
- **真机全链路终验待补齐**：R3 正式仪器测试 32 项全绿复验、核心真机样板（跨 App 打开、购物至支付前交还、受控会话确认发送、只读核验）与声学 S1–S8 外放走查仍在推进中。
- **VPS Dots 服务端与视频伴看**：保持后置，待核心操控与安全真机闭环稳固后再推进。

---

## 免责声明与风险提示（重要）

在下载、编译、安装、修改、运行或二次分发本仓库的任何代码、模型配置或文档之前，请仔细阅读并充分理解以下全部声明；**继续使用本仓库即视为您已阅读、理解并完全同意自行承担全部风险**：

1. **极早期研发状态与无稳定性保证（Pre-Alpha / WIP）**
   - 本项目处于**极早期实验与迭代阶段**，大量功能正处于快速重构中，且由个人与多 AI 协作编写。仓库内代码随时可能出现破坏性变更、未发现的逻辑漏洞、并发竞态、内存异常或机型/ROM 兼容性问题。
   - 近期合入的视觉双通道（无障碍窗口截屏 + 200ms `MediaProjection` 高速流）与相关整改**尚未完成最终第三方独立终审与全链路真机终验**；作者不保证代码在任意设备、Android 版本或第三方 App 版本上可正常编译、运行或达到预期效果，也不承担任何持续维护、修复或技术支持义务。

2. **高权限系统能力与自动化操控风险（无障碍 / 屏幕采集）**
   - 本项目涉及 Android `AccessibilityService`（无障碍服务）、`MediaProjection`（屏幕内容采集）与前台服务等高权限系统能力。
   - 尽管工程内设计了端侧敏感区域涂黑、受保护界面（`FLAG_SECURE` / 全黑帧 / 系统权限窗）交还、以及高风险动作手动点击确认等防护机制，**上述机制仅为尽力而为的工程探索，无法保证 100% 覆盖所有机型、定制 ROM、第三方 App 改版、自绘界面或边界竞态场景**。
   - **强烈建议仅在非主力测试机、测试账号及开启「干跑（DRY_RUN）」模式下体验与研究**；请勿在金融支付、交易账户、工作重要会话或任何高价值/不可逆场景下依赖本软件执行操作，亦不得在无人值守状态下放任其自动操控设备。

3. **AI 模型幻觉、外部接口费用与数据隐私责任**
   - 本项目采用 BYOK（自带密钥）模式连接用户自行配置的第三方大模型 API 或自建推理服务。大语言模型与多模态模型存在固有的幻觉、目标识别错误、坐标偏移与指令误解风险，任何模型输出均需由用户独立判断核实。
   - 当用户显式开启视觉或外部模型调用时，相关文本或经端侧处理的图像将发送至用户自行填写的服务端地址；**用户须自行评估所接入模型服务商的隐私政策、跨境合规性、数据留存规则与 API 计费账单**，并妥善保管个人 API Key、设备 Token 与系统权限，作者不接触、不存储、亦不对第三方服务商的行为或产生的任何费用负责。

4. **不构成任何专业或投资建议**
   - 项目中包含的示例性只读读取能力（如行情/盈亏页面信息提取等）仅用于展示端侧只读信息采集与防误触边界，**绝对不构成任何投资建议、财务建议、交易指引或收益承诺**；页面识别可能存在滞后、错位或口径误差，一切数据请以官方应用原始界面为准。

5. **合规使用与第三方平台风控免责**
   - 本项目仅限合法合规的个人学习、研究、技术交流与授权范围内的个人效率实验。**严禁将本项目用于任何违反适用法律法规、违反第三方软件/平台服务条款、绕过安全验证或风控系统、恶意自动化刷量/爬虫、未经授权访问他人设备或侵害他人隐私与合法权益的用途**。
   - 因使用本项目（含无障碍或自动化能力）导致第三方应用账号被限制、风控、冻结或封禁的，全部后果由使用者自行承担。

6. **非专业安全认证声明**
   - 本仓库内的单元测试、文档记录或开发期审计摘要仅代表特定历史提交节点下的开发自检快照，**不构成任何权威第三方信息安全认证、合规审计报告或商用级安全背书**。

7. **「按原样」提供与责任限制（AS-IS / No Liability）**
   - 依据 [MITNC-1.1](LICENSE) 第 3 条，本软件及相关资料完全按 **「原样（AS IS）」** 提供，不提供任何明示或默示的担保（包括但不限于适销性、特定用途适用性、准确性及不侵权担保）。
   - 在适用法律允许的最大范围内，无论因合同、侵权或其他原因，作者及贡献者均不对因使用或无法使用本仓库内容而造成的任何直接、间接、偶然、特殊、惩戒性或后果性损害（包括但不限于设备故障、数据损毁或丢失、隐私泄露、误发消息、账号封禁、资金损失、利润损失或 API 费用损失）承担任何赔偿或法律责任。

---

## 许可协议

本项目源码与随仓资料采用 [MIT + No Capture License (MITNC-1.1)](LICENSE)（`LicenseRef-MITNC-1.1`，Source-Available License，非 OSI 开源许可）发布——该版本由 `MITNC-1.0` 升级而来，改为基于**行为条件**而非点名单一实体：对不触发不对称研究限制或排他性 VIP 门槛条款的所有个人与实体授予完整 MIT 许可（含安全港与 30 天纠偏恢复机制，具体条款以 [LICENSE](LICENSE) 原文为准）。第三方组件遵循各自开源许可（如 Sherpa-ONNX 采用 Apache-2.0）。
