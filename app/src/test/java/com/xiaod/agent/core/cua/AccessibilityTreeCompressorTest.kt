package com.xiaod.agent.core.cua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §3.2 树压缩器 + TapNode 区域级纵深防绕过。
 *
 * 单测直接驱动生产类 [AccessibilityTreeCompressor] 与 [CuaRiskGate]，不自建假逻辑自证。
 */
class AccessibilityTreeCompressorTest {

    private val meta = RawScreenMeta(
        packageName = "com.demo.shop",
        windowTitle = "demo",
        screenWidth = 1080,
        screenHeight = 2400,
    )
    private val revision = ScreenRevision(7L)

    private fun compress(root: RawUiNode?): CompressedScreenResult =
        AccessibilityTreeCompressor.compress(root, meta, revision)

    private fun assessTap(screen: UiScreenSnapshot, nodeId: Int): RiskAssessment {
        val context = RiskContext(
            screen = screen,
            expectedRevision = screen.screenRevision,
            expectedPackageName = screen.normalizedPackage,
            targetNode = null,
            switchesApp = false,
            mode = ExecutionMode.LIVE,
        )
        return CuaRiskGate.assess(RilAction.TapNode(nodeId), context)
    }

    private fun leaf(
        text: String = "",
        desc: String = "",
        viewId: String = "",
        bounds: IntBounds = IntBounds(0, 0, 100, 100),
        className: String = "android.widget.TextView",
    ) = RawUiNode(
        text = text,
        contentDescription = desc,
        viewId = viewId,
        className = className,
        packageName = "com.demo.shop",
        bounds = bounds,
    )

    private fun container(
        text: String = "",
        bounds: IntBounds = IntBounds(0, 0, 1000, 200),
        children: List<RawUiNode>,
    ) = RawUiNode(
        text = text,
        className = "android.widget.LinearLayout",
        packageName = "com.demo.shop",
        bounds = bounds,
        clickable = true,
        children = children,
    )

    @Test
    fun `empty clickable container wrapping send label is classified r1`() {
        val root = container(children = listOf(leaf(text = "发送")))
        val result = compress(root)
        val containerNode = result.snapshot.nodes.first { it.clickable }
        assertTrue("聚合后应包含子标签", containerNode.text.contains("发送"))
        val assessment = assessTap(result.snapshot, containerNode.id)
        assertEquals(ActionRisk.R1, assessment.risk)
    }

    @Test
    fun `empty clickable container wrapping confirm payment label is classified r2`() {
        val root = container(children = listOf(leaf(text = "确认支付")))
        val result = compress(root)
        val containerNode = result.snapshot.nodes.first { it.clickable }
        assertTrue(containerNode.text.contains("确认支付"))
        val assessment = assessTap(result.snapshot, containerNode.id)
        assertEquals(ActionRisk.R2, assessment.risk)
        assertTrue(assessment.requiresHumanTakeover)
    }

    @Test
    fun `benign self label with off center payment child still hits r2 and sibling is not affected`() {
        // 宽容器：自身文案良性「¥99.00」，支付子标签偏心放在右侧，中心点落不到它。
        val paymentChild = leaf(text = "确认支付", bounds = IntBounds(800, 50, 980, 150))
        val sibling = leaf(text = "查看详情", bounds = IntBounds(1100, 0, 1300, 200))
        val root = container(
            text = "¥99.00",
            bounds = IntBounds(0, 0, 1000, 200),
            children = listOf(paymentChild, sibling),
        )
        val result = compress(root)

        val containerNode = result.snapshot.nodes.first { it.clickable }
        val siblingNode = result.snapshot.nodes.first { it.text == "查看详情" }

        // ① 聚合命中：容器自身 text 已含偏心子标签
        assertTrue(containerNode.text.contains("确认支付"))
        assertEquals(ActionRisk.R2, assessTap(result.snapshot, containerNode.id).risk)

        // ② 区域级命中：即使聚合被绕过（仅保留良性自身文案），几何包含仍把偏心子标签纳入候选
        val rawSnapshot = UiScreenSnapshot(
            packageName = "com.demo.shop",
            screenRevision = revision,
            nodes = listOf(
                UiNodeItem(id = 1, text = "¥99.00", clickable = true, bounds = IntBounds(0, 0, 1000, 200)),
                UiNodeItem(id = 2, text = "确认支付", bounds = IntBounds(800, 50, 980, 150)),
                UiNodeItem(id = 3, text = "查看详情", bounds = IntBounds(1100, 0, 1300, 200)),
            ),
            screenWidth = 1080,
            screenHeight = 2400,
        )
        assertEquals(ActionRisk.R2, assessTap(rawSnapshot, 1).risk)

        // ③ 相邻不重叠的兄弟按钮不被误伤
        assertEquals(ActionRisk.R0, assessTap(rawSnapshot, 3).risk)
        assertEquals(ActionRisk.R0, assessTap(result.snapshot, siblingNode.id).risk)
    }

    @Test
    fun `view id package prefix is stripped`() {
        assertEquals("btn_send", AccessibilityTreeCompressor.stripViewIdPrefix("com.tencent.mm:id/btn_send"))
        assertEquals("btn_send", AccessibilityTreeCompressor.stripViewIdPrefix("id/btn_send"))
        assertEquals("btn_send", AccessibilityTreeCompressor.stripViewIdPrefix("btn_send"))
        assertEquals("", AccessibilityTreeCompressor.stripViewIdPrefix("   "))

        val root = container(children = listOf(leaf(text = "发送", viewId = "com.tencent.mm:id/btn_send")))
        val result = compress(root)
        assertTrue(result.snapshot.nodes.any { it.viewId == "btn_send" })
    }

    @Test
    fun `conservative dedup keeps high risk labels`() {
        // 同坐标但文案不同 → 都保留，高风险词不丢
        val a = leaf(text = "", bounds = IntBounds(0, 0, 100, 100))
        val b = leaf(text = "确认支付", bounds = IntBounds(0, 0, 100, 100))
        val result = compress(container(children = listOf(a, b)))
        assertTrue(result.snapshot.nodes.any { it.text == "确认支付" })
        assertEquals(0, result.droppedNodeCount)

        // 完全一致的重复叶子 → 只丢一个，且高风险词仍在
        val dup1 = leaf(text = "确认支付", bounds = IntBounds(0, 0, 100, 100))
        val dup2 = leaf(text = "确认支付", bounds = IntBounds(0, 0, 100, 100))
        val dupResult = compress(container(children = listOf(dup1, dup2)))
        assertEquals(1, dupResult.droppedNodeCount)
        assertFalse(dupResult.truncated)
        assertTrue(dupResult.snapshot.nodes.any { it.text == "确认支付" })
    }

    @Test
    fun `node count limit sets truncated and drops nodes`() {
        val children = (0 until AccessibilityTreeCompressor.MAX_NODES + 20).map { index ->
            leaf(text = "节点$index", bounds = IntBounds(0, index * 10, 100, index * 10 + 8))
        }
        val result = compress(container(children = children))
        assertTrue(result.truncated)
        assertTrue(result.droppedNodeCount > 0)
        assertTrue(result.snapshot.nodes.size <= AccessibilityTreeCompressor.MAX_NODES)
    }

    @Test
    fun `depth limit sets max depth reached and truncated`() {
        var node = leaf(text = "最深层")
        repeat(AccessibilityTreeCompressor.MAX_TREE_DEPTH + 6) {
            node = RawUiNode(
                className = "android.widget.FrameLayout",
                packageName = "com.demo.shop",
                bounds = IntBounds(0, 0, 100, 100),
                children = listOf(node),
            )
        }
        val result = compress(node)
        assertTrue(result.maxDepthReached)
        assertTrue(result.truncated)
        assertTrue(result.droppedNodeCount > 0)
    }

    @Test
    fun `over long text is capped and marks truncated`() {
        val longText = "字".repeat(AccessibilityTreeCompressor.MAX_NODE_TEXT_CHARS + 40)
        val result = compress(container(children = listOf(leaf(text = longText))))
        assertTrue(result.truncated)
        val textNode = result.snapshot.nodes.first { it.className == "android.widget.TextView" }
        assertEquals(AccessibilityTreeCompressor.MAX_NODE_TEXT_CHARS, textNode.text.length)
    }

    @Test
    fun `risk words survive length cap while benign words are dropped`() {
        // 自身文案超长良性 + 子树含风险词：风险词必须保留
        val benign = "说明".repeat(AccessibilityTreeCompressor.MAX_NODE_TEXT_CHARS)
        val result = compress(
            container(
                text = benign,
                children = listOf(leaf(text = "确认支付", bounds = IntBounds(10, 10, 200, 60))),
            ),
        )
        val containerNode = result.snapshot.nodes.first { it.clickable }
        assertTrue("风险词不得被长度上限丢弃", containerNode.text.contains("确认支付"))
    }

    @Test
    fun `null root yields empty snapshot without crash`() {
        val result = compress(null)
        assertTrue(result.snapshot.nodes.isEmpty())
        assertFalse(result.truncated)
        assertEquals(0, result.droppedNodeCount)
    }

    @Test
    fun `screen metadata is carried into snapshot`() {
        val result = compress(container(children = listOf(leaf(text = "查看"))))
        assertEquals("com.demo.shop", result.snapshot.normalizedPackage)
        assertEquals(1080, result.snapshot.screenWidth)
        assertEquals(2400, result.snapshot.screenHeight)
        assertEquals(revision, result.snapshot.screenRevision)
    }

    @Test
    fun `pure empty layout wrappers are pruned without losing nested risk aggregation`() {
        // 模拟开启 flagIncludeNotImportantViews 后出现大量空布局壳包着「确认支付」子标签
        val wrappers = (0 until 12).fold(leaf(text = "确认支付", bounds = IntBounds(50, 50, 300, 120))) { inner, _ ->
            RawUiNode(
                className = "android.widget.FrameLayout",
                packageName = "com.demo.shop",
                bounds = IntBounds(0, 0, 1000, 200),
                children = listOf(inner),
            )
        }
        val root = container(children = listOf(wrappers))
        val result = compress(root)
        assertFalse("空布局壳裁剪后不应触发截断", result.truncated)
        assertEquals("只保留 clickable 容器与真实文本子节点，过滤全部 12 层空壳", 2, result.snapshot.nodes.size)
        val clickableContainer = result.snapshot.nodes.first { it.clickable }
        assertTrue(clickableContainer.text.contains("确认支付"))
        assertEquals(ActionRisk.R2, assessTap(result.snapshot, clickableContainer.id).risk)
    }

    @Test
    fun `interactive and risk nodes take priority when node quota is exceeded`() {
        // B6：纯文本展示叶子先占满 DFS 顺序，可交互/风险节点排在后面也必须保住 MAX_NODES 配额。
        val plain = (0 until AccessibilityTreeCompressor.MAX_NODES + 10).map { index ->
            leaf(text = "普通文本$index", bounds = IntBounds(0, index * 10, 100, index * 10 + 8))
        }
        val interactive = (0 until 5).map { index ->
            RawUiNode(
                text = if (index == 0) "发送" else "按钮$index",
                className = "android.widget.Button",
                packageName = "com.demo.shop",
                bounds = IntBounds(200, index * 40, 400, index * 40 + 30),
                clickable = true,
            )
        }
        val root = RawUiNode(
            className = "android.widget.FrameLayout",
            packageName = "com.demo.shop",
            bounds = IntBounds(0, 0, 1080, 2400),
            children = plain + interactive,
        )
        val result = compress(root)
        assertTrue(result.truncated)
        assertEquals(AccessibilityTreeCompressor.MAX_NODES, result.snapshot.nodes.size)
        val clickableNodes = result.snapshot.nodes.filter { it.clickable }
        assertEquals("纯文本占满额度后，可交互与风险节点仍必须保留", 5, clickableNodes.size)
        assertTrue(clickableNodes.any { it.text.contains("发送") })
        // 选中集合按原 DFS 顺序重编号，id 连续递增。
        assertEquals((1..result.snapshot.nodes.size).toList(), result.snapshot.nodes.map { it.id })
    }

    @Test
    fun `screen sanity rejects missing raw tree and empty anonymous snapshot`() {
        assertFalse(CuaScreenSanity.isUsableForModel(rawPresent = false, nodeCount = 0, packageName = ""))
        assertFalse(CuaScreenSanity.isUsableForModel(rawPresent = true, nodeCount = 0, packageName = "  "))
        assertTrue(CuaScreenSanity.isUsableForModel(rawPresent = true, nodeCount = 0, packageName = "com.demo.shop"))
        assertTrue(CuaScreenSanity.isUsableForModel(rawPresent = true, nodeCount = 1, packageName = ""))
    }
}
