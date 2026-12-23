package com.vectra.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SongTextTest {
    private fun check(expected: String, text: String) = assertEquals(expected, text.capitalizeWords())

    @Test
    fun `cada palabra empieza en mayuscula y sigue en minuscula`() {
        check("Kendo Kaponi", "KENDO KAPONI")
        check("Pablo Chill-E", "pablo chill-e")
        check("Ángel (En Vivo) · 2013", "ÁNGEL (en vivo) · 2013")
        check("Don't Stop", "DON'T STOP")
        check("Data", "DATA")
        check("", "")
    }

    @Test
    fun `los conectores van en minuscula salvo al empezar`() {
        check("Tainy, Bad Bunny y Julieta Venegas", "Tainy, Bad Bunny y Julieta Venegas")
        check("Zion, Lennox y Yomo", "ZION, LENNOX Y YOMO")
        check("La Fórmula", "la fórmula")
        check("Los Reyes de la Calle", "Los Reyes De La Calle")
        check("Bersuit, La Renga", "bersuit, la renga")
        check("Héctor \"El Father\"", "Héctor \"El Father\"")
    }

    @Test
    fun `las siglas y los nombres con mayusculas propias se respetan`() {
        check("DJ Snake", "DJ Snake")
        check("DJ Snake", "DJ SNAKE")
        check("Munu TJ", "Munu TJ")
        check("AC/DC", "AC/DC")
        check("MGMT", "MGMT")
        check("Paul McCartney", "Paul McCartney")
        check("Mr Vegas", "MR VEGAS")
    }
}
