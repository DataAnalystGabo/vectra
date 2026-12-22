package com.vectra.app.ui

import android.graphics.Color
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.model.FollowMyLocationOptions
import com.google.android.gms.maps.model.MapStyleOptions
import com.google.android.libraries.navigation.ForceNightMode
import com.google.android.libraries.navigation.NavigationView
import com.vectra.app.R

/**
 * El mapa de Google con la ruta marcada, en los colores de Vectra y siguiendo a la moto. Sin nada de
 * la interfaz de Google salvo su logo, que tiene que quedar a la vista. No recibe toques.
 */
@Composable
fun NavMap(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val view = remember { NavigationView(context).also(::configure) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    DisposableEffect(lifecycle) {
        // Al suscribirse, llegan de una los pasos hasta el estado actual de la pantalla.
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_CREATE -> view.onCreate(null)
                Lifecycle.Event.ON_START -> view.onStart()
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                Lifecycle.Event.ON_STOP -> view.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onPause()
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) view.onStop()
            view.onDestroy()
        }
    }
    AndroidView(factory = { view }, modifier = modifier)
}

private fun configure(view: NavigationView) {
    view.setBackgroundColor(Color.rgb(5, 9, 15))
    view.setForceNightMode(ForceNightMode.FORCE_NIGHT)
    view.setHeaderEnabled(false)
    view.setEtaCardEnabled(false)
    view.setTripProgressBarEnabled(false)
    view.setRecenterButtonEnabled(false)
    view.setSpeedLimitIconEnabled(false)
    view.setSpeedometerEnabled(false)
    view.setReportIncidentButtonEnabled(false)
    view.setTrafficIncidentCardsEnabled(false)
    view.setTrafficPromptsEnabled(false)
    view.getMapAsync { map ->
        val styled = map.setMapStyle(MapStyleOptions.loadRawResourceStyle(view.context, R.raw.map_style))
        Log.i("Vectra.Nav", "Mapa listo; estilo aplicado: $styled")
        map.uiSettings.setAllGesturesEnabled(false)
        map.uiSettings.isCompassEnabled = false
        map.isBuildingsEnabled = false
        map.followMyLocation(
            GoogleMap.CameraPerspective.TILTED, FollowMyLocationOptions.builder().setZoomLevel(MAP_ZOOM).build()
        )
    }
}

/** Unas diez cuadras hacia adelante: si la indicación llega tarde, el giro ya está a la vista. */
private const val MAP_ZOOM = 16.3f
