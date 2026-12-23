package com.vectra.app.ui

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverTintTest {
    private fun cover(vararg parts: Pair<Int, Int>) = parts.flatMap { (color, count) -> List(count) { color } }.toIntArray()

    @Test
    fun `una tapa gris no tiñe`() {
        assertNull(dominantTint(cover(0xFF000000.toInt() to 200, 0xFFFFFFFF.toInt() to 200, 0xFF808080.toInt() to 176)))
    }

    @Test
    fun `gana el tono mas presente y no la mezcla`() {
        val tint = dominantTint(cover(0xFFC02020.toInt() to 400, 0xFF2030C0.toInt() to 176))
        assertNotNull(tint)
        assertTrue(tint!!.red > 0.9f && tint.blue < 0.3f)
    }

    @Test
    fun `el rojo a ambos lados del cero cuenta como uno`() {
        val tint = dominantTint(cover(0xFFC02028.toInt() to 150, 0xFFC02820.toInt() to 150, 0xFF20C040.toInt() to 200))
        assertTrue(tint!!.red > 0.9f)
    }
}
