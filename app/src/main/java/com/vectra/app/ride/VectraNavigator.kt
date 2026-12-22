package com.vectra.app.ride

import android.app.Activity
import android.app.Application
import android.location.Geocoder
import android.location.Location
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.maps.model.LatLng
import com.google.android.libraries.mapsplatform.turnbyturn.model.NavInfo
import com.google.android.libraries.mapsplatform.turnbyturn.model.NavState
import com.google.android.libraries.navigation.AlternateRoutesStrategy
import com.google.android.libraries.navigation.NavigationApi
import com.google.android.libraries.navigation.NavigationUpdatesOptions
import com.google.android.libraries.navigation.Navigator
import com.google.android.libraries.navigation.RoutingOptions
import com.google.android.libraries.navigation.SimulationOptions
import com.google.android.libraries.navigation.Waypoint
import com.vectra.app.service.NavUpdatesService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Navegación propia con el Navigation SDK de Google: la misma ruta, tránsito y voz de Google, con el
 * mapa dentro de Vectra. Publica la maniobra en [MapsGuidance], como si la dijera Google Maps, y ante
 * cualquier problema avisa para que siga Google Maps. Usar desde el hilo principal.
 */
class VectraNavigator(
    private val app: Application,
    private val prefs: RidePrefs,
    /** Ubicación actual; bloquea, se llama fuera del hilo principal. */
    private val locate: () -> Location?
) {
    private val handler = Handler(Looper.getMainLooper())
    private var navigator: Navigator? = null
    /** Cambia con cada pedido: una respuesta atrasada de un destino anterior no cuenta. */
    private var request = 0

    private val _active = MutableStateFlow(false)
    /** Hay una ruta propia en curso: se puede mostrar el mapa. */
    val active: StateFlow<Boolean> = _active.asStateFlow()

    init {
        current = this
    }

    fun isEnabled(): Boolean = prefs.ownNavigation && NavigationApi.areTermsAccepted(app)

    /** Google exige que quien usa el equipo acepte sus condiciones una vez, antes de la primera ruta. */
    fun askTerms(activity: Activity) {
        if (!prefs.ownNavigation || NavigationApi.areTermsAccepted(app)) return
        NavigationApi.showTermsAndConditionsDialog(activity, "Vectra", "Navegación de Google") { accepted ->
            Log.i(TAG, "Condiciones de Google aceptadas: $accepted")
        }
    }

    /**
     * Va a [query] (dirección o "lat,lon"). [expectedMeters], si se conoce, descarta una dirección
     * homónima en otro lado. Devuelve false si la navegación propia no está disponible; si falla
     * después, llama a [onFailed].
     */
    fun navigate(query: String, expectedMeters: Int?, onFailed: () -> Unit): Boolean {
        if (!isEnabled()) return false
        val id = ++request
        Thread {
            val target = try {
                resolve(query, expectedMeters)
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo ubicar el destino.", e)
                null
            }
            handler.post {
                if (id != request) return@post
                if (target == null) {
                    Log.w(TAG, "Destino sin ubicar; sigue Google Maps.")
                    onFailed()
                } else {
                    start(target, id, from = null, speed = 1f, onFailed)
                }
            }
        }.start()
        return true
    }

    /** Solo para el banco: recorre una ruta entre dos puntos sin moverse. */
    fun simulate(from: LatLng, to: LatLng, speed: Float) =
        start(to, ++request, from, speed) { Log.w(TAG, "Falló la ruta de prueba.") }

    private fun resolve(query: String, expectedMeters: Int?): LatLng? {
        NavText.coordinates(query)?.let { (lat, lon) -> return LatLng(lat, lon) }
        val here = locate() ?: return null
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(app, Locale("es", "AR"))
        val distance = FloatArray(1)
        // Primero cerca (unos 40 km) y después lejos: hay calles con el mismo nombre en cada ciudad.
        for (box in doubleArrayOf(0.4, 3.0)) {
            @Suppress("DEPRECATION")
            val found = geocoder.getFromLocationName(
                query, 5, here.latitude - box, here.longitude - box, here.latitude + box, here.longitude + box
            ).orEmpty().map {
                Location.distanceBetween(here.latitude, here.longitude, it.latitude, it.longitude, distance)
                it to distance[0]
            }
            val nearest = found.minByOrNull { it.second } ?: continue
            // En línea recta nunca puede quedar más lejos que por la calle.
            if (expectedMeters != null && nearest.second > expectedMeters * 1.2f + 300) return null
            return LatLng(nearest.first.latitude, nearest.first.longitude)
        }
        return null
    }

    private fun withNavigator(onReady: (Navigator) -> Unit, onError: (Int) -> Unit) {
        navigator?.let { return onReady(it) }
        NavigationApi.getNavigator(app, object : NavigationApi.NavigatorListener {
            override fun onNavigatorReady(ready: Navigator) {
                if (navigator == null) {
                    navigator = ready
                    ready.setAudioGuidance(Navigator.AudioGuidance.VOICE_ALERTS_AND_GUIDANCE)
                    ready.setHeadsUpNotificationEnabled(false)
                    ready.addArrivalListener { event ->
                        if (event.isFinalDestination) handler.postDelayed(arrived, ARRIVAL_SHOWN_MS)
                    }
                    ready.registerServiceForNavUpdates(
                        app.packageName, NavUpdatesService::class.java.name,
                        NavigationUpdatesOptions.builder()
                            .setNumNextStepsToPreview(1)
                            .setGeneratedStepImagesType(NavigationUpdatesOptions.GeneratedStepImagesType.BITMAP)
                            .setDisplayMetrics(app.resources.displayMetrics)
                            .build()
                    )
                }
                onReady(ready)
            }

            override fun onError(code: Int) = onError(code)
        })
    }

    private val arrived = Runnable { stop() }

    private fun start(target: LatLng, id: Int, from: LatLng?, speed: Float, onFailed: () -> Unit) {
        withNavigator(onReady = { nav ->
            if (id != request) return@withNavigator
            handler.removeCallbacks(arrived)
            nav.simulator.unsetUserLocation()
            if (from != null) nav.simulator.setUserLocation(from)
            val waypoint = Waypoint.builder().setLatLng(target.latitude, target.longitude).build()
            val options = RoutingOptions().travelMode(RoutingOptions.TravelMode.TWO_WHEELER)
                .alternateRoutesStrategy(AlternateRoutesStrategy.SHOW_NONE)
            nav.setDestination(waypoint, options).setOnResultListener { status ->
                if (id != request) return@setOnResultListener
                Log.i(TAG, "Ruta: $status")
                if (status != Navigator.RouteStatus.OK) {
                    finish()
                    onFailed()
                    return@setOnResultListener
                }
                MapsGuidance.takeOver(::stop)
                nav.startGuidance()
                if (from != null) {
                    nav.simulator.simulateLocationsAlongExistingRoute(SimulationOptions().speedMultiplier(speed))
                }
                _active.value = true
            }
        }, onError = { code ->
            // 1: clave no autorizada; 2: condiciones sin aceptar; 3: sin red; 4: sin permiso de ubicación.
            Log.w(TAG, "El SDK de navegación no arrancó (código $code).")
            if (id == request) onFailed()
        })
    }

    fun stop() {
        request++
        finish()
    }

    private fun finish() {
        handler.removeCallbacks(arrived)
        navigator?.let {
            it.stopGuidance()
            it.clearDestinations()
            it.simulator.unsetUserLocation()
        }
        _active.value = false
        MapsGuidance.release()
    }

    fun onNavInfo(info: NavInfo) {
        if (!_active.value) return
        val step = info.currentStep
        val rerouting = info.navState == NavState.REROUTING
        if (!rerouting && step == null) return
        val meters = info.distanceToCurrentStepMeters
        val left = info.timeToFinalDestinationSeconds
        MapsGuidance.publish(
            app,
            Guidance(
                distanceText = if (rerouting || meters == null) "" else NavText.distance(meters),
                distanceMeters = meters.takeIf { !rerouting },
                instruction = when {
                    rerouting -> "Recalculando"
                    else -> step?.simpleRoadName?.takeIf { it.isNotBlank() } ?: step?.fullInstructionText.orEmpty()
                },
                remainingTime = left?.let(NavText::duration).orEmpty(),
                remainingDistance = info.distanceToFinalDestinationMeters?.let(NavText::distance).orEmpty(),
                arrival = left?.let {
                    SimpleDateFormat("HH:mm", Locale.US).format(Date(System.currentTimeMillis() + it * 1000L))
                }.orEmpty(),
                arrow = step?.maneuverBitmap.takeIf { !rerouting },
                updatedAt = SystemClock.elapsedRealtime()
            )
        )
    }

    companion object {
        private const val TAG = "Vectra.Nav"
        private const val ARRIVAL_SHOWN_MS = 15_000L

        /** El del motor, para el servicio que recibe las novedades. */
        var current: VectraNavigator? = null
            private set
    }
}
