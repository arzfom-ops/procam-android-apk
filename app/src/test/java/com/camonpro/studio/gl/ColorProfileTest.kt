package com.camonpro.studio.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the colour presets the UI exposes: every profile keeps a unique chip label, the vignette
 * uniform only lights up for the Leica looks, and `PURA 80` stays the XMAGE-style clean/wide-range
 * look.
 */
class ColorProfileTest {

    @Test
    fun `new presets are exposed with their vignette`() {
        val pura = ColorProfile.PURA_80
        assertEquals("PURA 80", pura.chipLabel)
        assertEquals(0f, pura.grade.vignette, EPS)
        assertTrue("Pura 80 lifts the shadows", pura.grade.shadowDepth > 0f)
        assertTrue("Pura 80 protects the highlights", pura.grade.highlightSoftness > 0.4f)

        assertEquals("LEICA AUTH", ColorProfile.LEICA_AUTH.chipLabel)
        assertEquals(0.18f, ColorProfile.LEICA_AUTH.grade.vignette, EPS)

        assertEquals("LEICA VIB", ColorProfile.LEICA_VIB.chipLabel)
        assertEquals(0.08f, ColorProfile.LEICA_VIB.grade.vignette, EPS)
    }

    @Test
    fun `older profiles keep a neutral vignette`() {
        val untouched = listOf(
            ColorProfile.NATURAL,
            ColorProfile.IPHONE_RICH,
            ColorProfile.CINEMATIC,
            ColorProfile.HDR,
            ColorProfile.WARM,
            ColorProfile.FLAT_LOG
        )
        untouched.forEach { profile ->
            assertEquals("${profile.chipLabel} must not vignette", 0f, profile.grade.vignette, EPS)
        }
    }

    @Test
    fun `leica vibrant is brighter and more saturated than authentic`() {
        val authentic = ColorProfile.LEICA_AUTH.grade
        val vibrant = ColorProfile.LEICA_VIB.grade
        assertTrue(vibrant.saturation > authentic.saturation)
        assertTrue(vibrant.gain > authentic.gain)
        assertTrue(vibrant.contrast < authentic.contrast)
        assertTrue(vibrant.vignette < authentic.vignette)
    }

    @Test
    fun `shadow noise is tamed in the lifted profiles`() {
        // Every profile now runs the shadow-only denoise, the lifted ones the hardest.
        ColorProfile.entries.forEach { profile ->
            assertTrue(
                "${profile.chipLabel} denoise ${profile.grade.denoise}",
                profile.grade.denoise in 0f..1f
            )
        }
        listOf(ColorProfile.IPHONE_RICH, ColorProfile.HDR, ColorProfile.PURA_80).forEach {
            assertTrue("${it.chipLabel} must denoise shadows", it.grade.denoise >= 0.5f)
        }
        // The shadow lift of the bright profiles was dialled back so it cannot amplify 8-bit grain.
        assertTrue(ColorProfile.IPHONE_RICH.grade.lift <= 0.004f)
        assertTrue(ColorProfile.PURA_80.grade.lift <= 0.009f)
        assertTrue(ColorProfile.PURA_80.grade.shadowDepth <= 0.012f)
        assertTrue("HDR must not run the tone map at full strength", ColorProfile.HDR.grade.toneMap < 1f)
        assertTrue(ColorProfile.HDR.grade.toneMap > 0.8f)
    }

    @Test
    fun `chip labels stay unique so the scrollable selector is readable`() {
        val labels = ColorProfile.entries.map { it.chipLabel }
        assertEquals(labels.size, labels.toSet().size)
    }

    @Test
    fun `byName resolves the new presets and falls back to natural`() {
        assertEquals(ColorProfile.PURA_80, ColorProfile.byName("PURA_80"))
        assertEquals(ColorProfile.LEICA_AUTH, ColorProfile.byName("LEICA_AUTH"))
        assertEquals(ColorProfile.LEICA_VIB, ColorProfile.byName("LEICA_VIB"))
        assertEquals(ColorProfile.NATURAL, ColorProfile.byName(null))
        assertEquals(ColorProfile.NATURAL, ColorProfile.byName("nope"))
    }

    private companion object {
        const val EPS = 1e-4f
    }
}
