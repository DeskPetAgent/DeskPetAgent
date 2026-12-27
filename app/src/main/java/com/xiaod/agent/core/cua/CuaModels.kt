package com.xiaod.agent.core.cua

/**
 * 方向三 CUA 纯 Kotlin 内核模型。
 *
 * 本文件刻意不依赖任何 Android 类，所有模型都可在 JVM 单测中直接构造与断言；
 * 无障碍服务、截屏与浮层等 Android 适配留在后续 Step 3.2/3.3 的薄封装中。
 * 所有模型 `toString` 均隐藏正文/标题原文，避免误打印未脱敏快照时泄露隐私。
 */

/** 屏幕坐标矩形（像素）。 */
data class IntBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val isEmpty: Boolean get() = width <= 0 || height <= 0
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2

    fun contains(x: Int, y: Int): Boolean =
        !isEmpty && x in left until right && y in top until bottom

    /** 裁剪到给定画布尺寸；完全落在画布外时返回 null。 */
    fun clampTo(maxWidth: Int, maxHeight: Int): IntBounds? {
        if (maxWidth <= 0 || maxHeight <= 0) return null
        val l = left.coerceIn(0, maxWidth)
        val t = top.coerceIn(0, maxHeight)
        val r = right.coerceIn(0, maxWidth)
        val b = bottom.coerceIn(0, maxHeight)
        if (r <= l || b <= t) return null
        return IntBounds(l, t, r, b)
    }

    companion object {
        fun union(items: Iterable<IntBounds>): IntBounds? {
            val nonEmpty = items.filter { !it.isEmpty }
            if (nonEmpty.isEmpty()) return null
            return IntBounds(
                left = nonEmpty.minOf { it.left },
                top = nonEmpty.minOf { it.top },
                right = nonEmpty.maxOf { it.right },
                bottom = nonEmpty.maxOf { it.bottom },
            )
        }
    }
}

/** 屏幕版本号：每次无障碍树重新采样递增；动作必须绑定采样时的版本，过期即拦截。 */
@JvmInline
value class ScreenRevision(val value: Long) : Comparable<ScreenRevision> {
    init {
        require(value >= 0L) { "screenRevision must be non-negative" }
    }

    fun next(): ScreenRevision {
        check(value < Long.MAX_VALUE) { "screen_revision_overflow" }
        return ScreenRevision(value + 1L)
    }

    override fun compareTo(other: ScreenRevision): Int = value.compareTo(other.value)

    override fun toString(): String = "ScreenRevision($value)"
}

/** 压缩后的无障碍编号节点；`toString` 不输出 text / contentDescription 原文。 */
data class UiNodeItem(
    val id: Int,
    val text: String = "",
    val contentDescription: String = "",
    val viewId: String = "",
    val className: String = "",
    val packageName: String = "",
    val bounds: IntBounds = IntBounds(0, 0, 0, 0),
    val clickable: Boolean = false,
    val scrollable: Boolean = false,
    val editable: Boolean = false,
    val enabled: Boolean = true,
    val isPassword: Boolean = false,
    val childCount: Int = 0,
) {
    init {
        require(id > 0) { "node id must be positive" }
    }

    val label: String get() = text.ifBlank { contentDescription }

    val interactive: Boolean
        get() = enabled && (clickable || scrollable || editable)

    override fun toString(): String = "UiNodeItem(id=$id, text=${if (text.isEmpty()) "" else "***"}, " +
        "contentDescription=${if (contentDescription.isEmpty()) "" else "***"}, viewId=$viewId, " +
        "className=$className, packageName=$packageName, bounds=$bounds, clickable=$clickable, " +
        "scrollable=$scrollable, editable=$editable, enabled=$enabled, isPassword=$isPassword)"
}

/**
 * 一次屏幕采样快照。
 *
 * @param screenWidth / screenHeight 物理屏幕像素尺寸；`tap@` 归一化坐标 0..1000 必须靠它换算为像素
 *   才能命中 `bounds`。未知（<=0）时坐标点击在风险门内 fail-closed。
 * @param isSecureWindow 外部采集层提供的 FLAG_SECURE / 黑帧 / 截屏异常证据。Android 无障碍公开 API
 *   读不到其他 App 的 FLAG_SECURE 位，不能默认当作「已确认非敏感」；Step 3.2 采集层遇到黑帧、
 *   取帧异常或无法确认时必须置 true（或直接走 `AndroidSecureMask.blackoutBitmap` fail-closed）。
 */
data class UiScreenSnapshot(
    val packageName: String,
    val screenRevision: ScreenRevision,
    val nodes: List<UiNodeItem> = emptyList(),
    val windowTitle: String = "",
    val isSecureWindow: Boolean = false,
    val keyboardVisible: Boolean = false,
    val keyboardIsPassword: Boolean = false,
    val capturedAtMs: Long = 0L,
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
) {
    val normalizedPackage: String get() = packageName.trim()

    fun nodeById(id: Int): UiNodeItem? = nodes.firstOrNull { it.id == id }

    fun nodeAt(x: Int, y: Int): UiNodeItem? =
        nodes.firstOrNull { it.bounds.contains(x, y) && it.interactive }
            ?: nodes.firstOrNull { it.bounds.contains(x, y) }

    /**
     * 像素点下所有覆盖节点（包含 clickable=false 的文字/desc 标签，例如可点击父容器内的普通
     * TextView「发送」「支付」），供风险门禁对全部候选取最高风险，避免父容器或非交互标签漏判。
     */
    fun nodesAt(x: Int, y: Int): List<UiNodeItem> = nodes.filter { it.bounds.contains(x, y) }

    /** 把 0..1000 归一化坐标换算为屏幕像素；屏幕尺寸未知时返回 null（fail-closed）。 */
    fun normalizedToPixel(x: Int, y: Int): Pair<Int, Int>? {
        if (screenWidth <= 0 || screenHeight <= 0) return null
        val px = ((x.toLong() * screenWidth) / 1000L).toInt().coerceIn(0, screenWidth - 1)
        val py = ((y.toLong() * screenHeight) / 1000L).toInt().coerceIn(0, screenHeight - 1)
        return px to py
    }

    fun interactiveNodes(): List<UiNodeItem> = nodes.filter { it.interactive }

    override fun toString(): String = "UiScreenSnapshot(packageName=$packageName, screenRevision=$screenRevision, " +
        "windowTitle=${if (windowTitle.isEmpty()) "" else "***"}, nodes=$nodes, " +
        "isSecureWindow=$isSecureWindow, keyboardVisible=$keyboardVisible, " +
        "keyboardIsPassword=$keyboardIsPassword, screenWidth=$screenWidth, screenHeight=$screenHeight)"
}

/** 安全分级：R0 只读/页内导航；R1 外部写入/跨 App 切换；R2 付款/密码/敏感界面。 */
enum class ActionRisk(val label: String) {
    R0("只读 / 页内导航"),
    R1("外部写入 / 跨 App 切换"),
    R2("付款 / 密码 / 敏感界面"),
}

/** 干跑只展示计划动作，不执行真实手势；实操才允许 R0 自动执行。 */
enum class ExecutionMode(val label: String) {
    DRY_RUN("干跑预览"),
    LIVE("实操"),
}

enum class ScrollDirection(val wire: String) {
    UP("up"),
    DOWN("down"),
    LEFT("left"),
    RIGHT("right"),
    ;

    companion object {
        fun fromWire(raw: String): ScrollDirection? =
            entries.firstOrNull { it.wire == raw.trim().lowercase() }
    }
}

/** 全局系统导航目标：BACK 页内返回，HOME/RECENTS 离开当前应用进入系统桌面/最近任务。 */
enum class NavTarget(val wire: String) {
    HOME("home"),
    BACK("back"),
    RECENTS("recents"),
    ;

    companion object {
        fun fromWire(raw: String): NavTarget? =
            entries.firstOrNull { it.wire == raw.trim().lowercase() }
    }
}

/** FlashCUA 风格紧凑动作流（单步 4~8 tokens 的行协议）。 */
sealed interface RilAction {
    data class TapNode(val nodeId: Int) : RilAction

    /** 按当前无障碍快照中可见文本定位唯一点击目标；`toString` 隐藏原文避免日志泄露。 */
    data class TapText(val text: String) : RilAction {
        override fun toString(): String = "TapText(text=***)"
    }

    /** 系统全局导航（无障碍 performGlobalAction，零额外权限）。 */
    data class Nav(val target: NavTarget) : RilAction

    /** 归一化坐标 0..1000（与屏幕像素分辨率无关）。 */
    data class TapPoint(val x: Int, val y: Int) : RilAction

    data class Scroll(val direction: ScrollDirection, val amount: Float) : RilAction

    data object Back : RilAction

    data class TypeText(val nodeId: Int, val text: String) : RilAction {
        override fun toString(): String = "TypeText(nodeId=$nodeId, text=***)"
    }

    data class Read(val text: String) : RilAction {
        override fun toString(): String = "Read(text=***)"
    }

    /** 发消息等外部写入：永远只走 R1 手动确认，语音不可确认。 */
    data class ConfirmSend(val target: String, val content: String) : RilAction {
        override fun toString(): String = "ConfirmSend(target=***, content=***)"
    }

    /** 付款页 / 密码 / 生物识别等 R2 场景：立即交还真人，不截屏、不点击。 */
    data class Handoff(val reason: String) : RilAction

    /** 跨 App 切换：任务中途必须经手动确认（R1）。 */
    data class OpenApp(val packageName: String, val label: String = "") : RilAction
}
