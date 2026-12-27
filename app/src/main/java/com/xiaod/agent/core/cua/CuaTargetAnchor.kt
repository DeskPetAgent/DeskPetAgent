package com.xiaod.agent.core.cua

import com.xiaod.agent.core.model.ActionIdentity

/**
 * 手动确认目标的锚点签名（纯 Kotlin，可 JVM 单测）。
 *
 * 背景：无障碍压缩树的节点 `id` 是压缩序号，页面重排/重压缩后会漂移；确认后重采样时不能只按旧 `id`
 * 找节点（会点到别的按钮），也不能只比 `screenRevision`（每次采样必然自增，会 100% 误判 Stale）。
 * 因此签发确认凭证时记录目标节点的锚点（viewId + 文案 + bounds），确认后按锚点在最新快照中重新定位。
 */
data class CuaTargetAnchor(
    val nodeId: Int,
    val viewId: String,
    val text: String,
    val contentDescription: String,
    val bounds: IntBounds,
) {
    override fun toString(): String = "CuaTargetAnchor(nodeId=$nodeId, viewId=$viewId, " +
        "text=${if (text.isEmpty()) "" else "***"}, " +
        "contentDescription=${if (contentDescription.isEmpty()) "" else "***"}, bounds=$bounds)"
}

fun UiNodeItem.toAnchor(): CuaTargetAnchor =
    CuaTargetAnchor(
        nodeId = id,
        viewId = viewId,
        text = text,
        contentDescription = contentDescription,
        bounds = bounds,
    )

/**
 * 锚点是否匹配最新快照中的节点：
 * - viewId 非空时必须一致（防止同文案同位置的其他控件被误认）；
 * - 文案（text 与 contentDescription）必须完全一致；
 * - bounds 允许 ±8px 微移（防 1px 布局抖动误作废），超过容差视为目标已变化。
 */
fun CuaTargetAnchor.matches(n: UiNodeItem): Boolean {
    val idOk = viewId.isBlank() || n.viewId == viewId
    val textOk = n.text == text && n.contentDescription == contentDescription
    fun close(a: Int, b: Int) = kotlin.math.abs(a - b) <= BOUNDS_TOLERANCE_PX
    val boundsOk = close(bounds.left, n.bounds.left) && close(bounds.top, n.bounds.top) &&
        close(bounds.right, n.bounds.right) && close(bounds.bottom, n.bounds.bottom)
    return idOk && textOk && boundsOk
}

/** 在最新快照中按锚点定位目标节点；多个匹配时优先取 bounds 最接近者，找不到返回 null。 */
fun findAnchorMatch(nodes: List<UiNodeItem>, anchor: CuaTargetAnchor): UiNodeItem? {
    val matches = nodes.filter { anchor.matches(it) }
    if (matches.isEmpty()) return null
    return matches.minByOrNull { boundsDistance(anchor.bounds, it.bounds) }
}

private fun boundsDistance(a: IntBounds, b: IntBounds): Int =
    kotlin.math.abs(a.left - b.left) + kotlin.math.abs(a.top - b.top) +
        kotlin.math.abs(a.right - b.right) + kotlin.math.abs(a.bottom - b.bottom)

const val BOUNDS_TOLERANCE_PX = 8

/**
 * F1b + 实操阻断升级（原 S-09 G6）：TapPoint 确认时绑定「落点覆盖节点的签名」：viewId + 脱敏 label + bounds。
 *
 * 返回类型为非空 `String`：当落点处没有任何覆盖节点时，返回「包名 + 节点结构骨架摘要」的**非空上下文指纹**，
 * 从根上消除 `grant.tapPointSignature == latestSig` 出现 `null == null` 误判跨页未变的风险；
 * 骨架摘要只含结构信息（包名、屏幕尺寸、节点 viewId/bounds/可交互标记），不含文本哈希，行情数字跳动不会误作废。
 * 仅存内存比对，不打印不落库。
 */
fun tapPointTargetSignature(
    screen: UiScreenSnapshot,
    maskedScreen: UiScreenSnapshot,
    action: RilAction.TapPoint,
): String {
    val px = screen.normalizedToPixel(action.x, action.y)
        ?: return "invalid_screen|${screen.normalizedPackage}"
    val covered = screen.nodesAt(px.first, px.second)
    if (covered.isNotEmpty()) {
        return covered.joinToString(separator = ";") { n ->
            val label = maskedScreen.nodeById(n.id)?.label.orEmpty()
            "${n.viewId}|$label|${n.bounds.left},${n.bounds.top},${n.bounds.right},${n.bounds.bottom}"
        }
    }
    val structuralDigest = ActionIdentity.sha256Hex(
        buildString {
            append(screen.normalizedPackage).append('|')
            append(screen.screenWidth).append('x').append(screen.screenHeight).append('|')
            maskedScreen.nodes.forEach { n ->
                append(n.viewId).append(',')
                append(n.bounds.left).append(',').append(n.bounds.top).append(',')
                append(n.bounds.right).append(',').append(n.bounds.bottom).append(',')
                append(if (n.clickable) '1' else '0')
                append(if (n.editable) '1' else '0')
                append(';')
            }
        },
    ).take(32)
    return "no_node_at_point|${screen.normalizedPackage}|$structuralDigest"
}
