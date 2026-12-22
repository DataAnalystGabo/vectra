package com.vectra.app.ride

import com.vectra.app.service.WhatsAppListenerService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RideLogicTest {

    @Test
    fun parsesRealMapsNotification() {
        // Copiado de Maps 26.50 en el equipo, con los espacios especiales que usa Google.
        val g = GuidanceParser.parse("250\u00A0m", "Leonardo Rosales", "1\u00A0h 7\u00A0min · 31\u00A0km · Llegada: 11:29")
        assertEquals(250, g.distanceMeters)
        assertEquals("250 m", g.distanceText)
        assertEquals("Leonardo Rosales", g.instruction)
        assertEquals("1 h 7 min", g.remainingTime)
        assertEquals("31 km", g.remainingDistance)
        assertEquals("11:29", g.arrival)
    }

    @Test
    fun keepsTextWhenThereIsNoDistance() {
        val g = GuidanceParser.parse("Recalculando…", null, null)
        assertNull(g.distanceMeters)
        assertEquals("Recalculando…", g.instruction)
        assertEquals(1200, GuidanceParser.meters("1,2 km"))
        assertEquals(1200, GuidanceParser.meters("1.2 km"))
        assertNull(GuidanceParser.meters("Ruta 210"))
    }

    @Test
    fun staysQuietNearTurns() {
        assertTrue(GuidanceParser.isNearTurn(150, 60f))
        assertFalse(GuidanceParser.isNearTurn(400, 60f))
        assertFalse(GuidanceParser.isNearTurn(150, 0f))
        assertFalse(GuidanceParser.isNearTurn(null, 90f))
    }

    @Test
    fun motionIgnoresNoiseAndBriefStops() {
        val m = MotionDetector()
        assertFalse(m.onSpeed(15f, 0)); assertFalse(m.onSpeed(3f, 1000)); assertFalse(m.onSpeed(15f, 2000))
        assertFalse(m.moving)
        assertTrue(m.onSpeed(15f, 4000)); assertTrue(m.moving)
        m.onSpeed(0f, 5000); m.onSpeed(20f, 7000); m.onSpeed(0f, 8000)
        assertTrue(m.moving)
        assertTrue(m.onSpeed(0f, 12_000)); assertFalse(m.moving)
    }

    @Test
    fun rejectsIndoorGpsSpeeds() {
        // Medido con el equipo quieto sobre un escritorio.
        assertFalse(MotionDetector.isReliable(9.72f, 4.3f))
        assertFalse(MotionDetector.isReliable(5.94f, 4.1f))
        assertTrue(MotionDetector.isReliable(0.1f, 0.6f))
        assertTrue(MotionDetector.isReliable(27f, 2.5f))
    }

    @Test
    fun motionSurvivesTunnelButNotForever() {
        val m = MotionDetector()
        m.onSpeed(50f, 0); m.onSpeed(50f, 2000)
        assertFalse(m.onTick(60_000)); assertTrue(m.moving)
        assertTrue(m.onTick(123_000)); assertFalse(m.moving)
    }

    @Test
    fun odometerCountsRidingNotJitter() {
        val o = Odometer()
        var total = 0.0
        // 36 km/h hacia el norte: 10 m por segundo.
        for (i in 0..100) total += o.onFix(-34.8 + i * 10 / 111_195.0, -58.4, 5f, 36f, i * 1000L)
        assertEquals(1000.0, total, 5.0)
        var idle = 0.0
        for (i in 1..50) idle += o.onFix(-34.79 + (i % 2) * 0.00005, -58.4, 8f, 0.5f, 100_000L + i * 1000)
        assertEquals(0.0, idle, 0.0)
        assertEquals("salto imposible", 0.0, o.onFix(-33.0, -58.4, 5f, 60f, 151_000), 0.0)
    }

    @Test
    fun fuelWarnsBeforeReserve() {
        assertFalse(FuelEstimate(0, 500.0).low)
        assertFalse(FuelEstimate(250, 200.0).low)
        assertTrue(FuelEstimate(250, 211.0).low)
        assertTrue("tanque chico: avisa al cuarto", FuelEstimate(100, 76.0).low)
        assertEquals(0, FuelEstimate(250, 300.0).remainingKm)
    }

    @Test
    fun priorityMatchesWholeWords() {
        val names = listOf("Mamá", "Casa")
        assertTrue(WhatsAppListenerService.isPriorityContact("mama ❤️", names))
        assertFalse(WhatsAppListenerService.isPriorityContact("Casandra", names))
    }
}
