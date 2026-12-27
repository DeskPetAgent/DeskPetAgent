package com.xiaod.agent.core.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekEndpointPolicyTest {

    @Test
    fun `https url with v1 path is normalized`() {
        val result = DeepSeekEndpointPolicy.validate("  HTTPS://API.DeepSeek.com:443/v1/  ")
        assertTrue(result.valid)
        assertEquals("https://api.deepseek.com/v1", result.normalized)
        assertEquals("https://api.deepseek.com", DeepSeekEndpointPolicy.normalize(" https://api.deepseek.com/ "))
        assertEquals(DEFAULT_DEEPSEEK_BASE_URL, DeepSeekEndpointPolicy.normalize("   "))
    }

    @Test
    fun `non default port is preserved`() {
        val result = DeepSeekEndpointPolicy.validate("https://gateway.example.com:8443/v1")
        assertTrue(result.valid)
        assertEquals("https://gateway.example.com:8443/v1", result.normalized)
    }

    @Test
    fun `http userinfo query fragment and malformed urls are rejected`() {
        val http = DeepSeekEndpointPolicy.validate("http://api.deepseek.com")
        assertFalse(http.valid)
        assertTrue(http.error.orEmpty().contains("明文 HTTP"))

        assertFalse(DeepSeekEndpointPolicy.validate("https://user:pass@api.deepseek.com").valid)
        assertFalse(DeepSeekEndpointPolicy.validate("https://api.deepseek.com?x=1").valid)
        assertFalse(DeepSeekEndpointPolicy.validate("https://api.deepseek.com#frag").valid)
        assertFalse(DeepSeekEndpointPolicy.validate("https://").valid)
        assertFalse(DeepSeekEndpointPolicy.validate("not a url").valid)
        assertFalse(DeepSeekEndpointPolicy.validate("ftp://api.deepseek.com").valid)
        assertFalse(DeepSeekEndpointPolicy.validate("https://api.deepseek.com:70000").valid)
        assertFalse(DeepSeekEndpointPolicy.validate("https://api.deepseek.com/" + "a".repeat(600)).valid)
    }

    @Test
    fun `url change without new key is rejected`() {
        val current = "https://api.deepseek.com"
        assertTrue(DeepSeekEndpointPolicy.shouldRejectSave(current, "https://proxy.example.com/v1", null, hasKey = true))
        assertTrue(DeepSeekEndpointPolicy.shouldRejectSave(current, "https://proxy.example.com/v1", "   ", hasKey = true))
        assertFalse(DeepSeekEndpointPolicy.shouldRejectSave(current, "https://api.deepseek.com/", "", hasKey = true))
        assertFalse(DeepSeekEndpointPolicy.shouldRejectSave(current, "https://proxy.example.com/v1", "sk-new-key", hasKey = true))
        assertFalse(DeepSeekEndpointPolicy.shouldRejectSave(current, "https://proxy.example.com/v1", null, hasKey = false))
    }

    @Test
    fun `evaluate save rejects url change without key and allows with new key`() {
        val current = "https://api.deepseek.com"

        val rejected = DeepSeekEndpointPolicy.evaluateSave(
            current, "https://proxy.example.com", "deepseek-chat", null, hasKey = true,
        )
        assertFalse(rejected.allowed)
        assertTrue(rejected.error.orEmpty().contains("API Key"))

        val invalid = DeepSeekEndpointPolicy.evaluateSave(
            current, "http://proxy.example.com", "deepseek-chat", "sk-new", hasKey = true,
        )
        assertFalse(invalid.allowed)
        assertTrue(invalid.error.orEmpty().contains("明文 HTTP"))

        val allowed = DeepSeekEndpointPolicy.evaluateSave(
            current, "https://proxy.example.com/v1/", " ", " sk-new-key ", hasKey = true,
        )
        assertTrue(allowed.allowed)
        assertEquals("https://proxy.example.com/v1", allowed.normalizedBaseUrl)
        assertEquals(DEFAULT_DEEPSEEK_MODEL, allowed.normalizedModel)
        assertEquals("sk-new-key", allowed.effectiveKey)
        assertTrue(allowed.keyMustBeSaved)
        assertNull(allowed.error)
    }

    @Test
    fun `evaluate save keeps existing key on same url without input`() {
        val decision = DeepSeekEndpointPolicy.evaluateSave(
            "https://api.deepseek.com/",
            "https://api.deepseek.com",
            "deepseek-reasoner",
            null,
            hasKey = true,
        )
        assertTrue(decision.allowed)
        assertEquals("https://api.deepseek.com", decision.normalizedBaseUrl)
        assertEquals("deepseek-reasoner", decision.normalizedModel)
        assertNull(decision.effectiveKey)
        assertFalse(decision.keyMustBeSaved)
    }

    @Test
    fun `after clearing key a base url change without new key is allowed`() {
        val decision = DeepSeekEndpointPolicy.evaluateSave(
            "https://api.deepseek.com",
            "https://proxy.example.com/v1/",
            "deepseek-chat",
            null,
            hasKey = false,
        )
        assertTrue(decision.allowed)
        assertNull(decision.error)
        assertEquals("https://proxy.example.com/v1", decision.normalizedBaseUrl)
        assertNull(decision.effectiveKey)
        assertFalse(decision.keyMustBeSaved)
    }

    @Test
    fun `credential binding must match both url and key and rejects invalid url`() {
        val raw = DeepSeekConfig(apiKey = "sk-test-key", baseUrl = "https://api.deepseek.com")
        val bound = raw.copy(boundCredentialFingerprint = raw.credentialFingerprint)
        assertTrue(bound.urlValid)
        assertTrue(bound.bindingValid)
        assertTrue(bound.enabled)

        assertFalse(bound.copy(baseUrl = "https://proxy.example.com/v1").bindingValid)
        assertFalse(bound.copy(apiKey = "sk-other-key").bindingValid)
        assertFalse(raw.copy(boundCredentialFingerprint = null).enabled)
        assertFalse(bound.copy(apiKey = null).enabled)
        assertFalse(bound.copy(baseUrl = "http://api.deepseek.com").urlValid)
        assertFalse(bound.copy(baseUrl = "http://api.deepseek.com").enabled)
        assertFalse(bound.copy(baseUrl = "https://u:p@api.deepseek.com").enabled)
        assertFalse(bound.copy(offlineMode = true).enabled)
    }

    @Test
    fun `config normalized base url matches validation normalization used by legacy migration`() {
        val legacy = DeepSeekConfig(
            apiKey = "sk-test-key",
            baseUrl = "HTTPS://API.DeepSeek.com:443/v1/",
        )
        assertEquals("https://api.deepseek.com/v1", legacy.normalizedBaseUrl)
        assertEquals(
            DeepSeekEndpointPolicy.validate(legacy.baseUrl).normalized,
            legacy.normalizedBaseUrl,
        )
        val bound = legacy.copy(boundCredentialFingerprint = DeepSeekConfig(
            apiKey = legacy.apiKey,
            baseUrl = legacy.normalizedBaseUrl,
        ).credentialFingerprint)
        assertTrue(bound.bindingValid)
        assertTrue(bound.enabled)
    }
}
