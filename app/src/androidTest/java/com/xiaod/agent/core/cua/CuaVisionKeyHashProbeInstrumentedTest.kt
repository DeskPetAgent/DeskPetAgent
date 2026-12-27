package com.xiaod.agent.core.cua

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xiaod.agent.core.AppPreferences
import com.xiaod.agent.core.security.SecureKeyStore
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/**
 * Skydive 阶段 B 真机清单 S-01 / S-12 专用**纯只读** Key 哈希探针。
 *
 * 用途：普通 `adb shell`（shell UID）读不到应用私有 `SecureKeyStore` / Android Keystore，
 * 本探针以应用 UID 在目标进程内仅调用 `SecureKeyStore.load` 读取三槽位当前值，
 * 计算 UTF-8 字节的字节长度与 SHA-256 hex，并通过 `Instrumentation.sendStatus` 输出摘要串：
 * `slot1:<len>:<sha256>;slot2:<len>:<sha256>;slot3:<len>:<sha256>;binding:<true|false>`（null 槽位输出 `null:null`）。
 *
 * 安全铁律：
 * - 绝不输出 Key 明文或任何片段；`summary` 只含长度、哈希与布尔值；
 * - 绝不调用 `save` / `clear` / `commit` 或任何会写入绑定指纹的入口（`AppPreferences` 构造无副作用，
 *   `cuaVisionConfig()` 内部均为只读 getter；`SecureKeyStore.load` 不新建 Keystore 密钥）；
 * - 不与改写 Key 的测试类（如 `CuaKeyStoreAndGuardInstrumentedTest`）并发或同一轮执行；
 * - 判据由外层比较执行前后两次 `summary` 字符串是否完全一致。
 */
@RunWith(AndroidJUnit4::class)
class CuaVisionKeyHashProbeInstrumentedTest {

    @Test
    fun probeSlotsHash() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = SecureKeyStore(context)
        val deepseek = store.load(SecureKeyStore.Slot.DEEPSEEK)
        val vision = store.load(SecureKeyStore.Slot.CUA_VISION)
        val dots = store.load(SecureKeyStore.Slot.DOTS_TOKEN)
        val bindingValid = AppPreferences(context).cuaVisionConfig().bindingValid

        fun describe(value: String?): String {
            if (value == null) return "null:null"
            val bytes = value.toByteArray(Charsets.UTF_8)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
            return "${bytes.size}:$hex"
        }

        val summary = buildString {
            append("slot1:").append(describe(deepseek))
            append(";slot2:").append(describe(vision))
            append(";slot3:").append(describe(dots))
            append(";binding:").append(bindingValid)
        }

        // 校验 summary 严格符合固定摘要格式（仅字节数 + 64 位 SHA-256 hex + 布尔值）。
        val summaryPattern = Regex(
            "^slot1:(null:null|[0-9]+:[0-9a-f]{64});slot2:(null:null|[0-9]+:[0-9a-f]{64});slot3:(null:null|[0-9]+:[0-9a-f]{64});binding:(true|false)$",
        )
        assertTrue("summary format invalid", summaryPattern.matches(summary))

        // 本地内存自检：摘要绝不内嵌任何 >= 8 字符的明文 Key（避免 1~3 字符短测试串误撞 slot1/hex）。
        val nonNullSecrets = listOfNotNull(deepseek, vision, dots).filter { it.length >= 8 }
        assertTrue("summary must never embed plaintext key", nonNullSecrets.none { summary.contains(it) })

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.sendStatus(
            0,
            Bundle().apply {
                putString("summary", summary)
                putString("result", summary)
            },
        )
    }
}
