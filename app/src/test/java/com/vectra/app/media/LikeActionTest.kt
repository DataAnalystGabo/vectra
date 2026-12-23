package com.vectra.app.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LikeActionTest {
    private fun pick(vararg labels: String) = labels.map { PlayerExtra(it, it) }.likeAction()?.label

    @Test
    fun `elige me gusta y nunca no me gusta`() {
        assertEquals("Me gusta", pick("No me gusta", "Reproducción aleatoria desactivada", "Me gusta"))
        assertEquals("Quitar Me gusta", pick("No me gusta", "Quitar Me gusta"))
        assertNull(pick("No me gusta", "Quitar No me gusta", "Dislike"))
    }
}
