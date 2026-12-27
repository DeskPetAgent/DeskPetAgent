package com.xiaod.agent.core.voice

/**
 * 前台服务实例代次门卫（纯 Kotlin，无 Android 依赖）。
 *
 * 快关快开时旧实例的 onDestroy 可能晚于新实例的 onStartCommand 到达；
 * 只有与当前 active token 匹配的 stopped 回调才被接受，避免旧实例迟到销毁覆盖新实例状态。
 */
class ServiceGenerationGate<T : Any> {
    private var active: T? = null

    /** 新实例进入前台/启动；同一 token 重复调用返回 false（幂等，不重复初始化）。 */
    @Synchronized
    fun onStarted(token: T): Boolean {
        if (active == token) return false
        active = token
        return true
    }

    /** 仅当前 active token 的停止回调被接受；旧实例迟到回调返回 false 且不改变 active。 */
    @Synchronized
    fun onStopped(token: T): Boolean {
        if (active != token) return false
        active = null
        return true
    }

    @Synchronized
    fun isActive(token: T): Boolean = active == token

    @Synchronized
    fun activeToken(): T? = active

    @Synchronized
    fun clear() {
        active = null
    }
}

/**
 * 快关再开后可能复用同一 Service 实例、拿到同一 token：此时 `onStarted` 会返回 false。
 * 只有 `coordinator.serviceActive` 仍为 true 才能早退；若它已为 false，必须继续完成初始化，
 * 否则控制器会永远停在 STARTING。
 */
internal fun shouldIgnoreRepeatedServiceStarted(gateAccepted: Boolean, serviceActive: Boolean): Boolean =
    !gateAccepted && serviceActive
