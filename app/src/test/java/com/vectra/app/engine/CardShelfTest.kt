package com.vectra.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardShelfTest {
    private val music = setOf(RideCard.Music)

    @Test
    fun `al arrancar no hay nada a la vista ni para recuperar`() {
        val shelf = CardShelf()
        assertTrue(shelf.shown.isEmpty())
        assertNull(shelf.lastStored(music))
    }

    @Test
    fun `guardar la saca de la vista y se puede recuperar`() {
        val stored = CardShelf().show(RideCard.Music).store(RideCard.Music)
        assertFalse(RideCard.Music in stored.shown)
        assertEquals(RideCard.Music, stored.lastStored(music))
        assertEquals(CardShelf(shown = music), stored.show(RideCard.Music))
    }

    @Test
    fun `no se guarda lo que no estaba a la vista`() {
        assertEquals(CardShelf(), CardShelf().store(RideCard.Music))
        val stored = CardShelf().show(RideCard.Music).store(RideCard.Music)
        assertEquals(stored, stored.store(RideCard.Music))
    }

    @Test
    fun `sin tema cargado no hay nada para recuperar`() {
        assertNull(CardShelf().show(RideCard.Music).store(RideCard.Music).lastStored(emptySet()))
    }
}
