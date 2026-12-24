package com.vectra.app.engine

/** Tarjetas que se pueden guardar en el haz. La ruta se suma cuando se pueda achicar. */
enum class RideCard { Music }

/**
 * Qué tarjetas están a la vista y cuáles guardadas en el haz, en el orden en que se guardaron. Al
 * arrancar no hay ninguna: la pantalla está limpia aunque haya música cargada. Las abre una orden.
 */
data class CardShelf(val shown: Set<RideCard> = emptySet(), val stored: List<RideCard> = emptyList()) {
    fun show(card: RideCard) = CardShelf(shown + card, stored - card)

    /** Solo se guarda lo que estaba a la vista. */
    fun store(card: RideCard) = if (card in shown) CardShelf(shown - card, stored + card) else this

    /** La última guardada cuya actividad sigue: un tema cargado, una ruta en curso. */
    fun lastStored(alive: Set<RideCard>): RideCard? = stored.lastOrNull { it in alive }
}
