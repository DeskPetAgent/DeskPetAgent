package com.xiaod.agent.core.voice

/** 开始待命采集前的统一门卫判定结果（纯 Kotlin，无 Android 依赖）。 */
enum class VoiceCaptureBlock {
    NONE,
    SERVICE_INACTIVE,
    LOCKED,
    NOT_INTERACTIVE,
    NO_MIC_PERMISSION,
}

fun evaluateCaptureGate(
    serviceActive: Boolean,
    isKeyguardLocked: Boolean,
    isInteractive: Boolean,
    hasMicPermission: Boolean,
): VoiceCaptureBlock = when {
    !serviceActive -> VoiceCaptureBlock.SERVICE_INACTIVE
    isKeyguardLocked -> VoiceCaptureBlock.LOCKED
    !isInteractive -> VoiceCaptureBlock.NOT_INTERACTIVE
    !hasMicPermission -> VoiceCaptureBlock.NO_MIC_PERMISSION
    else -> VoiceCaptureBlock.NONE
}

fun canBeginStandbyCapture(
    serviceActive: Boolean,
    isKeyguardLocked: Boolean,
    isInteractive: Boolean,
    hasMicPermission: Boolean,
): Boolean = evaluateCaptureGate(serviceActive, isKeyguardLocked, isInteractive, hasMicPermission) ==
    VoiceCaptureBlock.NONE
