package com.motopilot.app.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class NearbyPlace(val name: String, val lat: Double, val lon: Double, val distanceMeters: Int) {

    /** Distancia para decir en voz alta: "350 metros" o "1,2 kilómetros". */
    fun spokenDistance(): String =
        if (distanceMeters < 1000) {
            "${((distanceMeters + 25) / 50 * 50).coerceAtLeast(50)} metros"
        } else {
            String.format(Locale("es"), "%.1f kilómetros", distanceMeters / 1000f)
        }
}

/**
 * PRUEBA: busca lugares cercanos por categoría para leerlos por voz y elegir uno.
 *
 * Google Maps no le pasa sus resultados a otras apps, así que la lista sale de OpenStreetMap
 * (servicio público Nominatim, sin clave). Para eso la ubicación del teléfono viaja a ese servicio.
 */
class NearbyPlacesFinder(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Devuelve hasta [limit] lugares ordenados por cercanía, o null si no hay ubicación o red.
     * [amenity] es la categoría de OpenStreetMap (por ejemplo "pharmacy"). Responde en el hilo principal.
     */
    fun findNearby(amenity: String, limit: Int = 3, onResult: (List<NearbyPlace>?) -> Unit) {
        Thread {
            val places = try {
                val here = currentLocation()
                if (here == null) {
                    Log.w(TAG, "Sin ubicación para buscar $amenity.")
                    null
                } else {
                    query(amenity, here).take(limit)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Falló la búsqueda de $amenity.", e)
                null
            }
            mainHandler.post { onResult(places) }
        }.start()
    }

    private fun hasPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            appContext.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @Suppress("MissingPermission")
    private fun currentLocation(): Location? {
        if (!hasPermission()) {
            Log.w(TAG, "Falta el permiso de ubicación.")
            return null
        }
        val manager = appContext.getSystemService(LocationManager::class.java) ?: return null
        val known = manager.getProviders(true).mapNotNull {
            try {
                manager.getLastKnownLocation(it)
            } catch (_: Exception) {
                null
            }
        }
        val newest = known.maxByOrNull { it.elapsedRealtimeNanos }
        val ageMs = newest?.let { (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000 }
        if (newest != null && ageMs != null && ageMs < FRESH_MS) return newest

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val provider = listOf("fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
                .firstOrNull { manager.isProviderEnabled(it) }
            if (provider != null) {
                val latch = CountDownLatch(1)
                var fresh: Location? = null
                manager.getCurrentLocation(provider, null, appContext.mainExecutor) {
                    fresh = it
                    latch.countDown()
                }
                latch.await(LOCATION_WAIT_MS, TimeUnit.MILLISECONDS)
                fresh?.let { return it }
            }
        }
        return newest
    }

    /**
     * Busca en un recuadro chico alrededor de la ubicación y lo agranda si encuentra menos de
     * tres. El servicio no ordena por cercanía, así que se ordena acá.
     */
    private fun query(amenity: String, here: Location): List<NearbyPlace> {
        var found = emptyList<NearbyPlace>()
        for ((attempt, halfBox) in BOX_STEPS_DEG.withIndex()) {
            // El servicio pide no pasar de una consulta por segundo.
            if (attempt > 0) Thread.sleep(1_100L)
            found = queryBox(amenity, here, halfBox)
            Log.i(TAG, "Búsqueda de $amenity (recuadro $halfBox): ${found.size} resultados.")
            if (found.size >= 3) break
        }
        return found
    }

    private fun queryBox(amenity: String, here: Location, halfBox: Double): List<NearbyPlace> {
        val lonHalf = halfBox / Math.cos(Math.toRadians(here.latitude)).coerceAtLeast(0.2)
        val url = "$ENDPOINT?amenity=$amenity&format=jsonv2&limit=40&bounded=1&addressdetails=1" +
            "&viewbox=${here.longitude - lonHalf},${here.latitude + halfBox}," +
            "${here.longitude + lonHalf},${here.latitude - halfBox}"
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 8_000
            // El servicio rechaza clientes sin identificar.
            setRequestProperty("User-Agent", appContext.packageName)
            setRequestProperty("Accept-Language", "es")
        }
        try {
            val items = JSONArray(connection.inputStream.bufferedReader().use { it.readText() })
            val result = ArrayList<NearbyPlace>()
            val distance = FloatArray(1)
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val lat = item.optString("lat").toDoubleOrNull() ?: continue
                val lon = item.optString("lon").toDoubleOrNull() ?: continue
                val road = item.optJSONObject("address")?.optString("road").orEmpty()
                val name = item.optString("name").ifBlank {
                    if (road.isBlank()) "Sin nombre" else "Sin nombre, en $road"
                }
                Location.distanceBetween(here.latitude, here.longitude, lat, lon, distance)
                result += NearbyPlace(name, lat, lon, distance[0].toInt())
            }
            return result.sortedBy { it.distanceMeters }
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val TAG = "MotoPilot.Nearby"
        const val ENDPOINT = "https://nominatim.openstreetmap.org/search"
        /** Medio lado del recuadro, en grados: unos 1,3 km, 4,5 km y 13 km. */
        val BOX_STEPS_DEG = listOf(0.012, 0.04, 0.12)
        const val FRESH_MS = 120_000L
        const val LOCATION_WAIT_MS = 6_000L
    }
}
