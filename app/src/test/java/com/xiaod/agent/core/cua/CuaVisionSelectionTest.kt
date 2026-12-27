package com.xiaod.agent.core.cua

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CuaVisionSelectionTest {

    @Test
    fun `official preset url highlights matching official preset`() {
        assertEquals(
            CuaVisionPreset.ZHIPU,
            selectedCuaPreset(CuaVisionPreset.ZHIPU, CuaVisionPreset.ZHIPU.baseUrl),
        )
        assertEquals(
            CuaVisionPreset.DASHSCOPE,
            selectedCuaPreset(CuaVisionPreset.CUSTOM, CuaVisionPreset.DASHSCOPE.baseUrl),
        )
    }

    @Test
    fun `custom draft with custom url still highlights custom`() {
        assertEquals(
            CuaVisionPreset.CUSTOM,
            selectedCuaPreset(CuaVisionPreset.CUSTOM, "https://my-proxy.example.com/v1"),
        )
    }

    @Test
    fun `switching back to official url restores official highlight`() {
        assertEquals(
            CuaVisionPreset.ZHIPU,
            selectedCuaPreset(CuaVisionPreset.CUSTOM, CuaVisionPreset.ZHIPU.baseUrl + "/"),
        )
    }

    @Test
    fun `non custom draft with unmatched url highlights nothing`() {
        assertNull(selectedCuaPreset(CuaVisionPreset.ZHIPU, "https://other.example.com/v1"))
        assertNull(selectedCuaPreset(CuaVisionPreset.ZHIPU, ""))
    }

    @Test
    fun `needs key rebind when binding invalid even if url unchanged`() {
        assertTrue(
            cuaNeedsKeyRebind(
                hasKey = true,
                keyDraftBlank = true,
                urlChanged = false,
                bindingValid = false,
            ),
        )
    }

    @Test
    fun `needs key rebind when url changed and key draft blank`() {
        assertTrue(
            cuaNeedsKeyRebind(
                hasKey = true,
                keyDraftBlank = true,
                urlChanged = true,
                bindingValid = true,
            ),
        )
    }

    @Test
    fun `no rebind needed when key draft provided or no saved key or binding valid and url unchanged`() {
        assertFalse(cuaNeedsKeyRebind(true, false, true, false))
        assertFalse(cuaNeedsKeyRebind(false, true, true, false))
        assertFalse(cuaNeedsKeyRebind(true, true, false, true))
    }
}
