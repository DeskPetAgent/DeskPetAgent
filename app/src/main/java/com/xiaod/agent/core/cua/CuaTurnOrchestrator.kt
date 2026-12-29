package com.xiaod.agent.core.cua

import com.xiaod.agent.core.llm.DeepSeekClient
import com.xiaod.agent.core.llm.DeepSeekConfig
import com.xiaod.agent.core.llm.DeepSeekMessage
import com.xiaod.agent.core.llm.DeepSeekRequest
import com.xiaod.agent.core.llm.PhoneControlDispatchResult
import com.xiaod.agent.core.llm.PhoneControlToolRequest
import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.ChatRole
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationRequest
import com.xiaod.agent.core.state.TaskStateRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** 用户输入到 CUA 意图的纯 Kotlin 分类结果。 */
sealed interface CuaUserIntent {
    /** L0 用户显式直达打开某个已知或合法包名 App（例：「打开美团」「打开京东」）。 */
    data class DirectOpenApp(val query: String, val target: AppTarget?) : CuaUserIntent

    /** 东方财富只读今日盈亏核对场景。 */
    data class EastmoneyReadOnly(
        val prompt: String,
        val explicitLaunchAllowed: Boolean,
    ) : CuaUserIntent

    /** 显式手机操控 / 当前页面观察多步 RIL 编排任务。 */
    data class PhoneCuaTask(val goal: String) : CuaUserIntent

    /** 「打开 <已装App> <后续动作>」：先 L0 拉起用户点名的 App，再进入通用 RIL 多步观察/执行循环。 */
    data class OpenAppThenAct(
        val appQuery: String,
        val goal: String,
        val target: AppTarget,
    ) : CuaUserIntent

    /** 普通对话/后台任务，继续走既有 DeepSeek / 模拟链路，零侵入。 */
    data object NotCua : CuaUserIntent
}

/** 纯 Kotlin 意图路由器：L0 直达已装 App + 打开后接动作进统一 Skydive 任务，同时不误抢普通聊天/咨询。 */
object CuaIntentRouter {
    private val DIRECT_OPEN_PREFIXES = listOf(
        "请帮我打开", "麻烦你打开", "帮我打开", "麻烦打开", "请打开", "打开",
        "请帮我启动", "帮我启动", "启动", "进入",
    )

    /** B5：仅明确强读取词才允许进入东方财富只读场景；「看看 / 收益 / 查看」等泛词不再接管。 */
    private val EASTMONEY_STRONG_READ_HINTS = listOf("持仓", "盈亏", "资产页", "持仓页", "今日盈亏")

    /** B5：否定句不进入手机操控（「别打开东方财富看看」「不要打开东方财富」）。 */
    private val NEGATION_PREFIXES = listOf("别", "不要", "不用", "莫")

    private val OPEN_SPLIT_PREFIXES = listOf(
        "请帮我打开", "麻烦你打开", "帮我打开", "麻烦打开", "请打开", "打开",
        "请帮我启动", "麻烦你启动", "帮我启动", "启动一下", "启动",
        "帮我运行", "请运行", "运行", "进入",
    )

    private val FOLLOW_UP_CONNECTORS = listOf("然后", "接着", "再帮我", "再", "并帮我", "并", "帮我")

    /** 紧跟 App 名、无空格分隔时，后续动作首字须为明确动作动词（防「打开美团外卖送药」等被误拆）。 */
    private val FOLLOW_UP_ACTION_START_CHARS: Set<Char> =
        "刷查看搜找点进打发输入买订选播读翻滑切关返回收评赞登绑改删导提申预购领签加建使跳确设退停存拨去".toSet()

    private val FOLLOW_UP_QU_ACTION_REGEX = Regex("^去(搜|查|找|看|点|进|打开)")

    private val FINANCIAL_DISCUSSION_HINTS = listOf("股票怎么样", "公司收益怎么样", "股票为什么", "股价为什么")

    private val PHONE_CUA_PREFIXES = listOf(
        "手机操控", "操控手机", "帮我操控", "帮我操作手机", "操作手机",
        "操作当前屏幕", "观察当前屏幕", "看看当前屏幕", "查看当前屏幕",
    )

    /** F3：明确打开类开头不当作咨询问句（「打开美团。」「打开东方财富看看今日盈亏」等正例保留原路由）。 */
    private val EXPLICIT_OPEN_STARTS = listOf(
        "打开", "请打开", "帮我打开", "请帮我打开", "麻烦打开", "麻烦你打开",
        "启动", "请启动", "帮我启动", "启动一下", "进入",
    )

    /** F3：咨询/讨论类问句词表——普通聊天咨询不得被误抢成真操控或跨 App 挂卡。 */
    private val CONSULTATIVE_HINTS = listOf(
        "怎么用", "安全吗", "是什么", "有什么功能", "有哪些", "怎么计算",
        "怎么办", "为什么", "原理", "如何计算", "好不好用", "介绍一下", "啥意思",
    )

    /** F3：纯函数，供 classify 第一优先级调用与 JVM 单测。 */
    fun isConsultativeQuestion(prompt: String): Boolean {
        if (EXPLICIT_OPEN_STARTS.any { prompt.startsWith(it) }) return false
        return CONSULTATIVE_HINTS.any { prompt.contains(it) }
    }

    fun classify(rawPrompt: String, resolver: PackageResolver): CuaUserIntent {
        val prompt = rawPrompt.trim()
        if (prompt.isEmpty()) return CuaUserIntent.NotCua
        // F3：咨询/讨论问句（「手机操控怎么用」「东方财富盈亏怎么计算」）一律交回普通聊天，不误抢。
        if (isConsultativeQuestion(prompt)) return CuaUserIntent.NotCua

        val isNegated = NEGATION_PREFIXES.any { prompt.startsWith(it) } ||
            prompt.contains("别打开") || prompt.contains("不要打开") ||
            prompt.contains("别启动") || prompt.contains("不要启动") || prompt.contains("不用打开")
        val isFinancialDiscussion = FINANCIAL_DISCUSSION_HINTS.any { prompt.contains(it) } ||
            (prompt.contains("股票") && prompt.contains("怎么样"))

        // 1) 东方财富只读场景（优先于普通打开，例如「打开东方财富看看今日盈亏」）。
        // B5：只有明确「打开/启动…东方财富」才免确认直达；「看看东方财富持仓盈亏」必须走 R1 确认卡；
        // 否定句与金融讨论句（含「公司」「股票怎么样」）一律不接管。
        val explicitOpenEastmoney = !isNegated &&
            DIRECT_OPEN_PREFIXES.any { prompt.startsWith(it) } &&
            prompt.contains("东方财富")
        val explicitReadEastmoney = !isNegated &&
            EASTMONEY_STRONG_READ_HINTS.any { prompt.contains(it) } &&
            !prompt.contains("公司") && !prompt.contains("股票怎么样")
        if (prompt.contains("东方财富") && (explicitOpenEastmoney || explicitReadEastmoney)) {
            return CuaUserIntent.EastmoneyReadOnly(
                prompt = prompt,
                explicitLaunchAllowed = explicitOpenEastmoney,
            )
        }

        // 2) L0 用户明确点名直接打开指定 App（静态或动态目录精确/唯一命中；歧义则回候选清单）
        val startsWithDirectOpen = OPEN_SPLIT_PREFIXES.any { prompt.startsWith(it) }
        if (!isNegated && !isFinancialDiscussion && startsWithDirectOpen) {
            when (val res = AppLauncherTool.resolve(prompt, resolver, LaunchOrigin.USER_EXPLICIT)) {
                is LaunchResolution.Ready -> return CuaUserIntent.DirectOpenApp(prompt, res.target)
                is LaunchResolution.NotInstalled -> return CuaUserIntent.DirectOpenApp(prompt, res.target)
                is LaunchResolution.QueryFailed -> return CuaUserIntent.DirectOpenApp(prompt, res.target)
                is LaunchResolution.Ambiguous -> return CuaUserIntent.DirectOpenApp(prompt, null)
                else -> Unit
            }
        }

        // 2b) 「打开 <已装App名> <后续动作>」：排除否定/金融讨论/咨询，先 L0 拉起再进 RIL 多步循环
        if (!isNegated && !isFinancialDiscussion && startsWithDirectOpen) {
            parseOpenThenAct(prompt, resolver)?.let { return it }
        }

        // 3) 显式手机操控 / 当前页面观察多步 RIL 任务
        if (!isNegated && PHONE_CUA_PREFIXES.any { prompt.startsWith(it) }) {
            val cleanedGoal = prompt
                .removePrefix("手机操控")
                .trimStart(' ', '　', ':', '：', '，', ',')
                .ifBlank { prompt }
            return CuaUserIntent.PhoneCuaTask(goal = cleanedGoal)
        }

        return CuaUserIntent.NotCua
    }

    /**
     * 解析「打开 <已装App名> <后续动作>」：
     * - 优先匹配动态已装目录的桌面名与别名（按长度降序，先长后短防子串抢先）；
     * - 内置 KNOWN_APPS 若不在动态目录（如未授权应用列表），须带显式分隔符才拆后续动作，防「打开美团外卖送药」误拆；
     * - 后续动作去除「然后/接着/再」等连接词后必须非空且以明确动作动词开头。
     */
    fun parseOpenThenAct(rawPrompt: String, resolver: PackageResolver): CuaUserIntent.OpenAppThenAct? {
        val prompt = rawPrompt.trim()
        val prefix = OPEN_SPLIT_PREFIXES.filter { prompt.startsWith(it) }.maxByOrNull { it.length } ?: return null
        val rest = prompt.removePrefix(prefix)
            .trimStart(' ', '　', ':', '：')
            .removePrefix("一下")
            .trimStart(' ', '　')
        if (rest.isBlank()) return null

        val catalog = runCatching { resolver.installedLaunchableApps() }.getOrDefault(emptyList())
        data class Candidate(val name: String, val target: AppTarget, val fromCatalog: Boolean)

        val candidates = ArrayList<Candidate>()
        catalog.forEach { app ->
            val names = (listOf(app.displayName) + app.aliases)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            names.forEach { candidates.add(Candidate(it, app, fromCatalog = true)) }
        }
        AppLauncherTool.KNOWN_APPS.forEach { known ->
            val inCatalog = catalog.any { it.packageName == known.packageName }
            val names = (listOf(known.displayName) + known.aliases)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            names.forEach { name ->
                if (candidates.none { it.fromCatalog && it.name == name && it.target.packageName == known.packageName }) {
                    candidates.add(Candidate(name, known, fromCatalog = inCatalog))
                }
            }
        }

        for (candidate in candidates.sortedByDescending { it.name.length }) {
            if (!rest.startsWith(candidate.name, ignoreCase = true)) continue
            val tail = rest.substring(candidate.name.length)
            if (tail.isEmpty()) continue
            val hasSeparator = tail.first().isWhitespace() || tail.first() in charArrayOf(',', '，', ':', '：') ||
                tail.startsWith("然后") || tail.startsWith("接着")
            if (!candidate.fromCatalog && !hasSeparator) continue

            var action = tail.trimStart(' ', '　', ',', '，', ':', '：')
            var stripped = true
            while (stripped) {
                stripped = false
                val connector = FOLLOW_UP_CONNECTORS.firstOrNull { action.startsWith(it) }
                if (connector != null) {
                    val next = action.removePrefix(connector).trimStart(' ', '　', ',', '，')
                    if (next.isNotEmpty() && next.length < action.length) {
                        action = next
                        stripped = true
                    }
                }
            }
            if (action.isEmpty() || action.first() !in FOLLOW_UP_ACTION_START_CHARS) continue
            // 「去」采用正向动作前缀小词表：仅「去搜/去查/去找/去看/去点/去进/去打开」视为动作接续；
            // 「去年买的订单 / 去水印教程 / 去黑头方法 / 去中心化…」等名词性短语一律不拆入 OpenAppThenAct 动作。
            if (action.startsWith("去") && !FOLLOW_UP_QU_ACTION_REGEX.containsMatchIn(action)) {
                continue
            }
            val displayName = candidate.target.displayName
            val goal = "先打开「$displayName」，然后执行：$action"
            return CuaUserIntent.OpenAppThenAct(
                appQuery = candidate.target.packageName,
                goal = goal,
                target = candidate.target,
            )
        }
        return null
    }
}

/**
 * 纯文本脱敏树提示词构造器（严格只消费 `plan.maskedScreen`，零原始快照直传、零截图外发）。
 */
object CuaPromptFormatter {
    const val SYSTEM_PROMPT = """你是手机端只读观察与紧凑动作规划器（小 D CUA）。
你只能看到经端侧脱敏后的无障碍编号树（密码/验证码/卡号已替换为 [MASKED_SECRET]）。
请严格按 FlashCUA RIL 行协议输出动作（每行一条，用 «...» 包裹，不要输出解释性自然语言或 Markdown 代码块）：
- 点击编号节点：«tap#编号»
- 按可见文本点击（仅在能唯一定位时使用）：«tap_text!"搜索"»
- 滚动：«scroll!down,0.6»（方向 up/down/left/right，比例 0.1~1.0；down 表示手指向上滑以向下浏览更多内容）
- 返回上一页：«back» 或 «nav!back»
- 系统导航：«nav!home»（回桌面，将触发手动确认）/ «nav!recents»（最近任务，将触发手动确认）
- 输入文本：«type#编号!"文本"»
- 输出只读结论或最终答复（任务目标达成时必须用 read! 输出结果摘要）：«read!"按页面原样读出的结论或结果"»
- 切换到其他 App（包名取自 Prompt 内「本机已装应用映射」，将触发用户手动确认）：«open!包名»
- 遇到付款/密码/验证码/生物识别/未登录：«handoff!payment_page» 或 «handoff!login_required»

绝对红线：
1. 严禁编造或换算屏幕里没有的数字；
2. 遇到 [MASKED_SECRET] 严禁猜测原值，立即输出 «handoff!masked_privacy»；
3. 单回合最多输出 3 条动作。"""

    /** 视觉快脑专用系统提示词：明确窗口坐标定义、树优先与遮罩红线。 */
    const val VISION_SYSTEM_PROMPT = """你是手机端视觉兜底动作规划器（小 D CUA 快脑）。
你会同时看到经端侧脱敏后的无障碍编号树，以及一张已端侧脱敏的当前应用窗口截图（敏感区域已涂黑）。
请严格按 FlashCUA RIL 行协议输出动作（每行一条，用 «...» 包裹，不要输出解释性自然语言或 Markdown 代码块，单回合最多 3 条）：
- 点击编号节点（优先使用）：«tap#编号»
- 按可见文本点击（仅在能唯一定位时使用）：«tap_text!"搜索"»
- 视觉定位坐标点击（仅当目标控件在无障碍树中缺失或无可读文本时使用，例如自绘按钮、视频画面图标、广告关闭叉号）：«tap@x,y»
  · x,y 为 0..1000 归一化坐标，原点在「所附截图窗口区域」左上角；x=500,y=500 表示截图正中心
- 滚动：«scroll!down,0.6»（方向 up/down/left/right，比例 0.1~1.0；down 表示手指向上滑以向下浏览更多内容）
- 返回上一页：«back» 或 «nav!back»
- 系统导航：«nav!home»（回桌面，将触发手动确认）/ «nav!recents»（最近任务，将触发手动确认）
- 输入文本：«type#编号!"文本"»
- 输出只读结论或最终答复：«read!"按页面原样读出的结论或结果"»
- 切换到其他 App：«open!包名»
- 遇到付款/密码/验证码/生物识别/未登录：«handoff!payment_page» 或 «handoff!login_required»

绝对红线：
1. 优先使用脱敏树里的 «tap#编号» / «tap_text!"..."»；仅当目标控件在树中缺失或无可读文本时才输出 «tap@x,y»；
2. 遇到 [MASKED_SECRET] 或图中黑色遮罩块，严禁猜测或复述原值，立即输出 «handoff!masked_privacy»；
3. 严禁编造屏幕里没有的数字或文字；
4. 单回合最多输出 3 条动作。"""

    fun formatMaskedScreen(
        plan: AndroidSecureMask.MaskPlan,
        truncated: Boolean,
        goal: String,
        historyTrace: List<String>,
        installedApps: List<AppTarget> = emptyList(),
    ): String = buildPrompt(plan, truncated, goal, historyTrace, installedApps = installedApps).text

    /**
     * 选出与当前目标最相关的已装 App（目标中点名了名称/别名的优先），上限 [maxApps] 个，顺序确定。
     */
    fun selectRelevantApps(
        goal: String,
        installedApps: List<AppTarget>,
        maxApps: Int = MAX_APP_MAPPING_LINES,
    ): List<AppTarget> {
        val normalizedGoal = goal.trim().lowercase()
        return installedApps
            .distinctBy { it.packageName }
            .map { app ->
                val exactMention = (listOf(app.displayName) + app.aliases)
                    .map { it.trim().lowercase() }
                    .filter { it.length >= 2 }
                    .any { normalizedGoal.contains(it) }
                val prefixMention = app.displayName.trim().length >= 2 &&
                    normalizedGoal.contains(app.displayName.trim().lowercase().take(2))
                Triple(app, if (exactMention) 2 else if (prefixMention) 1 else 0, app.displayName)
            }
            .sortedWith(compareByDescending<Triple<AppTarget, Int, String>> { it.second }
                .thenBy { it.third.lowercase() }
                .thenBy { it.first.packageName })
            .take(maxApps)
            .map { it.first }
    }

    private const val MAX_APP_MAPPING_LINES = 12

    /** Prompt 拼装结果：`promptTruncated` 如实反映「压缩器截断或预算省略了节点行」。 */
    data class PromptBuild(
        val text: String,
        val promptTruncated: Boolean,
    )

    /**
     * F5：按整行预算拼装脱敏节点树 Prompt。
     *
     * - 固定头部（目标 / 当前前台状态行 / 窗口标题 / 已完成步骤 / 树标题）始终保留；
     * - 节点行按整行累加，保证总长 ≤ [maxChars]，绝不半行截断；超出预算即停止追加并如实标
     *   `truncated=yes` 与 `listed=已列/总数`，避免模型误以为看到了整页。
     */
    fun buildPrompt(
        plan: AndroidSecureMask.MaskPlan,
        truncated: Boolean,
        goal: String,
        historyTrace: List<String>,
        maxChars: Int = MAX_PROMPT_CHARS,
        installedApps: List<AppTarget> = emptyList(),
    ): PromptBuild {
        val screen = plan.maskedScreen
        val fixedLines = ArrayList<String>()
        fixedLines.add("目标：$goal")
        if (screen.windowTitle.isNotBlank()) {
            fixedLines.add("窗口标题：${screen.windowTitle}")
        }
        if (historyTrace.isNotEmpty()) {
            fixedLines.add("已完成步骤：${historyTrace.takeLast(6).joinToString(" -> ")}")
        }
        fixedLines.add("脱敏无障碍节点树：")
        val nodeLines = screen.nodes.map { node ->
            val flags = buildList {
                if (node.clickable) add("click")
                if (node.scrollable) add("scroll")
                if (node.editable) add("edit")
                if (!node.enabled) add("disabled")
            }.joinToString(",")
            val label = buildString {
                if (node.text.isNotBlank()) append('"').append(node.text).append('"')
                if (node.contentDescription.isNotBlank() && node.contentDescription != node.text) {
                    if (isNotEmpty()) append(' ')
                    append("desc=\"").append(node.contentDescription).append('"')
                }
            }.ifEmpty { "\"\"" }
            val idPart = if (node.viewId.isNotBlank()) " id=${node.viewId}" else ""
            val boundsPart = "[${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}]"
            "#${node.id} [$flags] $label$idPart $boundsPart"
        }
        val total = nodeLines.size
        val appLines = selectRelevantApps(goal, installedApps).map { app ->
            "app: ${app.displayName} -> ${app.packageName}"
        }

        fun render(included: Int, appsIncluded: Int, promptTruncated: Boolean): String = buildString {
            append(fixedLines[0]).append('\n')
            append(
                "当前前台：pkg=${screen.normalizedPackage.ifBlank { "unknown" }} | " +
                    "rev=${screen.screenRevision.value} | " +
                    "screen=${screen.screenWidth}x${screen.screenHeight} | " +
                    "truncated=${if (promptTruncated) "yes" else "no"} | " +
                    "listed=$included/$total",
            ).append('\n')
            if (appsIncluded > 0) {
                append("本机已装应用映射（名称 -> 包名，供 open! 使用）：\n")
                for (index in 0 until appsIncluded) {
                    append(appLines[index]).append('\n')
                }
            }
            for (index in 1 until fixedLines.size) {
                append(fixedLines[index]).append('\n')
            }
            for (index in 0 until included) {
                append(nodeLines[index]).append('\n')
            }
        }

        var included = total
        var appsIncluded = appLines.size
        while (included > 0 || appsIncluded > 0) {
            val promptTruncated = truncated || included < total || appsIncluded < appLines.size
            if (render(included, appsIncluded, promptTruncated).length <= maxChars) break
            // 节点行优先保留用于页面操作；超出预算时先整行收缩映射条数，再整行收缩节点行，绝不半行截断。
            if (appsIncluded > 1) {
                appsIncluded -= 1
            } else if (included > 0) {
                included -= 1
            } else {
                appsIncluded = 0
            }
        }
        val promptTruncated = truncated || included < total || appsIncluded < appLines.size
        return PromptBuild(
            text = render(included, appsIncluded, promptTruncated),
            promptTruncated = promptTruncated,
        )
    }

    const val MAX_PROMPT_CHARS = 12_000
}

/** 单回合模型输出：`usedVision` 标识是否真正采用视觉帧规划（false 表示纯文本路径或 Hybrid 降级后的文本规划）。 */
data class CuaRilTurnOutput(
    val chunks: List<String>,
    val usedVision: Boolean,
)

/** CUA 单回合 RIL 模型客户端抽象（生产由既有 DeepSeekClient 纯文本驱动，单测可注入假流）。 */
interface CuaRilModelClient {
    suspend fun generateTurnChunks(
        goal: String,
        maskedTreePrompt: String,
        historyTrace: List<String>,
    ): Result<List<String>>

    /**
     * 视觉兜底扩展：携带已端侧脱敏帧并返回是否真正采用视觉规划。
     * 默认实现回退三参数纯文本方法并标 `usedVision = false`，保证既有实现与全部旧单测零改动兼容。
     */
    suspend fun generateTurnChunks(
        goal: String,
        maskedTreePrompt: String,
        historyTrace: List<String>,
        visionFrame: SanitizedVisionFrame?,
    ): Result<CuaRilTurnOutput> = generateTurnChunks(goal, maskedTreePrompt, historyTrace).map { chunks ->
        CuaRilTurnOutput(chunks = chunks, usedVision = false)
    }
}

/** 复用既有 DeepSeekClient（纯无障碍脱敏文本，零云端视觉外发，尊重离线开关与凭据指纹绑定）。 */
class DeepSeekCuaRilClient(
    private val client: DeepSeekClient,
    private val configProvider: () -> DeepSeekConfig,
) : CuaRilModelClient {
    override suspend fun generateTurnChunks(
        goal: String,
        maskedTreePrompt: String,
        historyTrace: List<String>,
    ): Result<List<String>> {
        val config = configProvider()
        if (!config.enabled) {
            return Result.failure(IllegalStateException("deepseek_unavailable_or_offline"))
        }
        val request = DeepSeekRequest(
            model = config.normalizedModel,
            messages = listOf(
                DeepSeekMessage(role = "system", content = CuaPromptFormatter.SYSTEM_PROMPT),
                DeepSeekMessage(role = "user", content = maskedTreePrompt.take(CuaPromptFormatter.MAX_PROMPT_CHARS)),
            ),
            temperature = 0.0,
            // F5：256 tokens 会让多条 type#/较长 read! 从引号或 » 中间截断，被 N-06 判语法错误整任务误失败。
            maxTokens = 768,
            toolsJson = null,
        )
        return try {
            val response = client.chat(config, request, totalTimeoutMs = TURN_TIMEOUT_MS)
            val content = response.content.orEmpty().trim()
            Result.success(if (content.isEmpty()) emptyList() else content.lines().map { "$it\n" })
        } catch (ce: CancellationException) {
            // P2-D：取消必须原样重抛，不得被 runCatching 吞成「模型请求失败」继续走后续分支。
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private companion object {
        const val TURN_TIMEOUT_MS = 30_000L
    }
}

/** 编排器对任务状态库的操作宿主抽象（解耦 Room，便于 100% JVM 端到端单测）。 */
interface CuaTaskHost {
    suspend fun markRunning(taskId: String, headline: String, detail: String)
    suspend fun appendAssistant(taskId: String, content: String)
    suspend fun logSystem(message: String)
    suspend fun requestConfirmation(
        taskId: String,
        stepId: String?,
        actionId: String,
        title: String,
        actionSummary: String,
        detail: String,
        actionType: ConfirmationActionType,
        actionTarget: String,
        actionContent: String,
        actionFingerprint: String,
    ): ConfirmationRequest?

    suspend fun completeTask(taskId: String, summary: String)
    suspend fun failTask(taskId: String, reason: String)
    suspend fun cancelTask(taskId: String, reason: String, source: String)
}

/** 生产宿主：直接驱动 TaskStateRepository（复用既有手动确认卡与台账状态机）。 */
class RepositoryCuaTaskHost(
    private val repository: TaskStateRepository,
) : CuaTaskHost {
    override suspend fun markRunning(taskId: String, headline: String, detail: String) {
        repository.markBackgroundRunning(taskId, headline, detail)
    }

    override suspend fun appendAssistant(taskId: String, content: String) {
        repository.appendChat(taskId, ChatRole.ASSISTANT, content)
    }

    override suspend fun logSystem(message: String) {
        repository.logSystem(message)
    }

    override suspend fun requestConfirmation(
        taskId: String,
        stepId: String?,
        actionId: String,
        title: String,
        actionSummary: String,
        detail: String,
        actionType: ConfirmationActionType,
        actionTarget: String,
        actionContent: String,
        actionFingerprint: String,
    ): ConfirmationRequest? = repository.requestConfirmation(
        taskId = taskId,
        stepId = stepId,
        actionId = actionId,
        title = title,
        actionSummary = actionSummary,
        detail = detail,
        actionType = actionType,
        actionTarget = actionTarget,
        actionContent = actionContent,
        actionFingerprint = actionFingerprint,
    )

    override suspend fun completeTask(taskId: String, summary: String) {
        repository.completeTask(taskId, summary)
    }

    override suspend fun failTask(taskId: String, reason: String) {
        repository.failTask(taskId, reason)
    }

    override suspend fun cancelTask(taskId: String, reason: String, source: String) {
        repository.cancelTask(taskId, reason, source)
    }
}

/**
 * Step 3.2 生产级 CUA 回合编排器（纯 Kotlin，可完整 JVM 单测）。
 *
 * 完整打通：
 * 1. L0 用户显式直达打开 App（美团 / 京东 / 微信 / 东方财富）；
 * 2. 东方财富只读今日盈亏提取与 4 类停机交还；
 * 3. 多步 RIL 回合循环：
 *    `captureResult` → `AndroidSecureMask.sanitizeScreen`（仅外发 `maskedScreen` 文本）→
 *    `CuaRilModelClient` → **N-06 `CuaTurnBuffer` 整回合缓冲** →
 *    **`CuaPipelineExecutor.executeTurn`** →
 *    遇 `AwaitingConfirmation` 签发 `ConfirmationGrant` + `CuaTaskHost.requestConfirmation` +
 *    **`CuaConfirmationRegistry.register`** →
 *    用户手动点按确认 → `AgentEngine` 走 **N-04 真实执行分支** → `handleConfirmedOutcome` 续跑或收口；
 * 4. 生命周期硬停：息屏 / 解绑 / 打断 / 急停立即取消活跃协程、清缓冲与确认登记、安全收口任务。
 */
class CuaTurnOrchestrator(
    private val screenProvider: CuaScreenProvider,
    private val guide: CuaGuideRenderer,
    private val pipeline: CuaPipelineExecutor,
    private val appLauncher: AppLaunchExecutor,
    private val packageResolver: PackageResolver,
    private val modelClient: CuaRilModelClient,
    private val taskHost: CuaTaskHost,
    private val scope: CoroutineScope,
    private val maxTurns: Int = DEFAULT_MAX_TURNS,
    private val accessibilityConnectedProvider: () -> Boolean = { XiaoDAccessibilityService.isConnected() },
    private val visionConfigProvider: () -> CuaVisionConfig = { CuaVisionConfig() },
    private val visionFrameProvider: CuaVisionFrameProvider = NoopVisionFrameProvider,
    /**
     * P1-2：当前前台包探针（生产取无障碍活跃窗口/前台窗口包名；单测注入可控探针模拟「确认时在小 D → 切回目标 App」）。
     * 返回 null（如无探针环境）时不做前台等待，保持既有立即核对行为。
     */
    private val foregroundPackageProvider: () -> String? = {
        runCatching { XiaoDAccessibilityService.current()?.currentForegroundPackage() }.getOrNull()
    },
    private val confirmationReturnTimeoutMs: Long = DEFAULT_CONFIRM_RETURN_TIMEOUT_MS,
    private val confirmationReturnPollMs: Long = DEFAULT_CONFIRM_RETURN_POLL_MS,
    private val confirmationReturnSettleMs: Long = DEFAULT_CONFIRM_RETURN_SETTLE_MS,
) {
    private val lock = Any()
    private val activeBuffer = CuaTurnBuffer()

    /** B2：已挂手动确认卡（登记表或 DB 待确认）的任务 ID；不依赖 activeTaskId 存活，硬停时按此收口。 */
    private val pendingConfirmTaskIds = mutableSetOf<String>()

    /** 按 taskId 保存视觉进度（仅内存包名/结构签名/停滞标记），跨 R1 确认续跑保留，任务终态/硬停清理。 */
    private val visionProgressByTask = HashMap<String, VisionProgressState>()

    /** B3：硬停/取消代次；确认续跑开始前记录，执行结束后若代次变化则绝不复活续跑。 */
    private var hardStopGeneration: Long = 0L

    /** B4：每次受管任务分配单调序号，finally 只清理自己的那一份 activeTaskId/_running。 */
    private var jobSeq: Long = 0L
    private var activeJobSeq: Long = 0L

    private val _mode = MutableStateFlow(ExecutionMode.DRY_RUN)
    val mode: StateFlow<ExecutionMode> = _mode.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _lastSnapshotSummary = MutableStateFlow("")
    val lastSnapshotSummary: StateFlow<String> = _lastSnapshotSummary.asStateFlow()

    private val _eastmoneyResult = MutableStateFlow("")
    val eastmoneyResult: StateFlow<String> = _eastmoneyResult.asStateFlow()

    /** 冷启动主线程零同步扫包：初始为 0 且 appIndexLoaded=false，由 AppGraph.init 末尾异步热身刷新真实数量。 */
    private val _indexedAppCount = MutableStateFlow(0)
    val indexedAppCount: StateFlow<Int> = _indexedAppCount.asStateFlow()

    private val _appIndexLoaded = MutableStateFlow(false)
    val appIndexLoaded: StateFlow<Boolean> = _appIndexLoaded.asStateFlow()

    private val appIndexRefreshInFlight = AtomicBoolean(false)

    private fun queryCachedAppCount(): Int =
        runCatching { packageResolver.installedLaunchableApps().size }.getOrDefault(0)

    /** 刷新本机已装应用索引并更新面板计数；查询异常时保持空结果并如实返回当前计数。 */
    fun refreshInstalledAppIndex(): Int {
        val count = runCatching { packageResolver.refreshInstalledLaunchableApps().size }
            .getOrDefault(0)
        _indexedAppCount.value = count
        _appIndexLoaded.value = true
        return count
    }

    /** UI 侧异步刷新入口：PackageManager 阻塞 IPC 放到 Dispatchers.IO 并对并发刷新去重合并，不阻塞主线程与 Default 池。 */
    fun refreshInstalledAppIndexAsync(onResult: (Int) -> Unit = {}) {
        if (!appIndexRefreshInFlight.compareAndSet(false, true)) {
            onResult(_indexedAppCount.value)
            return
        }
        scope.launch(Dispatchers.IO) {
            val count = try {
                refreshInstalledAppIndex()
            } finally {
                appIndexRefreshInFlight.set(false)
            }
            onResult(count)
        }
    }

    /** 该任务当前是否由编排器受管（含运行中 Job 或待确认登记），供主引擎避免把托管任务交回 DeepSeek/模拟器。 */
    fun managesTask(taskId: String): Boolean = synchronized(lock) {
        activeTaskId == taskId || taskId in pendingConfirmTaskIds
    }

    /**
     * 主对话 `operate_phone` 工具手动确认后的真实派发入口：
     * 校验无障碍在线后，立即在本任务 ID 上启动编排器受管 Job（先可选 L0 拉起目标 App，再进通用 RIL 回合循环）。
     * 绝不调用模拟执行器；后续 R1 逐级确认、R2 交还与最终结果汇报均由编排器真实驱动。
     */
    fun dispatchFromMainBrain(request: PhoneControlToolRequest): PhoneControlDispatchResult {
        if (!runCatching { accessibilityConnectedProvider() }.getOrDefault(false)) {
            return PhoneControlDispatchResult.Rejected(
                code = "accessibility_not_enabled",
                userMessage = "无障碍服务未开启或未连接，请先去「空间与工具 → 手机操控」开启无障碍权限。",
            )
        }
        val goal = request.goal.trim()
        if (goal.isBlank()) {
            return PhoneControlDispatchResult.Rejected("empty_goal", "手机操控目标为空，未移交执行。")
        }
        val initialApp = request.appQuery?.trim()?.ifBlank { null }
        startTurnLoop(
            taskId = request.taskId,
            goal = goal,
            initialLaunchQuery = initialApp,
            initialLaunchOrigin = LaunchOrigin.MODEL_PLANNED,
            initialLaunchConfirmed = true,
        )
        return PhoneControlDispatchResult.Dispatched(
            summary = "已移交真实手机操控流水线（模式=${_mode.value.label}，初始应用=${initialApp ?: "当前前台"}）",
        )
    }

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeTaskId: String? = null

    /** 当前受管任务 ID（只读；确认续跑期间对该任务可见，便于外部观测与测试）。 */
    val activeTask: String?
        get() = synchronized(lock) { activeTaskId }

    /** 该任务是否正由编排器受管 Job 执行（恢复/服务启动路径据此避免误接管或误取消活跃 CUA 任务）。 */
    fun isTaskActive(taskId: String): Boolean = synchronized(lock) {
        activeTaskId == taskId && activeJob?.isActive == true
    }

    fun setMode(newMode: ExecutionMode) {
        _mode.value = newMode
        if (newMode == ExecutionMode.DRY_RUN) {
            // 切干跑立即毫秒级清空高速流环形缓冲（高速流未接入或非 StreamAware 实现时为 no-op）。
            (visionFrameProvider as? StreamAwareVisionProvider)?.clearStreamFramesNow(
                "已切换干跑预览，已清空高速画面流缓存帧",
            )
        }
    }

    fun classifyIntent(prompt: String): CuaUserIntent =
        CuaIntentRouter.classify(prompt, packageResolver)

    /** 抽屉面板快捷「观察当前页面」：只产出脱敏结构摘要，绝不回显原始敏感文字。 */
    fun observeCurrentPageSummary(onSummary: (String) -> Unit = {}) {
        scope.launch {
            val result = screenProvider.captureResult()
            val summary = if (result == null) {
                "无障碍服务未连接或采样失败（fail-closed）"
            } else {
                formatSanitizedSummary(result)
            }
            _lastSnapshotSummary.value = summary
            onSummary(summary)
        }
    }

    /** 抽屉面板快捷「东方财富今日盈亏只读核对」：若当前不在东方财富，按显式点击先打开再只读提取。 */
    fun runEastmoneyQuickCheck(onResult: (String) -> Unit = {}) {
        // F4：后台有 CUA 任务在跑时拒绝并发（否则 launchTrackedJob 抢占会把后台任务落库取消），
        // 且干跑模式下不自动 startActivity 切走外部 App。
        val busy = synchronized(lock) { activeJob?.isActive == true }
        if (busy) {
            val msg = "当前有手机操控任务正在执行，为避免打断任务，请先在任务结束或停止后再做快捷核对。"
            _eastmoneyResult.value = msg
            onResult(msg)
            return
        }
        val allowLaunch = _mode.value == ExecutionMode.LIVE
        launchTrackedJob(taskId = null) {
            val outcome = performEastmoneyReadOnlyFlow(
                taskId = null,
                explicitLaunchAllowed = allowLaunch,
            )
            _eastmoneyResult.value = outcome.text
            onResult(outcome.text)
        }
    }

    /** 入口 1：L0 用户明确点名打开指定 App（如「打开美团」「打开京东」）。 */
    fun startDirectAppOpen(taskId: String, query: String): Job =
        launchTrackedJob(taskId) {
            if (_mode.value == ExecutionMode.DRY_RUN) {
                // 实操阻断升级：L0 显式直达入口在干跑模式下同样 0 次 startActivity、0 次前台探针轮询。
                taskHost.markRunning(taskId, "手机操控（干跑预览）…", "干跑模式仅记录打开应用计划，不真实切换外部 App。")
                taskHost.completeTask(
                    taskId,
                    "干跑预览：已记录打开「$query」的计划，干跑模式不自动切换外部 App、0 真实手势；如需真实拉起应用请切换到「实操」模式。",
                )
                return@launchTrackedJob
            }
            taskHost.markRunning(taskId, "正在打开指定应用…", "L0 用户显式指令，直接校验并拉起目标应用。")
            val outcome = appLauncher.launch(query, LaunchOrigin.USER_EXPLICIT, confirmed = false)
            _indexedAppCount.value = queryCachedAppCount()
            when (outcome) {
                is AppLaunchOutcome.Launched -> {
                    val reply = "已打开「${outcome.target.displayName}」（${outcome.target.packageName}）并确认进入前台。"
                    // P2-G：completeTask 自带追加聊天消息，不再前置 appendAssistant 造成双气泡。
                    taskHost.completeTask(taskId, reply)
                }

                is AppLaunchOutcome.Ambiguous -> {
                    taskHost.completeTask(taskId, formatAmbiguousAppsMessage(query, outcome.candidates))
                }

                is AppLaunchOutcome.ConfirmationRequired -> {
                    val msg = "应用「${outcome.target.displayName}」需要手动确认后才能切换。"
                    taskHost.failTask(taskId, msg)
                }

                is AppLaunchOutcome.Failed -> {
                    taskHost.failTask(taskId, describeLaunchFailure(outcome, query))
                }
            }
        }

    /** 入口 2：东方财富今日持仓盈亏只读任务（聊天或语音发起）。 */
    fun startEastmoneyReadOnly(
        taskId: String,
        explicitLaunchAllowed: Boolean,
        expectedGen: Long? = null,
    ): Job =
        launchTrackedJob(taskId, expectedGen = expectedGen) {
            taskHost.markRunning(taskId, "正在进行东方财富只读核对…", "仅按脱敏无障碍树原样读取，严禁编造或绕过脱敏。")
            val outcome = performEastmoneyReadOnlyFlow(
                taskId = taskId,
                explicitLaunchAllowed = explicitLaunchAllowed,
            )
            // P2：内部哨兵串绝不写入面板结果或聊天记录。
            if (outcome.kind == EastmoneyFlowKind.PENDING_CONFIRMATION) {
                // 已挂起 R1 跨 App 确认卡：等待用户手动点击，不再提前结束任务。
                if (CuaConfirmationRegistry.size() > 0 && taskId == activeTaskId) {
                    return@launchTrackedJob
                }
                // 确认卡未能挂起或已随硬停失效：清理可能残留的登记并取消任务，绝不 failTask(哨兵串)。
                CuaConfirmationRegistry.discardForTask(taskId)
                synchronized(lock) { pendingConfirmTaskIds.remove(taskId) }
                withContext(NonCancellable) {
                    taskHost.cancelTask(taskId, "跨 App 确认未能挂起（可能已硬停或取消），已终止本次只读核对。", "系统")
                }
                return@launchTrackedJob
            }
            _eastmoneyResult.value = outcome.text
            // P2-G + P3-05：读出结果与预期内干跑预览均用 completeTask 中性收口（不再误标「执行失败：干跑预览」）；
            // 真实停机交还/失败仍用 failTask。两者均自带聊天追加，不再前置 appendAssistant。
            if (outcome.kind == EastmoneyFlowKind.READOUT || outcome.kind == EastmoneyFlowKind.DRY_RUN_PREVIEW) {
                taskHost.completeTask(taskId, outcome.text)
            } else {
                taskHost.failTask(taskId, outcome.text)
            }
        }

    /** 入口 3：多步 RIL 手机操控回合循环（模型纯文本流 → N-06 整回合缓冲 → executeTurn → 确认卡/执行）。 */
    fun startTurnLoop(
        taskId: String,
        goal: String,
        startTurnIndex: Int = 0,
        initialTrace: List<String> = emptyList(),
        initialLaunchQuery: String? = null,
        initialLaunchOrigin: LaunchOrigin = LaunchOrigin.USER_EXPLICIT,
        initialLaunchConfirmed: Boolean = false,
        expectedGen: Long? = null,
    ): Job = launchTrackedJob(taskId, expectedGen = expectedGen) {
        val currentMode = _mode.value
        val trace = ArrayList<String>(initialTrace)
        taskHost.markRunning(
            taskId,
            if (currentMode == ExecutionMode.DRY_RUN) "手机操控（干跑预览）…" else "手机操控（实操）…",
            "正在观察脱敏页面结构并规划动作。",
        )

        if (initialLaunchQuery != null) {
            if (currentMode == ExecutionMode.DRY_RUN) {
                // B1：干跑模式绝不调用 appLauncher.launch（startActivity 与 probe 轮询计数严格为 0），直接给干跑说明。
                trace.add("dry_run_open:$initialLaunchQuery")
                val targetLabel = resolveDryRunTargetLabel(initialLaunchQuery)
                val dryRunCopy = if (goal.startsWith("先打开「")) {
                    "干跑预览：已在计划中记录「$goal」，干跑模式不自动切换外部 App、0 真实手势；如需真实拉起并操作请切换到「实操」模式。"
                } else {
                    "干跑预览：已在计划中记录先打开「$targetLabel」再执行「$goal」，干跑模式不自动切换外部 App、0 真实手势；如需真实拉起并操作请切换到「实操」模式。"
                }
                taskHost.completeTask(taskId, dryRunCopy)
                return@launchTrackedJob
            }
            // LIVE 分支保持原有逻辑不变
            taskHost.markRunning(taskId, "正在打开指定应用…", "先按点名拉起目标 App 并核对前台，随后进入页面操控。")
            when (val launch = appLauncher.launch(initialLaunchQuery, initialLaunchOrigin, initialLaunchConfirmed)) {
                is AppLaunchOutcome.Launched -> {
                    trace.add("l0_open:${launch.target.displayName}")
                    screenProvider.awaitWindowStability(quietWindowMs = 450L, maxWaitMs = 2_000L)
                    currentCoroutineContext().ensureActive()
                }

                is AppLaunchOutcome.Ambiguous -> {
                    taskHost.completeTask(taskId, formatAmbiguousAppsMessage(initialLaunchQuery, launch.candidates))
                    return@launchTrackedJob
                }

                is AppLaunchOutcome.ConfirmationRequired -> {
                    taskHost.failTask(taskId, "应用「${launch.target.displayName}」需要手动确认后才能切换。")
                    return@launchTrackedJob
                }

                is AppLaunchOutcome.Failed -> {
                    taskHost.failTask(taskId, describeLaunchFailure(launch, initialLaunchQuery))
                    return@launchTrackedJob
                }
            }
        }

        var visionProgress = synchronized(lock) {
            if (startTurnIndex == 0) visionProgressByTask.remove(taskId)
            visionProgressByTask[taskId] ?: VisionProgressState()
        }
        for (turn in startTurnIndex until maxTurns) {
            // 微补丁 M1：循环开头先查取消状态——硬停取消后绝不再发模型请求或执行任何手势。
            currentCoroutineContext().ensureActive()
            // P3-1：窗口/包名竞态重观察在独立内层循环完成，不消耗业务规划回合 turn；连续超上限 failTask 交还。
            var reobserveAttempts = 0
            var expectedPackage = ""
            var promptPlan: AndroidSecureMask.MaskPlan
            var promptTruncated = false
            var lastSummaryBase = ""
            var visionFrame: SanitizedVisionFrame? = null
            var visionFrameEpoch: Long? = null
            var visionSummarySuffix = " · 纯树"
            while (true) {
                val captured = screenProvider.captureResult()
                if (captured == null) {
                    val msg = "无障碍服务未连接或无法读取当前页面结构（fail-closed），已安全停止；请到「空间与工具 → 手机操控」开启无障碍权限后再试。"
                    taskHost.failTask(taskId, msg)
                    return@launchTrackedJob
                }
                lastSummaryBase = formatSanitizedSummary(captured)

                val plan = AndroidSecureMask.sanitizeScreen(captured.snapshot)
                if (plan.requiresHumanTakeover) {
                    guide.clearImmediately()
                    _lastSnapshotSummary.value = "$lastSummaryBase · 敏感交还"
                    val msg = "检测到敏感界面（${plan.sensitiveKind?.label ?: "受保护界面"}），已立即停止自动化并交还给你手动处理。"
                    // P2-G：停机交还用 failTask，避免顶栏 headline 误显示「任务完成」。
                    taskHost.failTask(taskId, msg)
                    return@launchTrackedJob
                }

                expectedPackage = captured.snapshot.normalizedPackage
                promptPlan = plan
                promptTruncated = captured.truncated
                visionFrame = null
                visionFrameEpoch = null
                visionSummarySuffix = " · 纯树"

                // 按需视觉兜底：默认开关关闭 / 配置不可用 / 树已截断 / 敏感页 / 系统权限弹窗 → 0 次截屏调用，100% 纯文本树。
                val visionConfig = runCatching { visionConfigProvider() }.getOrDefault(CuaVisionConfig())
                val triggerReason = CuaVisionFallbackPolicy.shouldRequestVision(
                    plan = plan,
                    config = visionConfig,
                    goal = goal,
                    progress = visionProgress,
                    truncated = captured.truncated,
                )
                if (triggerReason != null) {
                    val captureStartMs = System.nanoTime() / 1_000_000L
                    val epochAtCaptureStart = VisionStreamRuntimeRegistry.imageEgressEpoch()
                    val captureOutcome: VisionCaptureResult = try {
                        visionFrameProvider.captureSanitizedFrame(plan, expectedPackage)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        VisionCaptureResult.Unavailable("vision_capture_exception:${e.javaClass.simpleName}")
                    }
                    when (captureOutcome) {
                        is VisionCaptureResult.Ready -> {
                            val fresh = captureOutcome.freshPlan
                            val freshUnusable = fresh != null && (
                                fresh.maskedScreen.normalizedPackage != expectedPackage ||
                                    fresh.requiresHumanTakeover || !fresh.captureAllowed || fresh.blackoutRequired
                                )
                            if (freshUnusable) {
                                if (reobserveAttempts >= MAX_REOBSERVE_ATTEMPTS) {
                                    _lastSnapshotSummary.value = "$lastSummaryBase · 窗口未稳定交还"
                                    taskHost.failTask(taskId, reobserveExhaustedMessage(reobserveAttempts))
                                    return@launchTrackedJob
                                }
                                reobserveAttempts += 1
                                taskHost.logSystem("视觉帧复核发现页面状态变化，正在重新观察当前页面（第 $reobserveAttempts/$MAX_REOBSERVE_ATTEMPTS 次，不占规划回合）。")
                                screenProvider.awaitWindowStability(quietWindowMs = 250L, maxWaitMs = 600L)
                                awaitVisionThrottleCooldown(captureStartMs)
                                currentCoroutineContext().ensureActive()
                                continue
                            }
                            if (VisionStreamRuntimeRegistry.isImageEgressBlockedByUser() ||
                                VisionStreamRuntimeRegistry.imageEgressEpoch() != epochAtCaptureStart
                            ) {
                                // P2-1：截屏在途期间用户已置隐私阻断（epoch 变化或锁为 true）→ 弃帧转纯文本树。
                                visionFrame = null
                                visionFrameEpoch = null
                                visionSummarySuffix = " · 纯树（已停共享）"
                                taskHost.logSystem("屏幕共享已被拒绝或停止：为保护隐私不再外发任何截图，本次仅使用纯无障碍文本树规划。")
                                break
                            }
                            if (fresh != null) {
                                promptPlan = fresh
                                promptTruncated = captureOutcome.freshTruncated
                                lastSummaryBase = formatSanitizedPlanSummary(fresh, captureOutcome.freshTruncated)
                            }
                            val frame = captureOutcome.frame
                            visionFrame = frame
                            visionFrameEpoch = epochAtCaptureStart
                            visionSummarySuffix = formatVisionFrameSummarySuffix(
                                frame,
                                visionConfig,
                                captureOutcome.sourceChannel,
                            )
                            break
                        }

                        is VisionCaptureResult.SecureWindowBlocked -> {
                            // R2 硬红线：受保护界面 / 全黑帧必须立即停机交还真人，绝不降级盲点或退回文本继续。
                            guide.clearImmediately()
                            _lastSnapshotSummary.value = "$lastSummaryBase · 截屏拦截交还"
                            val msg = "检测到受保护界面（${captureOutcome.reason}），无法安全截屏，已立即停止自动化并交还给你手动处理。"
                            taskHost.failTask(taskId, msg)
                            return@launchTrackedJob
                        }

                        is VisionCaptureResult.Unavailable -> {
                            if (CuaVisionFrameSanitizer.shouldReobserveAfterUnavailable(captureOutcome.reason)) {
                                // 跨包/窗口变化等竞态原因：禁止拿旧 plan 文本调模型，也不打「退回纯文本树」误导日志，直接内层重观察。
                                if (reobserveAttempts >= MAX_REOBSERVE_ATTEMPTS) {
                                    _lastSnapshotSummary.value = "$lastSummaryBase · 窗口未稳定交还"
                                    taskHost.failTask(taskId, reobserveExhaustedMessage(reobserveAttempts))
                                    return@launchTrackedJob
                                }
                                reobserveAttempts += 1
                                taskHost.logSystem("视觉截屏遇窗口竞态（${captureOutcome.reason}），正在重新观察当前页面（第 $reobserveAttempts/$MAX_REOBSERVE_ATTEMPTS 次，不占规划回合）。")
                                screenProvider.awaitWindowStability(quietWindowMs = 250L, maxWaitMs = 600L)
                                awaitVisionThrottleCooldown(captureStartMs)
                                currentCoroutineContext().ensureActive()
                                continue
                            }
                            if (captureOutcome.reason == "image_egress_blocked_by_user") {
                                // 用户拒绝录屏授权 / 停止共享：不静默改用窗口截屏外发，纯文本树规划并诚实标注。
                                taskHost.logSystem("屏幕共享已被拒绝或停止：为保护隐私不再外发任何截图，本次仅使用纯无障碍文本树规划。")
                                visionSummarySuffix = " · 纯树（已停共享）"
                                break
                            }
                            // 非竞态不可用（如 API<34 / 间隔过短 / 树截断）：如实退回纯文本树并跳出内层循环。
                            taskHost.logSystem("视觉截屏暂不可用（${captureOutcome.reason}），已安全退回纯无障碍文本树规划。")
                            break
                        }
                    }
                }
                break
            }

            // 唯一外发出口：严格仅使用 promptPlan.maskedScreen 构造文本树；视觉帧仅在触发策略与端侧脱敏闸门全部通过后附带。
            // F5：按整行预算拼装，超出预算时如实标 truncated=yes 与 listed=已列/总数，不半行截断。
            val installedApps = runCatching { packageResolver.installedLaunchableApps() }
                .getOrDefault(emptyList())
            val builtPrompt = CuaPromptFormatter.buildPrompt(
                plan = promptPlan,
                truncated = promptTruncated,
                goal = goal,
                historyTrace = trace,
                installedApps = installedApps,
            )
            currentCoroutineContext().ensureActive()
            if (visionFrame != null &&
                (VisionStreamRuntimeRegistry.isImageEgressBlockedByUser() ||
                    (visionFrameEpoch != null && VisionStreamRuntimeRegistry.imageEgressEpoch() != visionFrameEpoch))
            ) {
                // P2-1：组 prompt 期间用户置锁 → 发模型请求前最后闸口弃图转纯文本树（HTTP 带图请求为 0）。
                visionFrame = null
                visionFrameEpoch = null
                visionSummarySuffix = " · 纯树（已停共享）"
                taskHost.logSystem("屏幕共享已被拒绝或停止：为保护隐私不再外发任何截图，本次仅使用纯无障碍文本树规划。")
            }
            val modelOutput = modelClient.generateTurnChunks(goal, builtPrompt.text, trace, visionFrame)
                .getOrElse { error ->
                    _lastSnapshotSummary.value = lastSummaryBase +
                        if (visionFrame != null) " · 规划失败" else visionSummarySuffix
                    val msg = if (error.message == "deepseek_unavailable_or_offline") {
                        "当前处于离线模拟或未配置 DeepSeek API Key，无法驱动多步手机操控规划；你可以直接用「打开美团/京东」或「东方财富只读核对」。"
                    } else {
                        "手机操控规划请求失败：${error.javaClass.simpleName}，已安全停止。"
                    }
                    taskHost.failTask(taskId, msg)
                    return@launchTrackedJob
                }
            val chunks = modelOutput.chunks
            // 只有 Hybrid/视觉模型真正返回 usedVision=true 时才把坐标当窗口坐标映射并标视觉定位点击。
            val usedVision = visionFrame != null && modelOutput.usedVision
            // 按本回合实际采用的模型口径更新面板摘要：Hybrid 降级为文本时如实标「纯树（视觉降级）」，不误标「视觉帧」。
            _lastSnapshotSummary.value = lastSummaryBase + when {
                usedVision -> visionSummarySuffix
                visionFrame != null -> " · 纯树（视觉降级）"
                else -> visionSummarySuffix
            }

            // N-06 整回合 RIL 缓冲：全量 feed 到 finish() 且零错误后才送入 executeTurn。
            // P2-D：activeBuffer 与 onHardStop 的 reset 统一在 lock 下访问，lock 内只做内存操作不做挂起调用。
            val turnResult = synchronized(lock) {
                activeBuffer.reset()
                chunks.forEach { chunk -> activeBuffer.feed(chunk) }
                activeBuffer.finish()
            }
            if (!turnResult.executable) {
                val errorSummary = turnResult.errors.joinToString(", ") { "L${it.line}:${it.code}" }
                taskHost.logSystem("N-06 整回合 RIL 校验失败（已拦截，0 执行）：$errorSummary")
                val msg = "模型本回合输出包含不合法指令（$errorSummary），按安全边界整回合已拒绝（执行数 0）。"
                taskHost.failTask(taskId, msg)
                return@launchTrackedJob
            }
            if (turnResult.actions.isEmpty()) {
                val msg = "模型本回合未产出进一步页面动作，已停止。"
                taskHost.completeTask(taskId, msg)
                return@launchTrackedJob
            }

            // 仅真正由视觉脑产出（usedVision=true）的 TapPoint 才按窗口 captureBounds 映射；
            // Hybrid 降级后的文本脑 TapPoint 本就是全屏 0..1000 坐标，严禁二次映射。
            val frameForTurn = if (usedVision) visionFrame else null
            val actionsForExecution = if (frameForTurn != null) {
                turnResult.actions.map { action ->
                    if (action is RilAction.TapPoint) {
                        val (screenX, screenY) = mapVisionPointToScreenNormalized(
                            x = action.x,
                            y = action.y,
                            captureBounds = frameForTurn.captureBounds,
                            screenWidth = frameForTurn.screenWidth,
                            screenHeight = frameForTurn.screenHeight,
                        )
                        action.copy(x = screenX, y = screenY)
                    } else {
                        action
                    }
                }
            } else {
                turnResult.actions
            }
            val outcome = pipeline.executeTurn(
                actions = actionsForExecution,
                mode = currentMode,
                expectedPackageName = expectedPackage,
                extraTruncated = builtPrompt.promptTruncated,
            )
            when (outcome) {
                is CuaTurnOutcome.Completed -> {
                    trace.addAll(outcome.planTrace)
                    if (outcome.readOutputs.isNotEmpty()) {
                        val readout = outcome.readOutputs.joinToString("\n")
                        taskHost.completeTask(taskId, readout)
                        return@launchTrackedJob
                    }
                    if (currentMode == ExecutionMode.DRY_RUN) {
                        val preview = "干跑预览完成（高亮 ${outcome.dryRunCount} 步，真实手势 0 次）：${outcome.planTrace.joinToString(" → ")}"
                        taskHost.completeTask(taskId, preview)
                        return@launchTrackedJob
                    }
                    // LIVE 模式下 R0 动作已执行并等待稳定，继续下一观察回合
                    visionProgress = CuaVisionFallbackPolicy.progressAfterTurn(
                        plan = promptPlan,
                        turnStalled = outcome.executedCount == 0 && outcome.dryRunCount == 0,
                    )
                    synchronized(lock) {
                        if (activeTaskId == taskId) visionProgressByTask[taskId] = visionProgress
                    }
                }

                is CuaTurnOutcome.AwaitingConfirmation -> {
                    val preConfirmProgress = CuaVisionFallbackPolicy.progressAfterTurn(
                        AndroidSecureMask.sanitizeScreen(outcome.screen),
                        turnStalled = false,
                    )
                    val registered = suspendForManualConfirmation(
                        taskId = taskId,
                        stepId = "cua_turn_$turn",
                        action = outcome.action,
                        assessment = outcome.assessment,
                        screen = outcome.screen,
                        mode = currentMode,
                        goal = goal,
                        nextTurnIndex = turn + 1,
                        historyTrace = trace.toList(),
                        resumeEastmoneyReadOnly = false,
                        visionLocated = usedVision && outcome.action is RilAction.TapPoint,
                        preConfirmProgress = preConfirmProgress,
                    )
                    if (!registered) {
                        val msg = "无法签发安全确认凭证，已停止执行。"
                        taskHost.failTask(taskId, msg)
                    }
                    return@launchTrackedJob
                }

                is CuaTurnOutcome.HumanTakeover -> {
                    guide.clearImmediately()
                    val msg = if (outcome.reason == CuaPipelineExecutor.REASON_SYSTEM_PERMISSION_DIALOG) {
                        "检测到系统权限授权弹窗，涉及权限授予已交还给你手动点击允许/拒绝（小 D 不代点权限授权）。"
                    } else {
                        "触发 R2 安全交还（${outcome.reason}），已立即停止自动化，请你手动完成。"
                    }
                    taskHost.failTask(taskId, msg)
                    return@launchTrackedJob
                }

                is CuaTurnOutcome.Blocked -> {
                    val visionUsableNow = runCatching { visionConfigProvider() }.getOrDefault(CuaVisionConfig()).usable
                    if (outcome.reason == CuaRiskGate.REASON_TAP_TEXT_NOT_FOUND &&
                        !usedVision &&
                        visionUsableNow &&
                        !promptTruncated &&
                        turn + 1 < maxTurns
                    ) {
                        taskHost.logSystem("按文本未定位到唯一控件，下一回合启用视觉兜底重试。")
                        visionProgress = CuaVisionFallbackPolicy.progressAfterTurn(
                            plan = promptPlan,
                            turnStalled = true,
                        )
                        synchronized(lock) {
                            if (activeTaskId == taskId) visionProgressByTask[taskId] = visionProgress
                        }
                        continue
                    }
                    val msg = when (outcome.reason) {
                        CuaPipelineExecutor.REASON_TYPE_TEXT_CONTROL_CHAR_REJECTED ->
                            "输入内容包含不可见控制字符，已拒绝（执行数 0）。"

                        CuaPipelineExecutor.REASON_SCREEN_TRUNCATED_REOBSERVE ->
                            "当前页面节点过多已被截断，为防漏判敏感按钮已拦截盲坐标点击（执行数 0）。"

                        else -> "动作因页面版本或安全校验未通过被拦截（${outcome.reason}），已停止。"
                    }
                    taskHost.failTask(taskId, msg)
                    return@launchTrackedJob
                }

                is CuaTurnOutcome.ScreenUnavailable -> {
                    val msg = "页面采样不可用（${outcome.reason}），已停止。"
                    taskHost.failTask(taskId, msg)
                    return@launchTrackedJob
                }

                is CuaTurnOutcome.DriverFailed -> {
                    val msg = "页面动作未能执行（${outcome.reason}），已停止且未假写成功。"
                    taskHost.failTask(taskId, msg)
                    return@launchTrackedJob
                }
            }
        }

        val limitMsg = "已达到单次手机操控最大回合上限（$maxTurns 轮），已自动停止。"
        taskHost.completeTask(taskId, limitMsg)
    }

    /**
     * N-04 确认执行后的收口与续跑：由 [com.xiaod.agent.core.AgentEngine.resolveTaskAction] 在执行完
     * `pipeline.executeConfirmedAction` 后调用，杜绝确认后任务卡死在 RUNNING/WAITING。
     */
    suspend fun handleConfirmedOutcome(
        taskId: String,
        pending: CuaConfirmationRegistry.Pending,
        outcome: CuaConfirmedOutcome,
        expectedGen: Long? = null,
    ) {
        synchronized(lock) {
            pendingConfirmTaskIds.remove(taskId)
            val willResumeLoop = outcome is CuaConfirmedOutcome.Succeeded &&
                !pending.resumeEastmoneyReadOnly &&
                pending.goal.isNotBlank() &&
                pending.nextTurnIndex < maxTurns
            if (!willResumeLoop) visionProgressByTask.remove(taskId)
        }
        when (outcome) {
            is CuaConfirmedOutcome.Succeeded -> {
                // 微补丁 M1：awaitWindowStability 前后各核一次硬停代次，代次变化后绝不启动下一轮。
                val validBeforeWait = expectedGen == null ||
                    synchronized(lock) { hardStopGeneration == expectedGen && activeTaskId == taskId }
                if (!validBeforeWait) return
                taskHost.logSystem("CUA 真实执行成功（台账 ${outcome.ledgerId}）：${outcome.summary}")
                screenProvider.awaitWindowStability()
                val validAfterWait = expectedGen == null ||
                    synchronized(lock) { hardStopGeneration == expectedGen && activeTaskId == taskId }
                if (!validAfterWait) return
                when {
                    pending.resumeEastmoneyReadOnly -> {
                        startEastmoneyReadOnly(taskId, explicitLaunchAllowed = false, expectedGen = expectedGen)
                    }

                    pending.goal.isNotBlank() && pending.nextTurnIndex < maxTurns -> {
                        startTurnLoop(
                            taskId = taskId,
                            goal = pending.goal,
                            startTurnIndex = pending.nextTurnIndex,
                            initialTrace = pending.historyTrace + "confirmed:${outcome.summary}",
                            expectedGen = expectedGen,
                        )
                    }

                    else -> {
                        val done = "已完成你手动确认的手机操控动作。"
                        taskHost.completeTask(taskId, done)
                    }
                }
            }

            is CuaConfirmedOutcome.Stale -> {
                guide.clearImmediately()
                val msg = "确认后页面、前台应用或目标内容已变化（${outcome.reason}），本次动作已作废（执行数 0），请重新观察后再确认。"
                // cancelTask 自带追加聊天消息，不再前置 appendAssistant 造成双气泡。
                taskHost.cancelTask(taskId, msg, "页面跳变作废")
            }

            is CuaConfirmedOutcome.HumanTakeover -> {
                guide.clearImmediately()
                val msg = "确认后目标页面进入敏感状态（${outcome.reason}），已停止自动化并交还给你手动处理。"
                taskHost.failTask(taskId, msg)
            }

            is CuaConfirmedOutcome.Rejected -> {
                if (outcome.reason == "dry_run_preview_only") {
                    // P2-E：确认后已切到干跑模式 → 中性提示并正常收口，不报错失败。
                    val msg = "当前已切换为干跑预览模式，本次确认不会执行真实动作（执行数 0）；如需真实执行请切回实操后重新发起。"
                    taskHost.completeTask(taskId, msg)
                } else {
                    val msg = if (outcome.reason == CuaPipelineExecutor.REASON_SCREEN_TRUNCATED_REOBSERVE) {
                        "当前页面结构被截断，盲坐标点击存在漏判风险，已拒绝执行（执行数 0）。"
                    } else {
                        "本次确认执行被安全策略拒绝（${outcome.reason}），执行数 0。"
                    }
                    taskHost.failTask(taskId, msg)
                }
            }

            is CuaConfirmedOutcome.Failed -> {
                val msg = if (outcome.reason == CuaPipelineExecutor.REASON_TYPE_TEXT_CONTROL_CHAR_REJECTED) {
                    "输入内容包含不可见控制字符，已拒绝（执行数 0）。"
                } else {
                    "确认后真实执行失败（${outcome.reason}），台账已如实记为失败。"
                }
                taskHost.failTask(taskId, msg)
            }

            is CuaConfirmedOutcome.Unknown -> {
                val msg = "确认后真实执行中途异常（${outcome.reason}），台账已记为未知状态待核对。"
                taskHost.failTask(taskId, msg)
            }
        }
    }

    /** B3 微补丁：供 AgentEngine 在锁内裁决确认时捕获硬停代次基线（synchronized(lock) 不与 engineMutex 形成逆序）。 */
    fun snapshotHardStopGeneration(): Long = synchronized(lock) { hardStopGeneration }

    /**
     * B3：手动确认后的真实执行与续跑。由 [com.xiaod.agent.core.AgentEngine.resolveTaskAction] 在释放
     * engineMutex 后调用；执行 + 续跑全程挂在编排器受管 Job 上（activeTaskId / activeJob 覆盖全程），
     * 急停或 stopTask 能立即取消到，且急停代次变化后绝不复活续跑。
     *
     * @param expectedGen 锁内裁决时捕获的硬停代次基线；为 null 时取当前代次（兼容旧调用）。
     */
    fun runConfirmedContinuation(
        taskId: String,
        confirmationId: String,
        pending: CuaConfirmationRegistry.Pending,
        source: ActionSource,
        expectedGen: Long? = null,
    ): Job = launchTrackedJob(
        taskId = taskId,
        expectedGen = expectedGen,
        onStaleGen = {
            // 并发 P0-1 + M1 Window 1：代次失效时不抢占 activeJob、0 手势，仍兜底落库取消原任务（仓库对终态幂等 no-op）。
            taskHost.cancelTask(taskId, "确认后触发安全硬停，本次操控已取消（执行数 0）。", "安全硬停")
        },
    ) {
        val startGen: Long = expectedGen ?: snapshotHardStopGeneration()
        synchronized(lock) {
            pendingConfirmTaskIds.remove(taskId)
        }
        // 微补丁 M1：续跑启动前即核对代次；若锁内裁决后已发生硬停，兜底取消（仓库对终态任务幂等 no-op）并退出，0 手势。
        val genOkBeforeRun = synchronized(lock) { hardStopGeneration == startGen }
        if (!genOkBeforeRun) {
            taskHost.cancelTask(taskId, "确认后触发安全硬停，本次操控已取消（执行数 0）。", "安全硬停")
            return@launchTrackedJob
        }
        try {
            // P1-2：用户在 MainActivity 点确认后，小 D 处于前台（包名 != 目标 App）。在消费 grant 之前先短时等待用户切回目标应用；
            // 回到目标包后由 pipeline.executeConfirmedAction 重新采样核对窗口/包名/锚点/落点签名并一次性消费 grant。
            val expectedPackage = pending.expectedPackageName.trim()
            if (source.allowsConfirmation && _mode.value != ExecutionMode.DRY_RUN && expectedPackage.isNotBlank()) {
                val initialFg = runCatching { foregroundPackageProvider() }.getOrNull()?.trim()
                if (!initialFg.isNullOrEmpty() && initialFg != expectedPackage) {
                    when (awaitReturnToTargetApp(taskId, expectedPackage, initialFg, startGen)) {
                        ConfirmReturnWaitResult.RETURNED -> Unit // 继续下方核对执行
                        ConfirmReturnWaitResult.ABORTED -> return@launchTrackedJob // 急停/取消接管，0 手势不复活
                        ConfirmReturnWaitResult.TIMEOUT -> {
                            val seconds = (confirmationReturnTimeoutMs.coerceAtLeast(1_000L) / 1_000L).toInt()
                            val stillValidOnTimeout = synchronized(lock) {
                                hardStopGeneration == startGen && activeTaskId == taskId
                            }
                            if (!stillValidOnTimeout) return@launchTrackedJob
                            guide.clearImmediately()
                            taskHost.logSystem("确认后超时未切回目标应用：本次确认 0 手势未执行，安全收口（未走硬取消）。")
                            taskHost.completeTask(
                                taskId,
                                "未在 $seconds 秒内切回目标应用，本次确认未执行任何动作（执行数 0），已安全结束；如需执行请重新发起确认并在提示时限内返回目标应用。",
                            )
                            return@launchTrackedJob
                        }
                    }
                }
            }

            val outcome = pipeline.executeConfirmedAction(
                action = pending.action,
                grant = pending.grant,
                source = source,
                // P2-E：执行时重新读取当前真实模式（确认后被切到 DRY_RUN 则只高亮不真执行）。
                mode = _mode.value,
                taskId = pending.taskId,
                stepId = pending.stepId,
                confirmationId = confirmationId,
                expectedPackageName = pending.expectedPackageName,
                targetAnchor = pending.targetAnchor,
            )
            taskHost.logSystem("CUA 真实执行结果：${describeConfirmedOutcome(outcome)}")
            currentCoroutineContext().ensureActive()
            val stillValid = synchronized(lock) {
                hardStopGeneration == startGen && activeTaskId == taskId
            }
            if (!stillValid) {
                // 已被急停/取消/抢占：不再续跑，由急停方负责 cancelTask。
                return@launchTrackedJob
            }
            if (outcome is CuaConfirmedOutcome.Stale) {
                // P1-2：回到目标 App 后跨页/锚点/签名已变化 → 安全作废本次确认（0 手势），给出明确中文文案并不以「页面跳变取消」误杀任务。
                guide.clearImmediately()
                taskHost.completeTask(
                    taskId,
                    "确认后目标页面或位置已变化（${outcome.reason}），本次动作已安全作废未执行（执行数 0）；如需继续请在当前页面重新发起观察与确认。",
                )
                return@launchTrackedJob
            }
            handleConfirmedOutcome(taskId, pending, outcome, expectedGen = startGen)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            taskHost.failTask(taskId, "手机操控确认后执行异常，已终止任务")
        }
    }

    private enum class ConfirmReturnWaitResult { RETURNED, TIMEOUT, ABORTED }

    /**
     * P1-2 确认后回目标应用短时等待门（全程不消费 grant、0 手势）：
     * - 前台包回到 [expectedPackage] 后先短暂静置再复核一次包名仍为目标包（防经过小 D 闪切），通过后返回 [ConfirmReturnWaitResult.RETURNED]；
     * - 超过 [confirmationReturnTimeoutMs] 返回 [ConfirmReturnWaitResult.TIMEOUT]；
     * - 协程取消或硬停代次/activeTaskId 失效立即中止（返回 ABORTED 或抛 CE），绝不误执行。
     */
    private suspend fun awaitReturnToTargetApp(
        taskId: String,
        expectedPackage: String,
        initialForeground: String,
        startGen: Long,
    ): ConfirmReturnWaitResult {
        val timeoutMs = confirmationReturnTimeoutMs.coerceAtLeast(50L)
        val timeoutSeconds = (timeoutMs / 1_000L).coerceAtLeast(1L)
        taskHost.markRunning(
            taskId,
            "已批准 · 等待你切回目标应用",
            "请在 $timeoutSeconds 秒内切回目标应用（用最近任务键切回，从目标页直接打开小 D 时按返回键亦可），核对原目标未变后将自动执行一次；未返回前不会执行任何动作。",
        )
        taskHost.logSystem("确认已批准：当前前台为 $initialForeground，请在 $timeoutSeconds 秒内切回目标应用（包名 $expectedPackage），返回前 0 手势。")
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        val pollMs = confirmationReturnPollMs.coerceIn(1L, 1_000L)
        while (true) {
            currentCoroutineContext().ensureActive()
            val genStillOk = synchronized(lock) { hardStopGeneration == startGen && activeTaskId == taskId }
            if (!genStillOk) return ConfirmReturnWaitResult.ABORTED

            val fgNow = runCatching { foregroundPackageProvider() }.getOrNull()?.trim()
            if (fgNow == expectedPackage) {
                delay(confirmationReturnSettleMs.coerceAtLeast(0L))
                currentCoroutineContext().ensureActive()
                val genOkAfterSettle = synchronized(lock) { hardStopGeneration == startGen && activeTaskId == taskId }
                if (!genOkAfterSettle) return ConfirmReturnWaitResult.ABORTED
                val fgAfterSettle = runCatching { foregroundPackageProvider() }.getOrNull()?.trim()
                if (fgAfterSettle == expectedPackage) return ConfirmReturnWaitResult.RETURNED
            }

            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) return ConfirmReturnWaitResult.TIMEOUT
            val remainingMs = (remainingNs / 1_000_000L).coerceAtLeast(1L)
            delay(minOf(pollMs, remainingMs))
        }
    }

    private fun describeConfirmedOutcome(outcome: CuaConfirmedOutcome): String = when (outcome) {
        is CuaConfirmedOutcome.Succeeded -> "succeeded"
        is CuaConfirmedOutcome.Failed -> "failed:${outcome.reason}"
        is CuaConfirmedOutcome.Unknown -> "unknown:${outcome.reason}"
        is CuaConfirmedOutcome.Stale -> "stale:${outcome.reason}"
        is CuaConfirmedOutcome.Rejected -> "rejected:${outcome.reason}"
        is CuaConfirmedOutcome.HumanTakeover -> "human_takeover:${outcome.reason}"
    }

    /** 急停（抽屉急停按钮）：同步停止无障碍高亮与活跃编排任务。 */
    fun emergencyStop() {
        // F6-3：Service 存活时其 hardStop 内部已通过 onHardStopListener 回调 onHardStop，避免重复触发两次。
        val svc = XiaoDAccessibilityService.current()
        if (svc != null) {
            svc.hardStop(CuaLifecycleGuard.Trigger.EMERGENCY_STOP)
        } else {
            onHardStop(CuaLifecycleGuard.Trigger.EMERGENCY_STOP)
        }
    }

    /** 外部取消某任务时同步清理其活跃编排协程与待确认项；cancel 移到锁外避免持锁触发网络断开回调。 */
    fun stopTask(taskId: String) {
        CuaConfirmationRegistry.discardForTask(taskId)
        val jobToCancel: Job?
        synchronized(lock) {
            // F2：任何针对任务的 stopTask 都推进硬停代次（不再只在 activeTaskId 匹配时推进），
            // 保证旧代次的确认续跑必然失效，不会在已被取消的任务上继续执行。
            hardStopGeneration += 1L
            pendingConfirmTaskIds.remove(taskId)
            visionProgressByTask.remove(taskId)
            if (activeTaskId == taskId) {
                jobToCancel = activeJob
                activeJob = null
                activeTaskId = null
                activeBuffer.reset()
                _running.value = false
            } else {
                jobToCancel = null
            }
        }
        jobToCancel?.cancel()
        guide.clearImmediately()
    }

    /** 息屏 / 无障碍解绑 / 打断 / 急停统一硬停入口（幂等）；cancel 移到锁外避免主线程持锁阻塞。 */
    fun onHardStop(trigger: CuaLifecycleGuard.Trigger) {
        val affectedTaskIds: List<String>
        val jobToCancel: Job?
        synchronized(lock) {
            hardStopGeneration += 1L
            // B2：按「所有受影响 taskId」收口——待确认任务（含登记表已丢的残留卡）+ 活跃任务。
            affectedTaskIds = (pendingConfirmTaskIds + listOfNotNull(activeTaskId) + CuaConfirmationRegistry.taskIdsSnapshot())
                .filter { it.isNotBlank() }
                .distinct()
            pendingConfirmTaskIds.clear()
            visionProgressByTask.clear()
            jobToCancel = activeJob
            activeJob = null
            activeTaskId = null
            activeBuffer.reset()
            _running.value = false
        }
        jobToCancel?.cancel()
        CuaConfirmationRegistry.clear()
        guide.clearImmediately()
        // 生命周期硬停同步收口高速画面流：
        // - 显式急停单独走 emergencyStopStreamSession：停流并同步作废急停前已签发/已领取未注册的投屏令牌（R3-FINAL-P2-01）；
        // - 息屏/解绑停服释放当前投影，但不误清用户并发新授权；打断/取消只毫秒级清缓存帧。
        (visionFrameProvider as? StreamAwareVisionProvider)?.let { streamAware ->
            when (trigger) {
                CuaLifecycleGuard.Trigger.EMERGENCY_STOP ->
                    streamAware.emergencyStopStreamSession("触发安全硬停（${trigger.label}），已停止高速画面流并作废待领取授权令牌")

                CuaLifecycleGuard.Trigger.SCREEN_OFF,
                CuaLifecycleGuard.Trigger.ON_UNBIND,
                -> streamAware.stopStreamSession("触发安全硬停（${trigger.label}），已停止高速画面流并释放录屏令牌")

                CuaLifecycleGuard.Trigger.ON_INTERRUPT,
                CuaLifecycleGuard.Trigger.TASK_CANCELLED,
                -> streamAware.clearStreamFramesNow("触发安全硬停（${trigger.label}），已清空高速画面流缓存帧")
            }
        }
        if (affectedTaskIds.isNotEmpty()) {
            scope.launch {
                affectedTaskIds.forEach { affectedTaskId ->
                    taskHost.cancelTask(
                        affectedTaskId,
                        "触发安全硬停（${trigger.label}），已立即终止手机操控并作废待确认卡。",
                        trigger.label,
                    )
                }
            }
        }
    }

    /** 签发一次性 grant、挂起手动确认卡并写入 [CuaConfirmationRegistry]。 */
    internal suspend fun suspendForManualConfirmation(
        taskId: String,
        stepId: String,
        action: RilAction,
        assessment: RiskAssessment,
        screen: UiScreenSnapshot,
        mode: ExecutionMode,
        goal: String,
        nextTurnIndex: Int,
        historyTrace: List<String>,
        resumeEastmoneyReadOnly: Boolean,
        visionLocated: Boolean = false,
        preConfirmProgress: VisionProgressState? = null,
    ): Boolean {
        val riskContext = RiskContext(
            screen = screen,
            expectedRevision = screen.screenRevision,
            expectedPackageName = screen.normalizedPackage,
            targetNode = null,
            switchesApp = action is RilAction.OpenApp ||
                (action is RilAction.Nav && action.target != NavTarget.BACK),
            // P2-E：使用当前真实模式快照，不再硬编码 LIVE。
            mode = mode,
        )
        val grant = CuaRiskGate.issueConfirmationGrant(
            assessment = assessment,
            action = action,
            context = riskContext,
            source = ActionSource.IN_APP,
        ) ?: return false

        // P2-C：确认卡文案取脱敏后的节点 label，避免卡号/PII 经 actionSummary 落库到事件与聊天。
        val maskedScreen = AndroidSecureMask.sanitizeScreen(screen).maskedScreen
        val (actionType, title, summary, target, content) =
            buildConfirmationCardFields(action, screen, maskedScreen, visionLocated)
        val detail = buildString {
            appendLine("触发原因：${assessment.reason}")
            appendLine("来源应用：${screen.normalizedPackage.ifBlank { "未知" }}")
            appendLine("绑定屏幕版本：rev ${screen.screenRevision.value}")
            append("风险分级：R1（需手动点击确认；确认后若目标内容或前台应用变化将自动作废）")
        }
        val (startGen, wasActiveOwner) = synchronized(lock) {
            hardStopGeneration to (activeTaskId == taskId)
        }
        val request = taskHost.requestConfirmation(
            taskId = taskId,
            stepId = stepId,
            actionId = grant.actionFingerprint,
            title = title,
            actionSummary = summary,
            detail = detail,
            actionType = actionType,
            actionTarget = target,
            actionContent = content,
            actionFingerprint = grant.actionFingerprint,
        ) ?: return false

        val pendingEntry = CuaConfirmationRegistry.Pending(
            action = action,
            grant = grant,
            expectedPackageName = screen.normalizedPackage,
            taskId = taskId,
            stepId = stepId,
            mode = mode,
            goal = goal,
            nextTurnIndex = nextTurnIndex,
            historyTrace = historyTrace,
            resumeEastmoneyReadOnly = resumeEastmoneyReadOnly,
            targetAnchor = when (action) {
                is RilAction.TapNode -> screen.nodeById(action.nodeId)?.toAnchor()
                is RilAction.TypeText -> screen.nodeById(action.nodeId)?.toAnchor()
                is RilAction.TapText ->
                    (TapTextResolver.resolve(screen, action.text) as? TapTextResolution.Unique)?.node?.toAnchor()
                else -> null
            },
        )
        // 并发 P1-1：同锁原子校验代次与活跃归属（lock -> CuaConfirmationRegistry 与 onHardStop 锁序一致）；
        // 若 requestConfirmation 期间已触发急停/息屏/取消或被新任务抢占，绝不回填登记表、pendingConfirmTaskIds 或画高亮。
        // 兼容直接调用 suspendForManualConfirmation 的单测（调用前 activeTaskId 为 null）。
        val accepted = synchronized(lock) {
            if (hardStopGeneration != startGen || (wasActiveOwner && activeTaskId != taskId)) {
                false
            } else {
                CuaConfirmationRegistry.discardForTask(taskId)
                CuaConfirmationRegistry.register(confirmationId = request.id, value = pendingEntry)
                pendingConfirmTaskIds.add(taskId)
                if (preConfirmProgress != null) {
                    visionProgressByTask[taskId] = preConfirmProgress
                }
                true
            }
        }
        if (!accepted) return false
        if (visionLocated && action is RilAction.TapPoint) {
            val stillValid = synchronized(lock) {
                hardStopGeneration == startGen && (!wasActiveOwner || activeTaskId == taskId)
            }
            if (stillValid) {
                // 视觉定位点击挂起确认时在落点画一次 400ms 非触摸高亮（TYPE_ACCESSIBILITY_OVERLAY），便于用户一眼核对。
                screen.normalizedToPixel(action.x, action.y)?.let { (pixelX, pixelY) ->
                    guide.showHighlight(
                        IntBounds(pixelX - 24, pixelY - 24, pixelX + 24, pixelY + 24),
                        "视觉定位 (${action.x},${action.y})",
                    )
                }
            }
        }
        return true
    }

    private fun resolveAppDisplayName(packageName: String): String {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return "当前应用"
        val dynamicName = runCatching {
            packageResolver.installedLaunchableApps()
                .firstOrNull { it.packageName == pkg }
                ?.displayName
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
        if (dynamicName != null) return dynamicName
        return AppLauncherTool.KNOWN_APPS.firstOrNull { it.packageName == pkg }?.displayName ?: pkg
    }

    private enum class EastmoneyFlowKind { READOUT, HANDBACK, DRY_RUN_PREVIEW, PENDING_CONFIRMATION, FAILED }

    private data class EastmoneyFlowResult(val text: String, val kind: EastmoneyFlowKind)

    private suspend fun performEastmoneyReadOnlyFlow(
        taskId: String?,
        explicitLaunchAllowed: Boolean,
    ): EastmoneyFlowResult {
        var captured = screenProvider.captureResult()
            ?: return EastmoneyFlowResult(
                "无障碍服务未连接或采样失败（fail-closed），请先开启小 D 无障碍服务。",
                EastmoneyFlowKind.FAILED,
            )
        _lastSnapshotSummary.value = formatSanitizedSummary(captured)

        if (captured.snapshot.normalizedPackage != EastmoneyReadOnlyAdvisor.TARGET_PACKAGE) {
            if (explicitLaunchAllowed && _mode.value != ExecutionMode.LIVE) {
                // 实操阻断升级：东财显式打开入口在干跑模式下同样 0 次真实启动 App。
                return EastmoneyFlowResult(
                    "干跑预览：当前为干跑模式，不会自动打开或切换到东方财富（0 次真实启动 App）；请手动打开东方财富持仓页，或切换到实操模式后再核对。",
                    EastmoneyFlowKind.DRY_RUN_PREVIEW,
                )
            }
            if (explicitLaunchAllowed) {
                val launch = appLauncher.launch(
                    query = EastmoneyReadOnlyAdvisor.TARGET_PACKAGE,
                    origin = LaunchOrigin.USER_EXPLICIT,
                    confirmed = false,
                )
                when (launch) {
                    is AppLaunchOutcome.Launched -> {
                        screenProvider.awaitWindowStability(quietWindowMs = 450L, maxWaitMs = 2_000L)
                        captured = screenProvider.captureResult()
                            ?: return EastmoneyFlowResult(
                                "已打开东方财富，但当前无法读取无障碍树（fail-closed），已交还你自行查看。",
                                EastmoneyFlowKind.HANDBACK,
                            )
                        _lastSnapshotSummary.value = formatSanitizedSummary(captured)
                    }

                    is AppLaunchOutcome.ConfirmationRequired -> {
                        return EastmoneyFlowResult(
                            "切换到东方财富需要你的手动确认。",
                            EastmoneyFlowKind.HANDBACK,
                        )
                    }

                    is AppLaunchOutcome.Ambiguous -> {
                        return EastmoneyFlowResult(
                            "打开东方财富时出现多个候选应用，请手动打开东方财富持仓页后再试。",
                            EastmoneyFlowKind.HANDBACK,
                        )
                    }

                    is AppLaunchOutcome.Failed -> {
                        return EastmoneyFlowResult(
                            "无法打开东方财富（${launch.reason}），请手动打开东方财富持仓页后再试。",
                            EastmoneyFlowKind.HANDBACK,
                        )
                    }
                }
            } else if (taskId != null) {
                // 非用户直达指令：中途跨 App 切换必须挂 R1 手动确认卡，绝不静默跳 App。
                // P2-E：确认卡模式使用当前真实模式（DRY_RUN 下签发不了 grant，会诚实交还）。
                val currentMode = _mode.value
                val openAction = RilAction.OpenApp(EastmoneyReadOnlyAdvisor.TARGET_PACKAGE, "东方财富")
                val riskContext = RiskContext(
                    screen = captured.snapshot,
                    expectedRevision = captured.snapshot.screenRevision,
                    expectedPackageName = captured.snapshot.normalizedPackage,
                    switchesApp = true,
                    mode = currentMode,
                )
                val assessment = CuaRiskGate.assess(openAction, riskContext)
                if (assessment.requiresManualConfirmation) {
                    val suspended = suspendForManualConfirmation(
                        taskId = taskId,
                        stepId = "cua_open_eastmoney",
                        action = openAction,
                        assessment = assessment,
                        screen = captured.snapshot,
                        mode = currentMode,
                        goal = "",
                        nextTurnIndex = 1,
                        historyTrace = emptyList(),
                        resumeEastmoneyReadOnly = true,
                    )
                    if (suspended || synchronized(lock) { activeTaskId != taskId }) {
                        return EastmoneyFlowResult(PENDING_CONFIRMATION_SENTINEL, EastmoneyFlowKind.PENDING_CONFIRMATION)
                    }
                }
                return EastmoneyFlowResult(
                    "当前前台不是东方财富，且无法发起跨 App 确认，已交还给你手动切换。",
                    EastmoneyFlowKind.HANDBACK,
                )
            } else {
                // F4：快捷核对在干跑模式不自动切 App，给出直白可读提示（不落回「页面跳变」模糊文案）。
                return EastmoneyFlowResult(
                    "当前不在东方财富（干跑模式不自动切换 App）；请手动打开东方财富持仓页后再核对，或切换到实操模式。",
                    EastmoneyFlowKind.HANDBACK,
                )
            }
        }

        val advice = EastmoneyReadOnlyAdvisor.advise(
            snapshot = captured.snapshot,
            expectedRevision = captured.snapshot.screenRevision,
            truncated = captured.truncated,
        )
        return when (advice) {
            is EastmoneyReadOnlyAdvisor.Advice.Readout -> EastmoneyFlowResult(
                "东方财富页面原样读出：" + advice.entries.joinToString("；") { "${it.metric} ${it.rawValue}" },
                EastmoneyFlowKind.READOUT,
            )

            is EastmoneyReadOnlyAdvisor.Advice.HandBack -> EastmoneyFlowResult(
                "已停机交还：${advice.reason.label}。${advice.message}",
                EastmoneyFlowKind.HANDBACK,
            )
        }
    }

    private fun launchTrackedJob(
        taskId: String?,
        expectedGen: Long? = null,
        onStaleGen: (suspend () -> Unit)? = null,
        block: suspend () -> Unit,
    ): Job {
        var previousTaskId: String? = null
        var mySeq: Long = 0L
        var jobToCancel: Job? = null
        val job: Job? = synchronized(lock) {
            // 并发 P0-1：确认续跑/启动前在锁内原子核对硬停代次，防止 check-then-launch 窗口复活已硬停任务。
            if (expectedGen != null && hardStopGeneration != expectedGen) {
                return@synchronized null
            }
            // B4：记录被抢占的旧任务；旧 Job 活跃且绑定真实任务时，新任务启动前必须把它落库取消，
            // 否则旧任务会永远停在无 Job 的 RUNNING_BACKGROUND。
            previousTaskId = if (activeJob?.isActive == true) activeTaskId else null
            val previous = previousTaskId
            if (previous != null && previous != taskId) visionProgressByTask.remove(previous)
            mySeq = ++jobSeq
            activeJobSeq = mySeq
            jobToCancel = activeJob
            activeTaskId = taskId
            _running.value = true
            // 并发 P3-3：LAZY 创建并在锁内登记 activeJob，再于锁外启动，杜绝立即调度器重入覆盖新 Job。
            val newJob = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val preempted = previousTaskId
                    if (preempted != null && preempted != taskId) {
                        // 微补丁 M2：旧任务落库取消不可被新 Job 的取消打断，否则旧任务会停在无 Job 的 RUNNING_BACKGROUND。
                        withContext(NonCancellable) {
                            taskHost.cancelTask(preempted, "已被新的手机操控任务取代", "系统")
                        }
                    }
                    block()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (taskId != null) {
                        taskHost.failTask(taskId, "手机操控执行异常：${t.javaClass.simpleName}")
                    }
                } finally {
                    synchronized(lock) {
                        // B4：只清理属于本次受管 Job 的状态，避免旧 Job 迟到 finally 清掉新 Job 的跟踪与进度缓存。
                        if (activeJobSeq == mySeq) {
                            // 任务未挂确认卡（终态/异常/重观察耗尽）时清理进度缓存；挂确认卡则保留至续跑或取消。
                            if (taskId != null && taskId !in pendingConfirmTaskIds) {
                                visionProgressByTask.remove(taskId)
                            }
                            activeJob = null
                            activeTaskId = null
                            _running.value = false
                        }
                    }
                }
            }
            activeJob = newJob
            newJob
        }
        if (job == null) {
            return if (onStaleGen != null) {
                scope.launch { onStaleGen() }
            } else {
                Job().apply { complete() }
            }
        }
        jobToCancel?.cancel()
        job.start()
        return job
    }

    /**
     * 状态摘要按实际产帧通道诚实标注：
     * - 高速画面流：`· 高速流 540x960（200ms · 遮罩 N 处）`（间隔取实际钳制值）；
     * - 无障碍窗口截屏（含高速流回落窗口）：`· 窗口视觉帧 540x960（遮罩 N 处）`；
     * - 视觉降级为文本脑时由下方分支覆盖为 `· 纯树（视觉降级）`。
     */
    private fun formatVisionFrameSummarySuffix(
        frame: SanitizedVisionFrame,
        visionConfig: CuaVisionConfig,
        sourceChannel: CuaVisionCaptureChannel,
    ): String = when (sourceChannel) {
        CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM ->
            " · 高速流 ${frame.bitmapWidth}x${frame.bitmapHeight}（${visionConfig.normalizedStreamIntervalMs}ms · 遮罩 ${frame.maskedRegionCount} 处）"

        CuaVisionCaptureChannel.ACCESSIBILITY_WINDOW ->
            " · 窗口视觉帧 ${frame.bitmapWidth}x${frame.bitmapHeight}（遮罩 ${frame.maskedRegionCount} 处）"
    }

    /** 并发 P1-3：reobserve 重试前补足 350ms 截屏硬节流冷却，避免首轮重试直接自撞 interval_too_short 退回纯树。 */
    private suspend fun awaitVisionThrottleCooldown(captureStartMs: Long) {
        val elapsed = (System.nanoTime() / 1_000_000L) - captureStartMs
        val remain = (CuaVisionFrameThrottle.MIN_INTERVAL_MS - elapsed).coerceAtLeast(0L)
        if (remain > 0L) delay(remain)
    }

    private fun reobserveExhaustedMessage(attempts: Int): String =
        "页面窗口在视觉截屏复核期间持续变化（已重观察 $attempts 次仍未稳定），已安全停止并交还给你手动处理（执行数 0）。"

    private fun formatSanitizedSummary(result: CompressedScreenResult): String =
        formatSanitizedPlanSummary(AndroidSecureMask.sanitizeScreen(result.snapshot), result.truncated)

    private fun formatSanitizedPlanSummary(
        plan: AndroidSecureMask.MaskPlan,
        truncated: Boolean,
    ): String {
        val screen = plan.maskedScreen
        return buildString {
            append("包名 ").append(screen.normalizedPackage.ifBlank { "未知" })
            append(" · rev ").append(screen.screenRevision.value)
            append(" · 节点 ").append(screen.nodes.size)
            append(" · 截断 ").append(if (truncated) "是" else "否")
            append(" · 敏感 ").append(if (plan.requiresHumanTakeover) "需接管" else "否")
        }
    }

    private data class CardFields(
        val type: ConfirmationActionType,
        val title: String,
        val summary: String,
        val target: String,
        val content: String,
    )

    private fun buildConfirmationCardFields(
        action: RilAction,
        screen: UiScreenSnapshot,
        maskedScreen: UiScreenSnapshot,
        visionLocated: Boolean = false,
    ): CardFields =
        when (action) {
            is RilAction.TapPoint -> {
                val appName = resolveAppDisplayName(screen.normalizedPackage)
                if (visionLocated) {
                    // 交互 P1-2 / P2-1：content 控制在 ≤ 80 字（保证第三方 App 通知栏内联确认按钮不被强制折成看详情），同时消除 3 遍重复文案。
                    CardFields(
                        type = ConfirmationActionType.EXTERNAL_ACTION,
                        title = "视觉定位点击 · 待手动确认",
                        summary = "视觉定位点击 · $appName · (${action.x},${action.y})",
                        target = "$appName · 坐标 (${action.x},${action.y})",
                        content = "视觉定位点击坐标 (${action.x},${action.y})（全屏 0..1000）",
                    )
                } else {
                    CardFields(
                        type = ConfirmationActionType.EXTERNAL_ACTION,
                        title = "坐标点击 · 待手动确认",
                        summary = "点击坐标 (${action.x},${action.y})",
                        target = "$appName · 坐标 (${action.x},${action.y})",
                        content = "在当前页面点击坐标 (${action.x},${action.y})（归一化 0..1000）",
                    )
                }
            }

            is RilAction.OpenApp -> {
                // 优先取动态目录真实桌面名（本地化中文名），再回退静态 KNOWN_APPS 与模型附带 label。
                val dynamicName = runCatching {
                    packageResolver.installedLaunchableApps()
                        .firstOrNull { it.packageName == action.packageName }
                        ?.displayName
                        ?.takeIf { it.isNotBlank() }
                }.getOrNull()
                val appName = dynamicName
                    ?: AppLauncherTool.KNOWN_APPS
                        .firstOrNull { it.packageName == action.packageName }
                        ?.displayName
                    ?: action.label.ifBlank { action.packageName }
                CardFields(
                    type = ConfirmationActionType.OPEN_APP,
                    title = "切换应用 · 待手动确认",
                    summary = "切换到「$appName」继续执行任务",
                    target = "$appName（${action.packageName}）",
                    content = "从当前应用切换到「$appName」（${action.packageName}）",
                )
            }

            is RilAction.TapText -> {
                val resolvedRaw = (TapTextResolver.resolve(screen, action.text) as? TapTextResolution.Unique)?.node
                val maskedNode = resolvedRaw?.let { maskedScreen.nodeById(it.id) }
                val label = maskedNode?.label?.ifBlank { null }
                    ?: maskedScreen.nodes.firstOrNull { it.label.isNotBlank() && it.label == action.text }?.label
                    ?: action.text
                CardFields(
                    type = ConfirmationActionType.EXTERNAL_ACTION,
                    title = "按文本点击 · 待手动确认",
                    summary = "点击文本匹配「$label」的控件",
                    target = "${screen.normalizedPackage.ifBlank { "当前前台应用" }} · 文本目标「$label」",
                    content = "在当前页面点击文本为「$label」的控件（定位原文：$label）",
                )
            }

            is RilAction.Nav -> {
                val destination = when (action.target) {
                    NavTarget.HOME -> "系统桌面（离开当前应用）"
                    NavTarget.BACK -> "返回上一页"
                    NavTarget.RECENTS -> "最近任务列表（离开当前应用）"
                }
                CardFields(
                    type = ConfirmationActionType.EXTERNAL_ACTION,
                    title = "系统导航 · 待手动确认",
                    summary = "执行系统导航：$destination",
                    target = destination,
                    content = "从「${screen.normalizedPackage.ifBlank { "当前应用" }}」执行系统导航：$destination",
                )
            }

            is RilAction.ConfirmSend -> CardFields(
                type = ConfirmationActionType.SEND_MESSAGE,
                title = "发送消息 · 待手动确认",
                summary = "向「${action.target}」发送消息",
                target = action.target,
                content = action.content,
            )

            is RilAction.TapNode -> {
                // P2-C：label 取自脱敏后的节点，避免卡号/PII 经 actionSummary 落库到事件与聊天；
                // 确认红线：目标描述完整展示，禁止 take()/省略号/摘要替代。
                val node = maskedScreen.nodeById(action.nodeId)
                val nodeLabel = node?.label?.ifBlank { "#${action.nodeId}" } ?: "#${action.nodeId}"
                CardFields(
                    type = ConfirmationActionType.EXTERNAL_ACTION,
                    title = "页面外部操作 · 待手动确认",
                    summary = "点击当前页面控件「$nodeLabel」",
                    target = "${screen.normalizedPackage} · 控件 #${action.nodeId}",
                    content = "在当前页面点击「$nodeLabel」（节点 #${action.nodeId}）",
                )
            }

            is RilAction.TypeText -> {
                // B6/P2-C：输入类动作必须由用户知情确认（普通输入框不再 R0 自动写入）；
                // 密码/验证码节点已被 R2 拦下，非敏感文本完整展示正文（确认红线：禁止 take()/省略号/摘要替代），
                // 含控制字符在管线层直接拒绝、不挂盲签卡。
                val node = maskedScreen.nodeById(action.nodeId)
                val nodeLabel = node?.label?.ifBlank { "输入框 #${action.nodeId}" } ?: "输入框 #${action.nodeId}"
                val length = action.text.length
                CardFields(
                    type = ConfirmationActionType.EXTERNAL_ACTION,
                    title = "输入文本 · 待手动确认",
                    summary = "向输入框「$nodeLabel」输入文本（共 $length 字）",
                    target = "${screen.normalizedPackage} · 输入框 #${action.nodeId}",
                    content = "向输入框输入文本（共 $length 字）：${action.text}",
                )
            }

            else -> CardFields(
                type = ConfirmationActionType.EXTERNAL_ACTION,
                title = "手机操控动作 · 待手动确认",
                summary = "执行当前页面动作（需手动确认）",
                target = screen.normalizedPackage.ifBlank { "当前前台应用" },
                content = action.toString(),
            )
        }

    /** 干跑说明用的目标展示名（纯本地目录解析，不触发 startActivity 或前台探针）。 */
    private fun resolveDryRunTargetLabel(query: String): String {
        val resolved = runCatching {
            AppLauncherTool.resolve(query, packageResolver, LaunchOrigin.USER_EXPLICIT)
        }.getOrNull()
        return when (resolved) {
            is LaunchResolution.Ready -> resolved.target.displayName
            is LaunchResolution.ConfirmationRequired -> resolved.target.displayName
            is LaunchResolution.NotInstalled -> resolved.target.displayName
            else -> AppLauncherTool.normalizeQuery(query).ifBlank { query }
        }
    }

    private fun formatAmbiguousAppsMessage(query: String, candidates: List<AppTarget>): String {
        val normalized = AppLauncherTool.normalizeQuery(query).ifBlank { query }
        val lines = candidates.joinToString("\n") { "· ${it.displayName}（${it.packageName}）" }
        return "找到多个与「$normalized」匹配的应用，请明确告诉我打开哪一个（本次未打开任何应用）：\n$lines"
    }

    private fun describeLaunchFailure(outcome: AppLaunchOutcome.Failed, fallbackQuery: String): String {
        val targetName = outcome.target?.displayName ?: AppLauncherTool.normalizeQuery(fallbackQuery).ifBlank { fallbackQuery }
        return when {
            outcome.reason == "app_not_installed" ->
                "未在本机检测到「$targetName」，未猜测替代应用。"
            outcome.reason == "app_unsupported" ->
                "未在本机已安装应用目录中找到「$targetName」，未猜测替代应用。"
            outcome.reason.startsWith("foreground_timeout") ->
                "已尝试拉起「$targetName」，但未能在 8 秒超时窗口内确认其切到前台。请检查无障碍服务是否开启（「空间与工具 → 手机操控」），或在系统设置中允许本应用的『后台弹出界面』权限后重试。"
            else ->
                "无法打开「$targetName」：${outcome.reason}"
        }
    }

    companion object {
        const val DEFAULT_MAX_TURNS = 8
        const val MAX_REOBSERVE_ATTEMPTS = 3
        /** P1-2：手动确认后等待用户从确认页切回目标 App 的默认超时（10 秒，超时安全收口 0 手势不误取消）。 */
        const val DEFAULT_CONFIRM_RETURN_TIMEOUT_MS = 10_000L
        const val DEFAULT_CONFIRM_RETURN_POLL_MS = 200L
        const val DEFAULT_CONFIRM_RETURN_SETTLE_MS = 200L
        private const val PENDING_CONFIRMATION_SENTINEL = "__cua_pending_confirmation__"
    }
}
