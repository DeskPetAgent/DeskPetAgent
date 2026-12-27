package com.xiaod.agent.core.cua

import com.xiaod.agent.core.llm.redactUrl
import com.xiaod.agent.core.security.SecureKeyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CuaVisionConfigTest {

    private fun bound(
        apiKey: String = "sk-vision-secret-abcdef",
        baseUrl: String = "https://api.example.com/v1",
        model: String = "vision-model",
        enabled: Boolean = true,
    ): CuaVisionConfig {
        val draft = CuaVisionConfig(
            enabled = enabled,
            apiKey = apiKey,
            baseUrl = baseUrl,
            model = model,
        )
        return draft.copy(boundCredentialFingerprint = draft.credentialFingerprint)
    }

    @Test
    fun `vision model is disabled by default and has no preset model name`() {
        val config = CuaVisionConfig()
        assertFalse(config.enabled)
        assertFalse(config.usable)
        assertFalse(config.configured)
        assertFalse(config.hasKey)
        assertFalse(config.hasModel)
        assertFalse(config.bindingValid)
        assertEquals("", config.normalizedModel)
        assertEquals(CuaVisionPreset.ZHIPU, config.preset)
        assertEquals(CuaVisionPreset.ZHIPU.baseUrl, config.normalizedBaseUrl)
        assertTrue(config.urlValid)
    }

    @Test
    fun `presets only provide neutral openai compatible base urls`() {
        CuaVisionPreset.entries.forEach { preset ->
            listOf(preset.label, preset.baseUrl).forEach { text ->
                assertFalse("no free/quota promise in preset: $text", text.contains("免费"))
                assertFalse("no free/quota promise in preset: $text", text.contains("额度"))
                assertFalse("no free/quota promise in preset: $text", text.contains("永久"))
            }
            if (preset != CuaVisionPreset.CUSTOM) {
                assertTrue("preset ${preset.name} needs valid https base url", CuaVisionEndpoint.validate(preset.baseUrl).valid)
            } else {
                assertEquals("", preset.baseUrl)
            }
            val config = CuaVisionConfig(preset = preset, baseUrl = preset.baseUrl)
            assertEquals("", config.model)
        }
    }

    @Test
    fun `base url validation enforces https and rejects userinfo query fragment`() {
        assertEquals(
            "https://api.example.com/v1",
            CuaVisionEndpoint.validate("  HTTPS://API.EXAMPLE.COM:443/v1/ ").normalized,
        )
        assertEquals(
            "https://api.example.com:8443/v1",
            CuaVisionEndpoint.validate("https://api.example.com:8443/v1/").normalized,
        )
        val invalid = listOf(
            "",
            "http://api.example.com/v1",
            "https://alice:secret@api.example.com/v1",
            "https://api.example.com/v1?api_key=abc",
            "https://api.example.com/v1#frag",
            "https://api.example.com/v1 with space",
            "https:///v1",
            "not-a-url",
            "https://api.example.com:70000/v1",
        )
        invalid.forEach { raw ->
            assertFalse("should reject $raw", CuaVisionEndpoint.validate(raw).valid)
            val config = CuaVisionConfig(apiKey = "sk-vision-secret-abcdef", baseUrl = raw, model = "m")
            assertFalse(config.urlValid)
            assertFalse(config.configured)
            assertFalse(config.copy(boundCredentialFingerprint = config.credentialFingerprint).configured)
        }
    }

    @Test
    fun `usable requires enabled complete config and key binding to current base url`() {
        val config = bound()
        assertTrue(config.configured)
        assertTrue(config.usable)

        assertFalse(config.copy(enabled = false).usable)
        assertFalse(config.copy(apiKey = null).usable)
        assertFalse(config.copy(apiKey = "  ").usable)
        assertFalse(config.copy(model = "").usable)
        assertFalse(config.copy(baseUrl = "").usable)
        assertFalse(config.copy(boundCredentialFingerprint = null).configured)
        assertFalse(config.copy(boundCredentialFingerprint = null).usable)
        assertFalse(config.copy(boundCredentialFingerprint = "0000000000000000").configured)
        // 换 Base URL 后旧 Key 绑定失效，必须重新绑定。
        assertFalse(config.copy(baseUrl = "https://other.example.com/v1").bindingValid)
        assertFalse(config.copy(baseUrl = "https://other.example.com/v1").configured)
    }

    @Test
    fun `credential fingerprint normalizes url isolates changes and does not leak secrets`() {
        val base = bound()
        val fingerprint = base.credentialFingerprint
        assertEquals(16, fingerprint.length)
        assertTrue(fingerprint.all { it in "0123456789abcdef" })
        assertFalse(fingerprint.contains("sk-vision-secret-abcdef"))
        assertEquals(fingerprint, base.copy(baseUrl = "https://api.example.com/v1/").credentialFingerprint)
        assertEquals(fingerprint, base.copy(baseUrl = "HTTPS://API.EXAMPLE.COM:443/v1").credentialFingerprint)
        assertNotEquals(fingerprint, base.copy(baseUrl = "https://other.example.com/v1").credentialFingerprint)
        assertNotEquals(fingerprint, base.copy(apiKey = "sk-vision-secret-zzzzzz").credentialFingerprint)
        // 同一 URL 下换模型不改变凭据指纹。
        assertEquals(fingerprint, base.copy(model = "another-model").credentialFingerprint)
    }

    @Test
    fun `save policy rejects url change without new key and requires manual model`() {
        val current = bound()

        val sameUrl = CuaVisionSettingsPolicy.evaluateSave(current, "https://api.example.com/v1/", "new-model", null)
        assertTrue(sameUrl.allowed)
        assertEquals("https://api.example.com/v1", sameUrl.normalizedBaseUrl)
        assertEquals("new-model", sameUrl.normalizedModel)
        assertEquals(current.apiKey, sameUrl.effectiveKey)
        assertFalse(sameUrl.keyMustBeSaved)

        val changedUrlNoKey = CuaVisionSettingsPolicy.evaluateSave(current, "https://other.example.com/v1", "vision-model", null)
        assertFalse(changedUrlNoKey.allowed)
        assertEquals(CuaVisionSettingsPolicy.Error.KEY_REBIND_REQUIRED, changedUrlNoKey.error)

        val changedUrlWithKey = CuaVisionSettingsPolicy.evaluateSave(current, "https://other.example.com/v1", "vision-model", "sk-new-key-123456")
        assertTrue(changedUrlWithKey.allowed)
        assertEquals("sk-new-key-123456", changedUrlWithKey.effectiveKey)
        assertTrue(changedUrlWithKey.keyMustBeSaved)

        val unbound = current.copy(boundCredentialFingerprint = null)
        val unboundSameUrl = CuaVisionSettingsPolicy.evaluateSave(unbound, "https://api.example.com/v1", "vision-model", null)
        assertFalse(unboundSameUrl.allowed)
        assertEquals(CuaVisionSettingsPolicy.Error.KEY_REBIND_REQUIRED, unboundSameUrl.error)

        val noKey = CuaVisionConfig(baseUrl = "https://api.example.com/v1")
        val firstSave = CuaVisionSettingsPolicy.evaluateSave(noKey, "https://api.example.com/v1", "vision-model", null)
        assertTrue(firstSave.allowed)
        assertEquals(null, firstSave.effectiveKey)
        assertFalse(firstSave.keyMustBeSaved)

        assertFalse(CuaVisionSettingsPolicy.evaluateSave(current, "http://api.example.com/v1", "m", "k").allowed)
        assertFalse(CuaVisionSettingsPolicy.evaluateSave(current, "https://u:p@api.example.com/v1", "m", "k").allowed)
        assertFalse(CuaVisionSettingsPolicy.evaluateSave(current, "https://api.example.com/v1?x=1", "m", "k").allowed)
        assertEquals(
            CuaVisionSettingsPolicy.Error.INVALID_MODEL,
            CuaVisionSettingsPolicy.evaluateSave(current, "https://api.example.com/v1", "  ", "k").error,
        )
    }

    @Test
    fun `toString masked key and url redaction hide credentials including at slash and fragment`() {
        val config = CuaVisionConfig(
            enabled = true,
            apiKey = "sk-live-secret-998877",
            baseUrl = "https://alice:p@ssw0rd@api.example.com/v1#token=SECRET123",
            model = "vision-model",
        )
        val text = config.toString()
        listOf("alice", "topsecret", "ssw0rd", "abc123", "SECRET123", "sk-live-secret-998877").forEach { secret ->
            assertFalse("toString leaked $secret: $text", text.contains(secret))
        }
        assertFalse(config.redactedBaseUrl.contains("alice"))
        assertFalse(config.redactedBaseUrl.contains("ssw0rd"))
        assertFalse(config.redactedBaseUrl.contains("SECRET123"))
        assertEquals("sk-****8877", config.maskedKey)

        val slashInPassword = CuaVisionConfig(baseUrl = "https://alice:pa/ss@api.example.com/v1")
        assertFalse(slashInPassword.redactedBaseUrl.contains("alice"))
        assertFalse(slashInPassword.redactedBaseUrl.contains("pa/ss"))
        assertTrue(slashInPassword.redactedBaseUrl.contains("api.example.com"))

        assertEquals("https://***@api.example.com/v1", redactUrl("https://alice:p@ssw0rd@api.example.com/v1?x=1#frag"))
    }

    @Test
    fun `short keys and non sk keys are masked without leaking tail`() {
        listOf("a", "abc", "abcd", "12345", "1234567", "abcdefgh").forEach { key ->
            assertEquals("****", CuaVisionConfig(apiKey = key).maskedKey)
        }
        assertEquals("sk-****abcd", CuaVisionConfig(apiKey = "sk-1234567890abcd").maskedKey)
        assertEquals("****7890", CuaVisionConfig(apiKey = "1234567890").maskedKey)
    }

    @Test
    fun `maps to existing openai compatible config only when complete and bound`() {
        val config = bound()
        val mapped = config.toDeepSeekConfig()
        assertEquals("sk-vision-secret-abcdef", mapped.apiKey)
        assertEquals("https://api.example.com/v1", mapped.baseUrl)
        assertEquals("vision-model", mapped.model)
        assertFalse(mapped.offlineMode)
        assertTrue(config.copy(enabled = false).toDeepSeekConfig().offlineMode)

        val incomplete = listOf(
            config.copy(boundCredentialFingerprint = null),
            config.copy(baseUrl = "http://api.example.com/v1"),
            config.copy(model = ""),
            config.copy(apiKey = null),
        )
        incomplete.forEach { bad ->
            val threw = runCatching { bad.toDeepSeekConfig() }.isFailure
            assertTrue("incomplete config must not map to DeepSeek defaults: $bad", threw)
        }
    }

    @Test
    fun `secure key slots keep legacy deepseek alias and isolate vision key`() {
        assertEquals("xiaod_deepseek_api_key", SecureKeyStore.Slot.DEEPSEEK.keyAlias)
        assertEquals("deepseek_key_ciphertext", SecureKeyStore.Slot.DEEPSEEK.prefKey)
        assertEquals("xiaod_cua_vision_api_key", SecureKeyStore.Slot.CUA_VISION.keyAlias)
        assertEquals("cua_vision_key_ciphertext", SecureKeyStore.Slot.CUA_VISION.prefKey)
        assertNotEquals(SecureKeyStore.Slot.DEEPSEEK.keyAlias, SecureKeyStore.Slot.CUA_VISION.keyAlias)
        assertNotEquals(SecureKeyStore.Slot.DEEPSEEK.prefKey, SecureKeyStore.Slot.CUA_VISION.prefKey)
    }
}
