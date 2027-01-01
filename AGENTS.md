# 小 D 协作与开发手册（AGENTS.md）

用户与 Gemini 共同决定任务拆分、架构演进、UI/代码实现与真机调试；独立审计方（Codex / 独立复核）按阶段目标与红线核对源码、构建产物与真机证据，向用户汇报通过项、问题分级（P0–P3）和待验证项。

## 文档索引

- [PLAN.md](PLAN.md)：已确认的总体产品方向、架构边界（含 UI V2.1、Dots 四支柱 VPS 伴生架构、Skydive CUA、视频伴看）。
- [TASKS.md](TASKS.md)：各阶段落地状态、验证指纹与验收通过条件。
- [DESIGN_SYSTEM.md](docs/standards/DESIGN_SYSTEM.md)：UI V2.1 视觉规范、方案 D（灵动微倾滴）纯线条矢量资产与原生澎湃超级岛双轨规范。
- [KNOWN_ISSUES.md](docs/standards/KNOWN_ISSUES.md)：已知技术债、待审计项与真机验证缺口。
- [PHASE3_HANDOFF_DSH.md](docs/archive/PHASE3_HANDOFF_DSH.md)：方向三手机版 Skydive（混合 CUA）交接与分步实施约束。
- [CODE_AUDIT_STANDARD.md](docs/standards/CODE_AUDIT_STANDARD.md)：端侧语音、安全与真机走查（S1–S8）验收标准。

## 已确认的产品边界与工程红线（变更须经用户明确拍板）

1. **高风险外部动作仅支持手动点击确认（铁律）**：
   - 无论来源是本机对话、端侧语音还是云端 VPS Bot，所有外部写操作/跨 App 操作必须经屏幕确认卡或通知栏卡片**手动点击确认**（`ActionSource.VOICE.allowsConfirmation == false`、`VoiceConfirmationGate` 无条件拒绝语音确认）。
   - 确认卡必须 100% 原样完整展示 `actionTarget` 与 `actionContent`（禁止折叠、截断、高度上限或 Markdown 重解释），并启用 `ConfirmationTextGuard` 检测 Unicode Bidi/控制字符防视觉欺骗；`uncertainRecovery == true` 时互斥隐藏普通确认按钮。
2. **严格端侧离线语音与实时声纹**：
   - 仅使用内嵌 `libs/sherpa-onnx.aar`（`arm64-v8a`）与系统端侧回退，严禁任何云端 `SpeechRecognizer` 回退。
   - 输入栏麦克风点按免唤醒直录（`LISTENING_COMMAND`，原地变形为 40 柱实时点状声纹，直读 Sherpa PCM，零额外音频线程、静默待命零重绘），长按开关跨应用「小 D 小 D」待命；无障碍文案必须保留「点按直接说话」供 `tools/verify-voice-device.ps1` 定位。
3. **UI V2.1 与方案 D 纯线条品牌体系**：
   - 应用内界面以 **ChatGPT Android 极简中性灰阶** 为唯一视觉基准（浅色 `#FCFCFC` + 纯白浮层；深色 `#000000` OLED + `#21/#30/#41` 三级灰阶），采用底部三 Tab（对话首页 / 小 D Dots 常驻搭档 / 空间与工具）与原生两级分组设置（一级零输入框）。
   - 桌面图标、通知小图标、超级岛微标与底栏 Dot 原型全面统一为 **方案 D（灵动微倾滴）纯线条矢量**；禁止重新引入 3D 发光位图、闲置无限动画与 `SYSTEM_ALERT_WINDOW`。
4. **常驻个人 Bot（ChatGPT Dots 四支柱 + 自建 VPS）**：
   - 服务端面向自托管 2C 2G Debian 12 VPS，遵循四支柱：① 定时调度 + 时间/步数预算护栏 + 全局暂停；② 独立沙箱（无头浏览器按需拉起、用完即毁以保护 2G 内存）；③ OpenAI-Compatible 模型路由 + MCP/Webhook + 资料卡；④ `action_required` 挂起审批流接入小 D 本地手动确认卡。
   - 公网通信仅允许 `https://` / `wss://` 或 Tailscale 私有组网，配对 Token 与 API Key 仅存内存草稿（严禁入 `rememberSaveable`）并通过 `SecureKeyStore` 独立槽位加密保存。
5. **数据持久化与仓库纪律**：
   - Room 数据库当前为 `version = 4`（`app/schemas/.../4.json`）；确需变更表结构须提前报批并配套 `Migration` + schema 导出 + 迁移仪器测试。
   - 严格工作在 `<REPO_ROOT>` 内，不触碰外层目录；未经用户明确授权不执行 `git commit`，提交时按白名单 stage，严禁 `git add .` 误提交根目录 7 项非跟踪文档（`.github/`、`AUDIT_*.md`、`LICENSE`、`README.md`、`UI_POLISH_PLAN.md`）。
   - 手机操控优先以「打开指定 App → 微信复述确认后发送 → 东方财富只读读取盈亏 → 购物到付款页交还用户」顺序推进；实时视频伴看作为附带能力在主线稳定后推进。
