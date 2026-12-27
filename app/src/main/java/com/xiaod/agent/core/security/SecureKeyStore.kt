package com.xiaod.agent.core.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 本机 API Key 的安全存储（DeepSeek 与可选的视觉 / 快脑模型各占一个独立槽位）。
 *
 * 使用 Android Keystore 内的 AES-GCM 密钥加密后再写入 SharedPreferences；
 * 明文 Key 不落盘、不写日志、不进入 TaskEvent / 导出摘要。Keystore 失效
 * （例如恢复备份到新设备）时 [load] 返回 null，由设置页引导重新填写。
 */
class SecureKeyStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 每个槽位独立 Keystore 别名与密文键，互不覆盖；DEEPSEEK 沿用旧别名与旧键以兼容既有安装。 */
    enum class Slot(val keyAlias: String, val prefKey: String) {
        DEEPSEEK("xiaod_deepseek_api_key", "deepseek_key_ciphertext"),
        CUA_VISION("xiaod_cua_vision_api_key", "cua_vision_key_ciphertext"),
        DOTS_TOKEN("xiaod_dots_vps_token", "dots_token_ciphertext"),
    }

    @Synchronized
    fun save(plainText: String, slot: Slot = Slot.DEEPSEEK) {
        if (plainText.isBlank()) {
            clear(slot)
            return
        }
        val payload = runCatching { encryptPayload(slot, plainText) }.getOrElse {
            // 已存在的 Keystore 别名损坏/失效时重建一次：删除入口 → getOrCreateSecretKey 重新生成 → 重试加密。
            deleteSlotKey(slot)
            encryptPayload(slot, plainText)
        }
        // 同步落盘：commit 失败必须让上层感知并走失败提示，不能静默 apply 丢失密文。
        val committed = prefs.edit()
            .putString(slot.prefKey, Base64.encodeToString(payload, Base64.NO_WRAP))
            .commit()
        check(committed) { "secure_prefs_commit_failed" }
    }

    private fun encryptPayload(slot: Slot, plainText: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey(slot))
        val cipherText = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv ?: throw IllegalStateException("secure_iv_invalid")
        check(iv.size == IV_BYTES) { "secure_iv_invalid" }
        val payload = ByteArray(IV_BYTES + cipherText.size)
        System.arraycopy(iv, 0, payload, 0, IV_BYTES)
        System.arraycopy(cipherText, 0, payload, IV_BYTES, cipherText.size)
        return payload
    }

    private fun deleteSlotKey(slot: Slot) {
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(slot.keyAlias)) keyStore.deleteEntry(slot.keyAlias)
        }
    }

    @Synchronized
    fun load(slot: Slot = Slot.DEEPSEEK): String? {
        val encoded = prefs.getString(slot.prefKey, null) ?: return null
        return runCatching {
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            if (payload.size <= IV_BYTES) return@runCatching null
            val iv = payload.copyOfRange(0, IV_BYTES)
            val cipherText = payload.copyOfRange(IV_BYTES, payload.size)
            if (iv.size != IV_BYTES || cipherText.isEmpty()) return@runCatching null
            // 读取路径不新建密钥：别名不存在时直接返回 null 让上层引导重填，避免误建新 Key 后解密必败。
            val secretKey = getExistingSecretKey(slot) ?: return@runCatching null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherText), Charsets.UTF_8)
        }.getOrNull()
    }

    @Synchronized
    fun clear(slot: Slot = Slot.DEEPSEEK) {
        val committed = prefs.edit().remove(slot.prefKey).commit()
        check(committed) { "secure_prefs_commit_failed" }
    }

    private fun getExistingSecretKey(slot: Slot): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return (keyStore.getEntry(slot.keyAlias, null) as? KeyStore.SecretKeyEntry)?.secretKey
    }

    private fun getOrCreateSecretKey(slot: Slot): SecretKey {
        getExistingSecretKey(slot)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                slot.keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val PREFS_NAME = "xiaod_secure"
        const val IV_BYTES = 12
    }
}
