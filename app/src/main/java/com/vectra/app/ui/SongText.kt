package com.vectra.app.ui

/**
 * Nombre de artista o de disco con la primera letra de cada palabra en mayúscula. Los conectores van
 * en minúscula ("Zion, Lennox y Yomo"), salvo al empezar, y las siglas quedan como están ("DJ").
 */
fun String.capitalizeWords(): String {
    // En un texto escrito todo en mayúsculas, las mayúsculas no dicen cuál es una sigla.
    val shouted = none { it.isLowerCase() }
    return WORD.replace(this) { match ->
        val word = match.value
        val start = match.range.first
        val afterWord = start >= 2 && this[start - 1].isWhitespace() &&
            (this[start - 2].isLetterOrDigit() || this[start - 2] in ",")
        val lower = word.lowercase()
        when {
            lower in CONNECTORS && afterWord && this[start - 2] != ',' -> lower
            isAcronym(word, shouted) -> word
            // "McCartney", "O'Connor": ya viene bien escrito.
            !shouted && word.first().isUpperCase() && word.any { it.isLowerCase() } -> word
            else -> lower.replaceFirstChar { it.titlecaseChar() }
        }
    }
}

private fun isAcronym(word: String, shouted: Boolean): Boolean {
    val letters = word.filter { it.isLetter() }
    if (letters.length < 2 || letters.any { it.isLowerCase() }) return false
    if (word in ACRONYMS) return true
    // Sin vocales no se puede leer como palabra: "MGMT", "BTS".
    return if (shouted) letters.length <= 4 && letters.none { it in "AEIOUYÁÉÍÓÚ" } && word !in ABBREVIATIONS
    else letters.length <= 4
}

private val WORD = Regex("[\\p{L}\\p{N}'’]+")
private val CONNECTORS = setOf(
    "y", "e", "o", "u", "de", "del", "la", "las", "el", "los", "lo", "en", "con", "a", "al", "por", "para", "un", "una"
)
private val ACRONYMS = setOf("DJ", "MC", "AC", "DC", "TV", "EP", "LP", "UK", "USA", "II", "III", "IV", "VI", "VII", "VIII", "IX")
private val ABBREVIATIONS = setOf("MR", "MRS", "DR", "JR", "SR", "ST", "FT", "VS")
