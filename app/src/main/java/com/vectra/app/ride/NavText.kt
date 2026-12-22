package com.vectra.app.ride

import java.util.Locale
import kotlin.math.roundToInt

/** Cómo se escriben distancias y tiempos de la navegación propia. Sin Android, para poder probarlo. */
object NavText {
    /** Redondeado como lo diría un copiloto: "350 m", "80 m", "1,2 km", "24 km". */
    fun distance(meters: Int): String = when {
        meters < 0 -> ""
        meters < 100 -> "${(meters / 10f).roundToInt() * 10} m"
        meters < 975 -> "${(meters / 50f).roundToInt() * 50} m"
        meters < 9_950 -> String.format(Locale.US, "%.1f km", meters / 1000f).replace('.', ',')
        else -> "${(meters / 1000f).roundToInt()} km"
    }

    fun duration(seconds: Int): String {
        val minutes = (seconds / 60f).roundToInt().coerceAtLeast(1)
        return if (minutes < 60) "$minutes min" else listOf("${minutes / 60} h", "${minutes % 60} min".takeIf { minutes % 60 > 0 })
            .filterNotNull().joinToString(" ")
    }

    /** "-34.60,-58.38" tal como lo arma Vectra; null si es una dirección. */
    fun coordinates(query: String): Pair<Double, Double>? {
        val parts = query.split(",").map { it.trim().toDoubleOrNull() ?: return null }
        if (parts.size != 2 || parts[0] !in -90.0..90.0 || parts[1] !in -180.0..180.0) return null
        return parts[0] to parts[1]
    }
}
