package com.vectra.copilot.voice

/**
 * Detecta la frase de activación principal ("Copiloto", incluyendo tolerancia cuando el viento
 * o un golpe de música recortan la oclusiva inicial "co-" dejando "piloto") y alias naturales
 * ("Hola Moto", "Oye Moto", "Moto Piloto").
 *
 * Incluye además un vocabulario de palabras señuelo fonéticamente cercanas (letras comunes de
 * canciones en español terminadas en -ito/-igo/-ino/-ido) para que la gramática cerrada de Vosk
 * absorba la música de fondo sin falsos disparos sobre "copiloto".
 */
object WakeWordMatcher {

    const val PRIMARY_WAKE_PHRASE = "Copiloto"

    val VOSK_GRAMMAR_CANDIDATES: List<String> = listOf(
        "copiloto",
        "piloto",
        "hola copiloto",
        "oye copiloto",
        "hola moto",
        "oye moto",
        "moto piloto",
        "moto pilot"
    )

    /**
     * Palabras señuelo de canciones/conversación que Vosk puede elegir cuando suena música en el
     * casco en lugar de forzar una coincidencia falsa con "copiloto". [containsWakeWord] las ignora.
     */
    val VOSK_ANTI_MUSIC_DECOY_WORDS: List<String> = listOf(
        "conmigo",
        "contigo",
        "poquito",
        "bonito",
        "camino",
        "perdido",
        "sonido",
        "amigo",
        "olvido",
        "latido",
        "sentido",
        "destino",
        "momento",
        "silencio",
        "música",
        "canción",
        "todo",
        "como",
        "solo"
    )

    private val WAKE_WORD_REGEX = Regex(
        pattern = "(?iu)(?:^|[\\s,;:.!?¡¿-])" +
            "(?:(?:hola|oye)[\\s-]+c[oó][\\s-]*p[ií]lot[oa]|" +
            "c[oó][\\s-]*p[ií]lot[oa]|" +
            "(?:hola|oye)[\\s-]+m[oó]to|" +
            "m[oó]to[\\s-]*p[ií]lot[oa]?|" +
            "p[ií]lot[oa])" +
            "(?=$|[\\s,;:.!?¡¿])"
    )

    private val LEADING_SEPARATORS = charArrayOf(' ', ',', ';', ':', '.', '-', '!', '?', '\t', '\n')

    /**
     * Devuelve:
     * - `null` si no se detectó la frase de activación.
     * - `""` si solo se dijo la frase de activación sin comando posterior.
     * - El texto del comando posterior limpio (conservando acentos originales) si vino en la misma frase.
     */
    fun extractAfterWakeWord(rawText: String): String? {
        if (rawText.isBlank()) return null
        val match = WAKE_WORD_REGEX.find(rawText) ?: return null
        val trailing = rawText.substring(match.range.last + 1)
        return trailing.trimStart(*LEADING_SEPARATORS).trim()
    }

    fun containsWakeWord(rawText: String): Boolean = extractAfterWakeWord(rawText) != null
}
