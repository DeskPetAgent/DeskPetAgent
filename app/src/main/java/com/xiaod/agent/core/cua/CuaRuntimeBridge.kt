package com.xiaod.agent.core.cua

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 高速画面流动作后稳定等待钩子：返回 true 表示已确认动作后静默窗达标，false 表示需回落无障碍窗口稳定等待
 * （超时未确认静默或流暂无帧基线 meta==null 均返回 false，不虚报已稳定）。
 */
fun interface StreamPostActionStabilityHook {
    suspend fun awaitPostActionStability(quietWindowMs: Long, maxWaitMs: Long): Boolean
}

/**
 * 进程级 CUA 桥接：把 [CuaScreenProvider] / [CuaActionDriver] / [CuaGuideRenderer]
 * 转发到当前存活的无障碍服务实例。
 *
 * 服务未连接时一律 fail-closed：采样返回 null、动作返回结构化失败、高亮直接丢弃，
 * 绝不假装成功，也绝不保留过期引用。
 */
class CuaRuntimeBridge(
    private val postActionStabilityHook: StreamPostActionStabilityHook? = null,
) : CuaScreenProvider, CuaActionDriver, CuaGuideRenderer, CuaVisionFrameProvider {

    private fun service(): XiaoDAccessibilityService? = XiaoDAccessibilityService.current()

    override suspend fun captureLatest(): UiScreenSnapshot? = service()?.capture()

    override suspend fun captureResult(): CompressedScreenResult? = service()?.captureCompressedResult()

    override suspend fun captureSanitizedFrame(
        plan: AndroidSecureMask.MaskPlan,
        expectedPackageName: String,
    ): VisionCaptureResult = service()?.captureSanitizedFrame(plan, expectedPackageName)
        ?: VisionCaptureResult.Unavailable("accessibility_service_unavailable")

    override suspend fun awaitWindowStability(quietWindowMs: Long, maxWaitMs: Long) {
        val hook = postActionStabilityHook
        // 仅接管默认动作后稳定等待（350ms / 1400ms）；冷启动拉起（450ms / 2000ms）与重观察（250ms / 600ms）保持原路径。
        val isDefaultPostActionWait = quietWindowMs == DEFAULT_POST_ACTION_QUIET_MS &&
            maxWaitMs == DEFAULT_POST_ACTION_MAX_WAIT_MS
        if (isDefaultPostActionWait && hook != null) {
            val settledByStream = hook.awaitPostActionStability(quietWindowMs, maxWaitMs)
            // P1-3：钩子可能非挂起立即返回（如静态页），返回后必须立即 ensureActive，确保急停 job.cancel() 立即生效。
            currentCoroutineContext().ensureActive()
            if (settledByStream) return
        }
        currentCoroutineContext().ensureActive()
        service()?.awaitWindowStability(quietWindowMs, maxWaitMs)
    }

    override suspend fun click(node: UiNodeItem): CuaDriverResult =
        service()?.click(node) ?: CuaDriverResult.Failed("accessibility_service_unavailable")

    override suspend fun tapPoint(x: Int, y: Int): CuaDriverResult =
        service()?.tapPoint(x, y) ?: CuaDriverResult.Failed("accessibility_service_unavailable")

    override suspend fun scroll(direction: ScrollDirection, amount: Float): CuaDriverResult =
        service()?.scroll(direction, amount) ?: CuaDriverResult.Failed("accessibility_service_unavailable")

    override suspend fun back(): CuaDriverResult =
        service()?.back() ?: CuaDriverResult.Failed("accessibility_service_unavailable")

    override suspend fun typeText(node: UiNodeItem, text: String): CuaDriverResult =
        service()?.typeText(node, text) ?: CuaDriverResult.Failed("accessibility_service_unavailable")

    override suspend fun tapText(node: UiNodeItem): CuaDriverResult =
        service()?.tapText(node) ?: CuaDriverResult.Failed("accessibility_service_unavailable")

    override suspend fun nav(target: NavTarget): CuaDriverResult =
        service()?.nav(target) ?: CuaDriverResult.Failed("accessibility_service_unavailable")

    override fun showHighlight(bounds: IntBounds, label: String) {
        service()?.guideRenderer()?.showHighlight(bounds, label)
    }

    override fun clearImmediately() {
        service()?.guideRenderer()?.clearImmediately()
    }

    private companion object {
        const val DEFAULT_POST_ACTION_QUIET_MS = 350L
        const val DEFAULT_POST_ACTION_MAX_WAIT_MS = 1_400L
    }
}
