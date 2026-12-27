package com.xiaod.agent.core.cua

/**
 * 视觉帧外发闸门（纯决策部分，可 JVM 单测）。
 *
 * 双闸门（默认 fail-closed）：
 * 1. 必须同时满足 `frameAvailable == true`、`frameAllBlack == false`、`flagSecureConfirmed == true`
 *    （未确认非 FLAG_SECURE 一律拒绝外发截图，不受纯无障碍文本观察影响）；
 * 2. 先判 [AndroidSecureMask.canSendToModel]；为 false 直接 [EgressDecision.Reject] 并丢弃帧；
 *
 * **绝不**把 [AndroidSecureMask.renderForModel] 产出的全黑图发给模型：
 * 决策为 Reject 时，Android 侧不得再调用 renderForModel / maskBitmap。
 */
object CuaVisionEgressGate {
    sealed interface EgressDecision {
        data object Allow : EgressDecision
        data class Reject(val reason: String) : EgressDecision
    }

    /**
     * @param frameAvailable 本次是否真的取到了帧；取帧异常时为 false。
     * @param frameAllBlack 采集层全黑采样判定结果。
     * @param flagSecureConfirmed 截图采集层是否已确认当前窗口非 FLAG_SECURE；未确认默认 false（fail-closed）。
     */
    fun decide(
        plan: AndroidSecureMask.MaskPlan,
        transform: AndroidSecureMask.ScreenToBitmapTransform,
        frameAvailable: Boolean,
        frameAllBlack: Boolean,
        flagSecureConfirmed: Boolean = false,
    ): EgressDecision {
        if (!frameAvailable) return EgressDecision.Reject("frame_unavailable")
        if (frameAllBlack) return EgressDecision.Reject("black_frame")
        if (!flagSecureConfirmed) return EgressDecision.Reject("flag_secure_unconfirmed")
        if (!transform.valid) return EgressDecision.Reject("transform_invalid")
        if (plan.maskedScreen.isSecureWindow) return EgressDecision.Reject("secure_window")
        if (!plan.captureAllowed) return EgressDecision.Reject("capture_not_allowed")
        if (plan.blackoutRequired) return EgressDecision.Reject("blackout_required")
        if (!AndroidSecureMask.canSendToModel(plan, transform)) {
            return EgressDecision.Reject("can_send_to_model_false")
        }
        // P0-2：存在任一敏感节点未生成有效黑块覆盖时，整张图 fail-closed 拒发，绝不返回 Allow。
        val coverageReject = AndroidSecureMask.uncoveredMaskCoverageReason(plan, transform)
        if (coverageReject != null) {
            return EgressDecision.Reject(coverageReject)
        }
        return EgressDecision.Allow
    }
}

/**
 * 截图采集层 fail-closed 判定：任何不确定性都按敏感界面处理。
 *
 * 仅用于视觉/截屏管线（MediaProjection / takeScreenshot）；
 * 纯无障碍树文本观察不产出图像，敏感屏判定仍由 [AndroidSecureMask.detectSensitiveScreen] 负责。
 */
object CuaCaptureFailClosed {
    fun resolveIsSecureWindow(
        blackFrame: Boolean,
        captureFailed: Boolean,
        flagSecureConfirmed: Boolean,
        flagSecure: Boolean,
    ): Boolean = blackFrame || captureFailed || !flagSecureConfirmed || flagSecure
}
