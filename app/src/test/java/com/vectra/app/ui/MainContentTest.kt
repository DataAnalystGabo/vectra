package com.vectra.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainContentTest {
    private fun content(
        navigating: Boolean = false, stale: Boolean = false, moving: Boolean = false, hasMusic: Boolean = false
    ) = MainContent.of(navigating, stale, moving, hasMusic)

    @Test
    fun `la ruta ocupa la pantalla aunque haya musica`() {
        assertEquals(MainContent.Route, content(navigating = true, moving = true, hasMusic = true))
    }

    @Test
    fun `sin ruta manda la musica y despues la velocidad`() {
        assertEquals(MainContent.Music, content(moving = true, hasMusic = true))
        assertEquals(MainContent.Speed, content(moving = true))
        assertEquals(MainContent.Idle, content())
    }

    @Test
    fun `un dato viejo no se muestra como maniobra`() {
        assertEquals(MainContent.RouteLost, content(navigating = true, stale = true, moving = true))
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
