package com.vectra.app.ride

import com.vectra.app.service.MapsResult
import org.junit.Assert.assertEquals
import org.junit.Test

class MapsResultTest {
    @Test
    fun `la distancia se muestra corta`() {
        assertEquals("Slapak · 130 m", MapsResult("Slapak", "130.0 metros", null, null).short())
        assertEquals("Farma · 1,4 km", MapsResult("Farma", "1.4 km", null, null).short())
    }
}
