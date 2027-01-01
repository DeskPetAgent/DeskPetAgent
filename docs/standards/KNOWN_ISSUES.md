# 已知技术债 · 待 issue

这里记录我已经知道但还没修的问题。开源后可以逐条建成 GitHub issue（标 `tech-debt`），
让贡献者不必重复发现。

> 维护说明：本文档随代码演进同步，已修复条目保留记录并标注修复方式；未完成项以最新代码为准。

---

## 1. `isAvailable()` 缓存失败结果后永不刷新（已修复）

**原位置**：`app/src/main/java/com/xiaod/agent/core/voice/SherpaOnnxVoiceEngine.kt`

**原问题**：早期实现把 `computeAvailability()` 的返回值无条件写入缓存，
首次调用若因 asset 读取竞争或异常返回 `false`，会永久锁死为不可用，只能杀进程恢复。

**现状**：已改为 `verifiedAvailable` 只缓存成功结果——仅当 `ready == true` 时才写入缓存，
失败结果不缓存，后续调用会重新计算；因此不再存在「一次失败永久不可用」。

**状态**：已修复，保留条目供历史追溯。

---

## 2. `SherpaModelHolder` 单例常驻内存，关闭待命后不释放（已修复）

**原位置**：`SherpaOnnxVoiceEngine.kt`

**原问题**：KWS 与 ASR 模型早期创建后常驻内存、关闭待命也不释放。

**现状**：已新增 `SherpaModelHolder.releaseIfIdle` / `releaseModelsAsync`：
- 关闭待命（`stopStandby`）、服务停止（`onServiceStopped`）后释放 KWS/ASR 模型；
- 锁屏/熄屏进入 `PAUSED_LOCKED` 且已停止采集后也会释放（解锁后由既有 `warmUp` 重新加载）；
- 亮屏 STANDBY 热备期间不释放，避免频繁重载。

**状态**：已修复，保留条目供历史追溯。

---

## 3. `keywords.txt` 与 `hasWakeWord()` 的匹配口径（已核对，原假设不成立）

**原位置**：`app/src/main/assets/sherpa-voice/kws/keywords.txt`、`VoiceModels.kt` `hasWakeWord`

**原担心**：若 `keywords.txt` 只配置单次「小d」，KWS 返回单次匹配会使 `wakeCount = 1 < 2`，导致唤醒永远失败。

**现状**：已核对当前 `keywords.txt` 全部词条（含声调变体与混合变体）均映射 `@小D小D`（双唤醒词），
与 `wakeCount >= 2` 的校验口径一致，原「单唤醒词永不唤醒」假设不成立。

**仍需验证**：真人口声学环境下的实际唤醒率与误唤醒率归入下一条 #4 真机走查。

**状态**：代码口径已核对一致；真实声学效果待真机确认。

---

## 4. 真人开口 + 视频对白同播尚未验证

**位置**：`REVIEW.md` 待人工终验项

**现状**：KWS/ASR/strictContext 已通过硬件仪器测试与 TTS/PCM 样本验证；
跨桌面、熄屏解锁、撤权已实机跑通。

**未验证**：在真实视频 App 播放对白期间，真人开口完成一次完整闭环：
「小 D 小 D」→「在呢，请说指令」→「帮我回妈妈，说吃过了」→ TTS 播报目标与正文 → 手动点击卡片确认
→ 单次 `SUCCEEDED` 台账 + 视频台词/否定语句不误触发确认（以及应用内点按输入栏麦克风免唤醒直接说话）。

**这是本项目最大的验证缺口** —— 仪器测试证明不了真实声学环境下的唤醒率与误唤醒率。

**状态**：待人工现场走查。

---

## 5. Lint 基线说明

**现状**：最近一次 `lintDebug` 基线为 **0 error**；可修的卫生项已批量清理，
剩余 warning 以版本提示与 ABI 提示类非阻断项为主，具体数量以最近一次 `lintDebug` 报告为准。

**说明**：
- 版本提示（`NewerVersionAvailable` / `AndroidGradlePluginVersion`）与 `ChromeOsAbiSupport`
  属于离线环境下的非阻断提示，不为消警告额外引入 `x86_64` ABI 或联网升级依赖；
- 新增代码合入前建议本地跑一次 `lintDebug`，避免重新引入可修 warning。

---

## 6. 验证边界与待授权项

- 部分仪器测试（Room 迁移 `1→4`、FGS 快关快开 20 次前台化等）当前仅完成编译验证，
  待用户授权真机后执行；
- CUA 视觉/快脑能力当前仅提供配置、连通性测试与风险评估门禁，
  尚未接入真实执行器进行外部 App 操作（详见 [PHASE3_HANDOFF_DSH.md](../archive/PHASE3_HANDOFF_DSH.md)）。

---

## 7. UI V2.1 + 方案 D 矢量 + Dots 客户端与真机语音精修状态（2026-12-25 更新）

UI V2.1 + 方案 D 纯线条矢量 + Dots 客户端外壳已于 `91f143e` 固化，随后完成真机实测语音与输入交互精修（输入框零灰角切边、键盘零卡顿、底栏防弹跳、25Hz 自适应底噪声纹、应用内 `DICTATION` 永不自动发送 + `×/■/↑` 手动收口、默认全局静音 + 助手回复「三个点」菜单按需朗读），通过 36 类 / 246 单测、Lint 0 error / 6 warning、Release R8 与 16KB 对齐校验。剩余待办如下：

1. **`SecureKeyStore.Slot.DOTS_TOKEN` 与 VPS URL 指纹绑定（接网前必补）**：当前 Dots 服务端尚未发起真实网络请求，不产生密钥外泄；进入吉隆坡 VPS `xiaod-dots` 真实网络通信前必须补齐类似 DeepSeek/CuaVision 的 Base URL 指纹绑定。
2. **HyperOS 焦点通知 `VectorDrawable` 实机观感微调**：`xiao_d_avatar.xml` / `xiao_d_launcher.xml` 已装机运行，如后续发现超级岛暗/亮色图标微裁或描边细度可继续微调。
3. **VPS `xiaod-dots` 服务端待部署联调**：当前 Dots 页的暂停、定时任务、长期委托与 VPS 配置已支持本机持久化与确认试跑，云端长连接、主动巡检推送与 `action_required` 审批同步将在服务端落地后接入。
4. **方向三 Step 3.2 待推进**：无障碍服务、树压缩器、落点高亮与东方财富只读闭环已形成面向 MiniMax 的详细开工文档，待 Phase A 离线全绿并经独立复审后解锁真机实测。
