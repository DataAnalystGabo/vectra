package com.vectra.app.ride

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class RideState(
    /** null sin señal de GPS reciente. */
    val speedKmh: Float? = null,
    val moving: Boolean = false,
    val tripKm: Double = 0.0,
    val fuel: FuelEstimate = FuelEstimate(0, 0.0)
)

/** Velocidad, andando/detenido, kilómetros y autonomía, todo con el GPS del teléfono. */
class RideMonitor(context: Context, private val prefs: RidePrefs) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(LocationManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val motion = MotionDetector()
    private val odometer = Odometer()

    private var started = false
    private var intervalMs = 0L
    private var lastFixAt = 0L
    private var lastActiveAt = SystemClock.elapsedRealtime()
    private var sinceRefuelM = prefs.totalMeters.toDouble()
    private var savedM = sinceRefuelM
    private var tripM = 0.0
    private var simulatedUntil = 0L

    private val _state = MutableStateFlow(RideState(fuel = estimate()))
    val state: StateFlow<RideState> = _state.asStateFlow()

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (SystemClock.elapsedRealtime() < simulatedUntil) return
            if (!location.hasSpeed() || !location.hasAccuracy() || location.accuracy > MAX_ACCURACY_M) return
            val speedError = if (location.hasSpeedAccuracy()) location.speedAccuracyMetersPerSecond else null
            if (!MotionDetector.isReliable(location.speed, speedError)) return
            val now = location.elapsedRealtimeNanos / 1_000_000
            val kmh = location.speed * 3.6f
            val added = odometer.onFix(location.latitude, location.longitude, location.accuracy, kmh, now)
            onSpeed(kmh, added, now)
        }

        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit

        @Deprecated("Android 9 todavía lo llama")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val changed = motion.onTick(now)
            if (changed || (now - lastFixAt > STALE_MS && _state.value.speedKmh != null)) {
                _state.update { it.copy(speedKmh = null, moving = motion.moving) }
            }
            if (motion.moving || isPowered()) lastActiveAt = now
            // Estacionada y sin alimentación, el GPS a pleno se comería la batería.
            request(if (now - lastActiveAt < IDLE_AFTER_MS) FAST_MS else SLOW_MS)
            save()
            handler.postDelayed(this, TICK_MS)
        }
    }

    fun hasPermission(): Boolean =
        app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Se puede llamar de nuevo cuando se concede el permiso. */
    fun start() {
        if (started || !hasPermission()) return
        started = true
        handler.post(tick)
        Log.i(TAG, "Monitor de ruta activo.")
    }

    private fun request(interval: Long) {
        if (interval == intervalMs) return
        try {
            manager?.removeUpdates(listener)
            manager?.requestLocationUpdates(LocationManager.GPS_PROVIDER, interval, 0f, listener, Looper.getMainLooper())
            intervalMs = interval
        } catch (e: SecurityException) {
            Log.w(TAG, "Sin permiso de ubicación.", e)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "El equipo no tiene GPS.", e)
        }
    }

    private fun onSpeed(kmh: Float, addedMeters: Double, now: Long) {
        lastFixAt = SystemClock.elapsedRealtime()
        if (kmh >= MotionDetector.START_KMH) lastActiveAt = lastFixAt
        sinceRefuelM += addedMeters
        tripM += addedMeters
        if (motion.onSpeed(kmh, now)) Log.i(TAG, if (motion.moving) "Andando." else "Detenida.")
        _state.value = RideState(
            // Por debajo de esto el GPS marca velocidad aunque la moto esté quieta.
            speedKmh = if (kmh < 2f) 0f else kmh,
            moving = motion.moving,
            tripKm = tripM / 1000,
            fuel = estimate()
        )
    }

    fun tankFilled() {
        sinceRefuelM = 0.0
        save(force = true)
        refreshFuel()
    }

    fun refreshFuel() = _state.update { it.copy(fuel = estimate()) }

    private fun estimate() = FuelEstimate(prefs.tankRangeKm, sinceRefuelM / 1000)

    private fun save(force: Boolean = false) {
        if (!force && kotlin.math.abs(sinceRefuelM - savedM) < 100) return
        savedM = sinceRefuelM
        prefs.totalMeters = sinceRefuelM.toFloat()
    }

    private fun isPowered(): Boolean =
        (app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0

    /** Solo para probar en el banco (ver MaintenanceReceiver): una velocidad fija unos segundos. */
    fun simulate(kmh: Float, seconds: Int) {
        simulatedUntil = SystemClock.elapsedRealtime() + seconds * 1000L
        repeat(seconds) { i ->
            handler.postDelayed({ onSpeed(kmh, 0.0, SystemClock.elapsedRealtime()) }, i * 1000L)
        }
    }

    private companion object {
        const val TAG = "Vectra.Ride"
        const val MAX_ACCURACY_M = 40f
        const val TICK_MS = 5_000L
        const val STALE_MS = 6_000L
        const val FAST_MS = 1_000L
        const val SLOW_MS = 20_000L
        const val IDLE_AFTER_MS = 300_000L
    }
}
