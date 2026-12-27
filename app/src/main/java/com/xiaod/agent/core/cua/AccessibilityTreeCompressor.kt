package com.xiaod.agent.core.cua

import java.util.Collections
import java.util.IdentityHashMap

/**
 * 采集层提供的原始无障碍节点（纯 Kotlin，不含任何 Android 引用，可 100% JVM 单测）。
 *
 * Android 适配层负责把 `AccessibilityNodeInfo` 安全转换为该结构（防环引用、防超大树 OOM、
 * 不保留过期 `AccessibilityNodeInfo` 引用），压缩器只做纯逻辑。
 *
 * 约定：适配层只应传入「可见」节点；不可见节点在采集层丢弃，不进入压缩器。
 */
data class RawUiNode(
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
    val children: List<RawUiNode> = emptyList(),
)

/** 一次屏幕采样的元数据（物理像素尺寸、前台包名、窗口标题等）。 */
data class RawScreenMeta(
    val packageName: String,
    val windowTitle: String = "",
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
    val isSecureWindow: Boolean = false,
    val keyboardVisible: Boolean = false,
    val keyboardIsPassword: Boolean = false,
    val capturedAtMs: Long = 0L,
)

/**
 * 压缩结果。
 *
 * @param truncated 是否触碰过硬上限（节点数 / 递归深度 / 单节点文本长度）。保守去重造成的丢弃**不**置位。
 * @param droppedNodeCount 本次被丢弃的节点总数（硬上限丢弃 + 保守去重丢弃）。
 * @param maxDepthReached 是否出现过超过 [AccessibilityTreeCompressor.MAX_TREE_DEPTH] 的节点。
 */
data class CompressedScreenResult(
    val snapshot: UiScreenSnapshot,
    val truncated: Boolean,
    val droppedNodeCount: Int,
    val maxDepthReached: Boolean,
)

/**
 * 无障碍树压缩器（纯 Kotlin）。
 *
 * 产出 [UiScreenSnapshot] 的强制字段：
 * - 物理像素 `screenWidth` / `screenHeight`（取不到时置 0，由 `normalizedToPixel` fail-closed）；
 * - 真实前台 `packageName` 与 `windowTitle`；
 * - 进程内严格单调递增的 `screenRevision`（由调用方传入）；
 * - 节点完整采集：text / contentDescription / 去包名前缀的 viewId / className /
 *   clickable / scrollable / editable / enabled / isPassword / bounds（物理屏幕像素）。
 *
 * 纵深防绕过（重中之重）：
 * 对**每一个** `clickable == true` 的节点，无论它自身 text/contentDescription 是否为空、
 * 哪怕自身已有 "¥99.00"、"按钮" 这类良性文字，都递归聚合其可见子树内全部非空 text 与
 * contentDescription，按序去重后写入该节点的 `text`，确保
 * 「外层 LinearLayout(clickable) 内包 TextView("发送")」判 R1、
 * 「内包 TextView("确认支付")」判 R2、
 * 「自身 text="¥99.00" + 子节点 TextView("确认支付")」同样判 R2。
 *
 * 硬上限与截断状态全部显式暴露：节点数、单节点文本长度、递归深度，
 * 命中任一上限即 `truncated = true`，并累计 `droppedNodeCount`。
 */
object AccessibilityTreeCompressor {
    const val MAX_NODES = 200
    const val MAX_NODE_TEXT_CHARS = 160
    const val MAX_TREE_DEPTH = 32

    private const val LABEL_SEPARATOR = " "

    fun compress(
        root: RawUiNode?,
        meta: RawScreenMeta,
        revision: ScreenRevision,
    ): CompressedScreenResult {
        val state = State()
        if (root != null) {
            val visited = Collections.newSetFromMap(IdentityHashMap<RawUiNode, Boolean>())
            walk(root, depth = 1, visited = visited, state = state)
        }
        // B6：节点填充按优先级占用 MAX_NODES 配额——可交互（clickable/scrollable/editable）、
        // 密码节点与风险文案节点优先，纯文本展示叶子其次；选中集合按原 DFS 顺序重编号。
        if (state.nodes.size > MAX_NODES) {
            val total = state.nodes.size
            val indexed = state.nodes.withIndex()
            val prioritized = indexed.filter { state.priority[it.index] } +
                indexed.filterNot { state.priority[it.index] }
            val chosen = prioritized.take(MAX_NODES).sortedBy { it.index }
            val renumbered = chosen.mapIndexed { newIndex, item ->
                val node = item.value
                if (node.id == newIndex + 1) node else node.copy(id = newIndex + 1)
            }
            state.nodes.clear()
            state.nodes.addAll(renumbered)
            state.droppedNodeCount += total - MAX_NODES
            state.truncated = true
        }
        val snapshot = UiScreenSnapshot(
            packageName = meta.packageName,
            screenRevision = revision,
            nodes = state.nodes,
            windowTitle = meta.windowTitle,
            isSecureWindow = meta.isSecureWindow,
            keyboardVisible = meta.keyboardVisible,
            keyboardIsPassword = meta.keyboardIsPassword,
            capturedAtMs = meta.capturedAtMs,
            screenWidth = meta.screenWidth,
            screenHeight = meta.screenHeight,
        )
        return CompressedScreenResult(
            snapshot = snapshot,
            truncated = state.truncated,
            droppedNodeCount = state.droppedNodeCount,
            maxDepthReached = state.maxDepthReached,
        )
    }

    /** 去掉 `<pkg>:id/` 或 `id/` 前缀，只保留 viewId 短名；纯短名原样返回。 */
    fun stripViewIdPrefix(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val idMarker = trimmed.lastIndexOf(":id/")
        if (idMarker >= 0) return trimmed.substring(idMarker + 4)
        val slash = trimmed.lastIndexOf('/')
        if (slash >= 0 && slash < trimmed.length - 1) return trimmed.substring(slash + 1)
        return trimmed
    }

    private class State {
        val nodes = ArrayList<UiNodeItem>()
        val priority = ArrayList<Boolean>()
        var nextId = 1
        var truncated = false
        var droppedNodeCount = 0
        var maxDepthReached = false
        val dedupKeys = HashSet<String>()
    }

    private fun walk(
        node: RawUiNode,
        depth: Int,
        visited: MutableSet<RawUiNode>,
        state: State,
    ) {
        if (!visited.add(node)) {
            // 环引用保护：同一实例只遍历一次，丢弃重复引用但不计入硬上限截断。
            state.droppedNodeCount += 1
            return
        }
        if (depth > MAX_TREE_DEPTH) {
            state.maxDepthReached = true
            state.truncated = true
            state.droppedNodeCount += 1 + countSubtree(node, depth)
            return
        }

        val cappedText = capField(node.text, state)
        val cappedDesc = capField(node.contentDescription, state)
        val strippedViewId = stripViewIdPrefix(node.viewId)

        val isLeaf = node.children.isEmpty()
        // 透明裁剪纯空布局包装容器（如开启 flagIncludeNotImportantViews 引入的无语义 FrameLayout/ViewGroup）：
        // 不占用 MAX_NODES 额度，但仍按 depth+1 遍历其全部子节点，且外层 clickable 容器照常穿透聚合子树风险词。
        val isPureEmptyWrapper = !isLeaf &&
            !node.clickable &&
            !node.scrollable &&
            !node.editable &&
            !node.isPassword &&
            cappedText.isEmpty() &&
            cappedDesc.isEmpty()
        if (isPureEmptyWrapper) {
            node.children.forEach { child -> walk(child, depth + 1, visited, state) }
            return
        }

        if (isLeaf) {
            val key = dedupKey(node, cappedText, cappedDesc, strippedViewId)
            if (!state.dedupKeys.add(key)) {
                // 保守去重：仅当叶子节点除 id 外完全一致时才丢弃，信息零损失。
                state.droppedNodeCount += 1
                return
            }
        }

        val ownText = if (node.clickable) {
            joinAggregatedLabels(cappedText, cappedDesc, aggregateDescendantLabels(node, depth), state)
        } else {
            cappedText
        }

        val id = state.nextId
        state.nextId += 1
        state.nodes.add(
            UiNodeItem(
                id = id,
                text = ownText,
                contentDescription = cappedDesc,
                viewId = strippedViewId,
                className = node.className,
                packageName = node.packageName.ifBlank { "" },
                bounds = node.bounds,
                clickable = node.clickable,
                scrollable = node.scrollable,
                editable = node.editable,
                enabled = node.enabled,
                isPassword = node.isPassword,
                childCount = node.children.size,
            ),
        )
        state.priority.add(
            node.clickable || node.scrollable || node.editable || node.isPassword ||
                isRiskLabel(ownText) || isRiskLabel(cappedDesc),
        )

        node.children.forEach { child -> walk(child, depth + 1, visited, state) }
    }

    /** 统计因上限被整棵丢弃的子树规模（不展开环引用，只按 children 计数并受深度上限保护）。 */
    private fun countSubtree(node: RawUiNode, depth: Int): Int {
        if (depth > MAX_TREE_DEPTH) return 0
        var total = 0
        node.children.forEach { child ->
            total += 1 + countSubtree(child, depth + 1)
        }
        return total
    }

    private fun capField(raw: String, state: State): String {
        if (raw.length <= MAX_NODE_TEXT_CHARS) return raw
        state.truncated = true
        return raw.take(MAX_NODE_TEXT_CHARS)
    }

    /**
     * 递归聚合可见子树内全部非空 text 与 contentDescription（不含自身），按序去重。
     * 受 [MAX_TREE_DEPTH] 保护；已访问实例不重复展开（防环）。
     */
    private fun aggregateDescendantLabels(
        node: RawUiNode,
        depth: Int,
    ): List<String> {
        val out = ArrayList<String>()
        val localVisited = Collections.newSetFromMap(IdentityHashMap<RawUiNode, Boolean>())
        collectLabels(node, depth, localVisited, out)
        return out
    }

    private fun collectLabels(
        node: RawUiNode,
        depth: Int,
        visited: MutableSet<RawUiNode>,
        out: MutableList<String>,
    ) {
        if (depth >= MAX_TREE_DEPTH) return
        node.children.forEach { child ->
            if (!visited.add(child)) return@forEach
            child.text.trim().takeIf { it.isNotEmpty() }?.let { out.add(it) }
            child.contentDescription.trim().takeIf { it.isNotEmpty() }?.let { out.add(it) }
            collectLabels(child, depth + 1, visited, out)
        }
    }

    /**
     * 拼接自身标签与子树聚合标签：按序去重；动作/风险词优先保留，
     * 非风险词在触及 [MAX_NODE_TEXT_CHARS] 时才被舍弃并置 `truncated`。
     */
    private fun joinAggregatedLabels(
        ownText: String,
        ownDesc: String,
        descendantLabels: List<String>,
        state: State,
    ): String {
        val ordered = LinkedHashSet<String>()
        ordered.add(ownText.trim())
        ordered.add(ownDesc.trim())
        descendantLabels.forEach { ordered.add(it) }
        ordered.remove("")

        val riskFirst = ordered.filter { isRiskLabel(it) } + ordered.filterNot { isRiskLabel(it) }
        val builder = StringBuilder()
        riskFirst.forEach { label ->
            val separator = if (builder.isEmpty()) "" else LABEL_SEPARATOR
            val projected = builder.length + separator.length + label.length
            if (projected > MAX_NODE_TEXT_CHARS) {
                if (isRiskLabel(label)) {
                    // 风险/动作词绝不丢弃：宁可超上限也要保留，宁可误报不可漏报。
                    builder.append(separator).append(label)
                } else {
                    state.truncated = true
                }
            } else {
                builder.append(separator).append(label)
            }
        }
        return builder.toString()
    }

    private fun isRiskLabel(label: String): Boolean =
        AndroidSecureMask.isPaymentActionLabel(label) ||
            AndroidSecureMask.isExternalWriteLabel(label) ||
            AndroidSecureMask.isSensitiveText(label)

    private fun dedupKey(
        node: RawUiNode,
        text: String,
        desc: String,
        viewId: String,
    ): String = buildString {
        append(node.bounds.left).append(',').append(node.bounds.top).append(',')
        append(node.bounds.right).append(',').append(node.bounds.bottom).append('|')
        append(node.className).append('|').append(viewId).append('|')
        append(text).append('|').append(desc).append('|')
        append(node.clickable).append(node.scrollable).append(node.editable)
        append(node.enabled).append(node.isPassword).append('|')
        append(node.packageName)
    }
}

/**
 * 采集层 fail-closed 判定（纯函数，便于 JVM 单测）：
 * 无障碍树读取异常（raw 缺失）或节点为空且包名为空时，绝不允许把空树快照外发给模型。
 */
object CuaScreenSanity {
    fun isUsableForModel(rawPresent: Boolean, nodeCount: Int, packageName: String): Boolean {
        if (!rawPresent) return false
        if (nodeCount <= 0 && packageName.isBlank()) return false
        return true
    }
}
