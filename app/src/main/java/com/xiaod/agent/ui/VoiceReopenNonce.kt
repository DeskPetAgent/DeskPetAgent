package com.xiaod.agent.ui

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 通知「重开待命」动作的进程内入口凭据。
 *
 * MainActivity 导出给系统桌面入口，不能仅凭 action/data 就拉起麦克风待命：
 * 通知的 PendingIntent 额外携带本进程启动时随机生成的 Nonce，
 * 外部 App 直接构造同名 action / 深链但没有合法凭据时一律拒绝。
 */
object VoiceReopenNonce {
    const val EXTRA = "com.xiaod.agent.extra.VOICE_REOPEN_NONCE"

    private val processNonce: String = ByteArray(32)
        .also { SecureRandom().nextBytes(it) }
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }

    fun issue(): String = processNonce

    fun isValid(candidate: String?): Boolean {
        if (candidate.isNullOrEmpty()) return false
        return MessageDigest.isEqual(
            candidate.toByteArray(Charsets.UTF_8),
            processNonce.toByteArray(Charsets.UTF_8),
        )
    }
}
