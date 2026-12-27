package com.xiaod.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DotsEndpointPolicyTest {

    @Test
    fun `empty url is allowed as unconfigured state`() {
        val result = DotsEndpointPolicy.validate("   ", DotsConnectionMode.HTTPS_WSS)
        assertTrue(result.valid)
        assertEquals("", result.normalized)
    }

    @Test
    fun `https and wss endpoints pass in public mode while http is rejected`() {
        assertTrue(DotsEndpointPolicy.validate("https://dots.example.com/", DotsConnectionMode.HTTPS_WSS).valid)
        assertTrue(DotsEndpointPolicy.validate("wss://dots.example.com/ws", DotsConnectionMode.HTTPS_WSS).valid)
        assertFalse(DotsEndpointPolicy.validate("http://dots.example.com", DotsConnectionMode.HTTPS_WSS).valid)
        assertFalse(DotsEndpointPolicy.validate("https://user:pass@dots.example.com", DotsConnectionMode.HTTPS_WSS).valid)
        assertFalse(DotsEndpointPolicy.validate("https://dots.example.com?a=1", DotsConnectionMode.HTTPS_WSS).valid)
    }

    @Test
    fun `tailscale mode allows private ts net http while rejecting arbitrary public http`() {
        assertTrue(DotsEndpointPolicy.validate("http://debian-bhix.tail1234.ts.net:8080", DotsConnectionMode.TAILSCALE).valid)
        assertTrue(DotsEndpointPolicy.validate("ws://100.64.0.12:8080", DotsConnectionMode.TAILSCALE).valid)
        assertFalse(DotsEndpointPolicy.validate("http://203.0.113.10:8080", DotsConnectionMode.TAILSCALE).valid)
    }

    @Test
    fun `tailscale plaintext rejects non cgnat ip and fake 100 prefix domain`() {
        val mode = DotsConnectionMode.TAILSCALE
        assertFalse(DotsEndpointPolicy.validate("http://100.1.2.3:8080", mode).valid)
        assertFalse(DotsEndpointPolicy.validate("http://100.128.0.1", mode).valid)
        assertFalse(DotsEndpointPolicy.validate("http://100.63.255.254", mode).valid)
        assertFalse(DotsEndpointPolicy.validate("ws://100.evil.com:8080", mode).valid)
        assertFalse(DotsEndpointPolicy.validate("http://100.64.0.1.evil.com", mode).valid)
        assertFalse(DotsEndpointPolicy.validate("https://@dots.example.com", mode).valid)
        assertFalse(DotsEndpointPolicy.validate("http://100.64.0.1:8080#frag", mode).valid)
        assertFalse(DotsEndpointPolicy.validate("http://.ts.net:8080", mode).valid)

        assertTrue(DotsEndpointPolicy.validate("http://100.64.0.1:8080", mode).valid)
        assertTrue(DotsEndpointPolicy.validate("http://100.127.255.254:8080", mode).valid)
        assertTrue(DotsEndpointPolicy.validate("https://dots.example.com", DotsConnectionMode.HTTPS_WSS).valid)
    }
}
