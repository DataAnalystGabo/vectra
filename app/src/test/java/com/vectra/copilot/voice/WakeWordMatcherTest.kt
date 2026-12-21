package com.vectra.copilot.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeWordMatcherTest {

    @Test
    fun matchesPrimaryWakeWordAndAliasesWithoutTrailingCommand() {
        val variants = listOf(
            "Copiloto",
            "copiloto",
            "  COPILOTO  ",
            "piloto",
            "Hola Copiloto",
            "Hola Moto",
            "oye moto",
            "MotoPilot",
            "moto pilot",
            "Moto Piloto"
        )
        variants.forEach { input ->
            assertEquals("Expected match for '$input'", "", WakeWordMatcher.extractAfterWakeWord(input))
        }
    }

    @Test
    fun extractsTrailingCommandPreservingSpanishAccents() {
        assertEquals(
            "poné música",
            WakeWordMatcher.extractAfterWakeWord("Copiloto, poné música")
        )
        assertEquals(
            "siguiente tema",
            WakeWordMatcher.extractAfterWakeWord("Hola moto siguiente tema")
        )
        assertEquals(
            "pausar la música",
            WakeWordMatcher.extractAfterWakeWord("Oye moto: pausar la música")
        )
    }

    @Test
    fun ignoresUnrelatedPhrasesMusicLyricsAndSubstrings() {
        assertNull(WakeWordMatcher.extractAfterWakeWord("hola cómo estás"))
        assertNull(WakeWordMatcher.extractAfterWakeWord("supercopiloto prueba"))
        assertNull(WakeWordMatcher.extractAfterWakeWord("la moto anda bien"))
        assertNull(WakeWordMatcher.extractAfterWakeWord("un poquito conmigo por el camino bonito"))
        assertNull(WakeWordMatcher.extractAfterWakeWord("sonido perdido en el destino"))
        assertNull(WakeWordMatcher.extractAfterWakeWord("   "))
    }
}
