package com.vectra.app.ride

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Decide si la moto está andando. Con margen, para que no cambie en cada semáforo o por ruido del GPS. */
class MotionDetector {
    var moving = false
        private set
    private var candidateSince = -1L
    private var lastFixAt = -1L

    /** Devuelve true si el estado cambió. */
    fun onSpeed(kmh: Float, nowMs: Long): Boolean {
        lastFixAt = nowMs
        val against = if (moving) kmh <= STOP_KMH else kmh >= START_KMH
        if (!against) {
            candidateSince = -1L
            return false
        }
        if (candidateSince < 0) candidateSince = nowMs
        if (nowMs - candidateSince < if (moving) STOP_HOLD_MS else START_HOLD_MS) return false
        moving = !moving
        candidateSince = -1L
        return true
    }

    /** Sin señal (túnel) se conserva el estado un rato; después se da por detenida. */
    fun onTick(nowMs: Long): Boolean {
        if (!moving || nowMs - lastFixAt < LOST_FIX_MS) return false
        moving = false
        candidateSince = -1L
        return true
    }

    companion object {
        const val START_KMH = 10f
        const val STOP_KMH = 4f
        const val START_HOLD_MS = 2_000L
        const val STOP_HOLD_MS = 4_000L
        const val LOST_FIX_MS = 120_000L

        /**
         * Bajo techo el GPS inventa velocidades (se midieron 35 km/h con el equipo quieto), pero
         * avisa que su error es grande. Se aceptan solo lecturas con error chico o muy menor que
         * la propia velocidad. En metros por segundo.
         */
        fun isReliable(speed: Float, speedError: Float?): Boolean =
            speedError == null || speedError <= 1.5f || speedError * 4 <= speed
    }
}

/** Suma distancia entre posiciones confiables, sin contar el temblor del GPS con la moto quieta. */
class Odometer {
    private var lat = 0.0
    private var lon = 0.0
    private var at = -1L

    /** Metros a sumar por esta posición. */
    fun onFix(newLat: Double, newLon: Double, accuracyM: Float, kmh: Float, nowMs: Long): Double {
        if (accuracyM > MAX_ACCURACY_M) return 0.0
        val previousAt = at
        val step = if (previousAt < 0) 0.0 else meters(lat, lon, newLat, newLon)
        val elapsed = nowMs - previousAt
        // Quieta: el punto de partida acompaña, así al arrancar no se suma lo que "caminó" el GPS.
        val counts = previousAt >= 0 && kmh >= MIN_KMH && elapsed in 1..MAX_GAP_MS &&
            step / (elapsed / 1000.0) * 3.6 <= MAX_KMH
        lat = newLat
        lon = newLon
        at = nowMs
        return if (counts) step else 0.0
    }

    companion object {
        private const val MAX_ACCURACY_M = 30f
        private const val MIN_KMH = 4f
        private const val MAX_KMH = 220.0
        private const val MAX_GAP_MS = 300_000L

        fun meters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2).pow(2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
            return 2 * 6_371_000.0 * asin(min(1.0, sqrt(a)))
        }
    }
}

/** Autonomía estimada: lo que rinde el tanque lleno menos lo andado desde la última carga. */
data class FuelEstimate(val rangeKm: Int, val sinceRefuelKm: Double) {
    val configured: Boolean get() = rangeKm > 0
    val remainingKm: Int get() = (rangeKm - sinceRefuelKm).toInt().coerceAtLeast(0)
    val low: Boolean get() = configured && remainingKm <= min(40, rangeKm / 4)

    fun spoken(): String = when {
        !configured -> "Todavía no configuraste cuánto rinde el tanque."
        remainingKm == 0 -> "Según mis cuentas ya estás en reserva."
        else -> "Te quedan unos $remainingKm kilómetros de nafta."
    }
}
