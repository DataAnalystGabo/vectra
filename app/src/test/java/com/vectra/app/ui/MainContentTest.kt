package com.vectra.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainContentTest {
    private fun content(
        navigating: Boolean = false, stale: Boolean = false, moving: Boolean = false,
        hasMusic: Boolean = false, changed: Boolean = false, near: Boolean = false
    ) = MainContent.of(navigating, stale, moving, hasMusic, changed, near)

    @Test
    fun `detenido y sin nada queda solo el cerebro`() {
        assertEquals(MainContent(false, false, false, false, false, false), content())
    }

    @Test
    fun `la musica se ve completa solo sin navegacion`() {
        assertTrue(content(hasMusic = true).let { it.musicCard && it.progress && !it.speed })
        assertTrue(content(hasMusic = true, moving = true).let { it.musicCard && !it.progress && it.speed })
        assertFalse(content(hasMusic = true, navigating = true).musicCard)
    }

    @Test
    fun `navegando el tema aparece al cambiar pero nunca cerca de un giro`() {
        assertFalse(content(navigating = true, hasMusic = true).trackNotice)
        assertTrue(content(navigating = true, hasMusic = true, changed = true).trackNotice)
        assertFalse(content(navigating = true, hasMusic = true, changed = true, near = true).trackNotice)
    }

    @Test
    fun `un dato viejo de Maps no se muestra como maniobra`() {
        val lost = content(navigating = true, stale = true, moving = true)
        assertTrue(lost.guidanceLost)
        assertFalse(lost.maneuver)
    }

    @Test
    fun `el giro cercano no parpadea y se suelta en la maniobra siguiente`() {
        val latch = NearTurnLatch()
        assertFalse(latch.update("Libertador", 350, false))
        assertTrue(latch.update("Libertador", 50, true))
        assertTrue(latch.update("Libertador", 40, false))
        assertFalse(latch.update("Callao", 900, false))
        assertTrue(latch.update("Callao", 40, true))
        assertFalse(latch.update("Callao", 1200, false))
        assertFalse(latch.update(null, null, false))
    }
}
