# 小 D 视觉规范 V2.1 与「原生超级岛 + Dots 四支柱」设计标准

> **唯一视觉基准**：应用内界面全面对齐 **ChatGPT Android 极简中性层级语言**（UI 重构方案 V2.1），品牌图标与 Dot 原型全面统一为 **方案 D · 灵动微倾滴（纯线条单色矢量）**；系统通知栏与小米澎湃超级岛保持独立原生五态规范。

---

## 1. 品牌与纯线条矢量资产（方案 D · 灵动微倾滴）

| 资产文件 | 用途 | 接入位置 |
| --- | --- | --- |
| `res/drawable/xiao_d_launcher.xml` | 桌面自适应图标（白底 `#FFFFFF` + `#0D0D0D` 纯线条微倾水滴与单道内高光微弧，零 3D/发光位图） | `mipmap-anydpi/ic_launcher*.xml`、`ic_launcher_foreground.xml` |
| `res/drawable/ic_xiao_d_monochrome.xml` | Android 13+/HyperOS 桌面单色主题图标（同源纯白描边矢量） | `res/drawable/ic_launcher_monochrome.xml` |
| `res/drawable/xiao_d_avatar.xml` | 暗色超级岛焦点通知品牌微标（纯白单线微倾水滴 + 极简竖眼） | `NotificationController.buildFocusPicsBundle()` |
| `res/drawable/ic_xiao_d_notification.xml` | 状态栏与通知栏小图标（24dp 纯白单线微倾水滴 + 竖眼） | `NotificationController` |
| `DewdropAvatarBadge` & `XiaoDDotGlyph` | 应用内品牌落点与底栏/主页 Dot 伴侣原型（Compose Canvas 纯矢量，静息 `\| \|`、巡检 `^ ^`、暂停 `- -`、待审批角标） | `ui/XiaoDGlyphs.kt` |

---

## 2. 应用内 UI 视觉规范 V2.1

### 2.1 色彩层级 Token（`ui/theme/Color.kt`、`ui/theme/Theme.kt`）

| Token | Light | Dark（OLED） | 使用场景 |
| --- | --- | --- | --- |
| `background` | `#FCFCFC` | `#000000` | 主画布与冷启动窗口背景（浅色托起纯白浮层，深色对齐超级岛纯黑） |
| `surface` | `#FFFFFF` | `#212121` | 侧栏、抽屉、一级卡片 |
| `surfaceElevated` | `#FFFFFF` | `#303030` | 顶栏 44dp 悬浮圆钮、52dp 悬浮输入胶囊、`+` 弹出菜单、Bento 卡片 |
| `surfaceSoft` | `#F3F3F3` | `#212121` | 任务卡、安全确认卡、代码块、设置分组行 |
| `surfacePressed` / `selectedSurface` | `#E8E8E8` / `#EAEAEA` | `#414141` / `#303030` | 按压态、侧栏选中行、底栏选中胶囊 |
| `userBubble` | `#F3F3F3` | `#2B2B2B` | 用户消息气泡（最大宽 78%，20dp 圆角，15/9dp 内边距） |
| `textPrimary` / `Secondary` / `Muted` | `#0D0D0D` / `#5D5D5D` / `#6E6E6E` | `#FFFFFF` / `#CDCDCD` / `#A3A3A3` | 正文、辅助信息、元信息 |
| `hairline` / `border` | `#0D000000` / `#1A000000` | `#1AFFFFFF` / `#26FFFFFF` | 极淡分割线与深色 OLED 浮层 0.5dp 微描边 |
| `actionPrimary` / `onActionPrimary` | `#0D0D0D` / `#FFFFFF` | `#FFFFFF` / `#0D0D0D` | 发送/停止主按钮、确认主按钮 |
| `accentBlue` | `#3A83F7` | `#4B91FF` | 仅用于录音态发送圆、编辑链接与焦点提示 |
| `success` / `warning` / `danger` | `#286449` / `#9A5B13` / `#B42318` | `#8CD1A4` / `#E5B87B` / `#FF8F87` | 仅用于审批提示、异常告警与小图标 |

### 2.2 核心交互、三 Tab 结构与安全红线

1. **底部三 Tab 导航（`XiaoDBottomTabBar`）**：
   - **对话首页（Home）**：悬浮 44dp 顶栏按钮 + 全宽文章流 + 单色文字扫光任务卡（`ShimmeringMonoText`）+ 52dp 悬浮输入胶囊（左 `+` 24dp 浮层菜单 + 原地变形 **40 柱实时点状声纹**，直读 Sherpa PCM，零额外音频线程、零静息动画）；键盘弹起时自动隐藏底栏。
   - **小 D Dots（方案 D `XiaoDDotGlyph`）**：围绕 Dots 四支柱构建——常驻搭档头卡与全局「暂停/恢复」、待审批收件箱、24dp Bento 资料卡网格、独立定时任务面板（单条开关/时间与步数预算护栏/新建与试跑）、长期委托与绝对安全禁区。
   - **空间与工具（Explore）**：两列 24dp 能力卡片（VPS Dots 节点、缓存与用量、执行轨迹、记忆与禁区、预留禁用态手机操控、实验室）+ 最近资料空间快选。
2. **原生多级分类设置（`SettingsDrawerContent`）**：
   - 一级根目录零输入框、零调试堆砌，采用 Android 分组卡片栈（外圆角 `24dp`、内圆角 `4dp`、行距 `2dp`、行高 `56dp`）；
   - 二级子页（语音与超级岛 / 模型与视觉 / VPS Dots 服务端 / 记忆与安全边界）自带返回键与**未保存草稿退出拦截弹窗**；API Key 与 VPS 配对 Token 严格仅存内存草稿并通过 Android Keystore 独立槽位加密保存。
3. **高风险安全确认卡（`InlineToolConfirmationCard`）**：
   - 目标与完整正文 100% 原样完整展示，新增 `ConfirmationTextGuard` 实时检测 **Unicode Bidi 双向控制字符与 ASCII 控制字符** 防视觉欺骗；
   - 普通确认与 `uncertainRecovery` 中断核对严格互斥；新确认卡首次出现自动滚至卡片顶部并暂停粘底；永远仅支持手动点击确认，禁止语音触发。

---

## 3. 原生澎湃超级岛与通知同步架构（独立系统轨）

维持既有 `NotificationController` 独立五态规范与锁屏脱敏策略不变（禁止 `SYSTEM_ALERT_WINDOW`）；通知小图标与超级岛品牌图已同步替换为方案 D 纯线条矢量资源。
