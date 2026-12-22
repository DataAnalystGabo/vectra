package com.vectra.app.ride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NavTextTest {
    @Test
    fun `las distancias se redondean y se vuelven a entender`() {
        assertEquals("0 m", NavText.distance(3))
        assertEquals("80 m", NavText.distance(82))
        assertEquals("350 m", NavText.distance(361))
        assertEquals("950 m", NavText.distance(974))
        assertEquals("1,0 km", NavText.distance(975))
        assertEquals("8,4 km", NavText.distance(8_431))
        assertEquals("24 km", NavText.distance(24_300))
        assertEquals(8_400, GuidanceParser.meters(NavText.distance(8_431)))
    }

    @Test
    fun `las duraciones pasan a horas`() {
        assertEquals("1 min", NavText.duration(10))
        assertEquals("12 min", NavText.duration(725))
        assertEquals("1 h", NavText.duration(3_600))
        assertEquals("1 h 5 min", NavText.duration(3_900))
    }

    @Test
    fun `una direccion con coma no es una coordenada`() {
        assertEquals(-34.6 to -58.38, NavText.coordinates("-34.6, -58.38"))
        assertNull(NavText.coordinates("Corrientes 1000, Buenos Aires"))
        assertNull(NavText.coordinates("120.0,10.0"))
    }
}
