package com.vectra.app.media

import android.content.Context
import android.app.KeyguardManager
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.vectra.app.MapsLaunchActivity

/**
 * Lanza navegación o búsqueda en Google Maps mediante los intents oficiales de Android.
 *
 * Límite del enfoque: Vectra solo puede INICIAR la navegación; Google Maps no expone a otras
 * apps su estado (ETA, próxima esquina, ruta elegida). Es "disparar y confiar": mandamos a Maps
 * al mejor resultado cercano y confirmamos por voz, sin poder leer qué eligió.
 *
 * Las direcciones de "casa" y "trabajo" las configura el usuario una vez en Ajustes y se guardan
 * localmente (nunca salen del teléfono salvo hacia la propia Google Maps al navegar).
 */
class MapsNavigationHelper(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val keyguardManager =
        appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager

    /** Navegación dentro de Vectra; devuelve false si no está disponible (ver VectraNavigator). */
    var ownNavigation: ((query: String, expectedMeters: Int?, onFailed: () -> Unit) -> Boolean)? = null

    fun homeAddress(): String? = prefs.getString(PREF_HOME, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun workAddress(): String? = prefs.getString(PREF_WORK, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun saveHomeAddress(address: String) {
        prefs.edit().putString(PREF_HOME, address.trim()).apply()
    }

    fun saveWorkAddress(address: String) {
        prefs.edit().putString(PREF_WORK, address.trim()).apply()
    }

    /**
     * Solo un bloqueo SEGURO (PIN/patrón) activo impide el arranque hands-free: ese no se puede
     * saltar por diseño de Android. Con bloqueo inseguro (ninguno/deslizar) o pantalla apagada,
     * [MapsLaunchActivity] resuelve la apertura sobre el bloqueo, así que no está "bloqueado".
     */
    fun isHandsFreeBlocked(): Boolean =
        keyguardManager?.isKeyguardLocked == true && keyguardManager?.isDeviceSecure == true

    /**
     * Inicia la navegación al mejor resultado cercano para [query]. Lanza SIEMPRE a través de
     * [MapsLaunchActivity], que enciende la pantalla y abre Maps por encima del bloqueo, en lugar
     * de un startActivity directo que Android diferiría hasta que el usuario desbloquee.
     */
    fun navigate(query: String, expectedMeters: Int? = null): Boolean =
        ownNavigation?.invoke(query, expectedMeters) { navigateWithMaps(query) } == true || navigateWithMaps(query)

    /** Solo con la navegación propia; false si hay que seguir con la app Google Maps. */
    fun navigateInside(query: String, expectedMeters: Int?, onFailed: () -> Unit): Boolean =
        ownNavigation?.invoke(query, expectedMeters, onFailed) == true

    private fun navigateWithMaps(query: String): Boolean {
        val navUri = "google.navigation:q=${Uri.encode(query)}"
        return try {
            val launcher = Intent(appContext, MapsLaunchActivity::class.java)
                .putExtra(MapsLaunchActivity.EXTRA_NAV_URI, navUri)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(launcher)
            true
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo iniciar MapsLaunchActivity; intento directo.", e)
            if (launch(Intent(Intent.ACTION_VIEW, Uri.parse(navUri)).setPackage(MAPS_PACKAGE))) return true
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(query)}")))
        }
    }

    /** Abre Google Maps con la lista de resultados de [query] cerca de la ubicación actual. */
    fun searchInMaps(query: String): Boolean =
        launch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(query)}")).setPackage(MAPS_PACKAGE))

    /** Abre Google Maps sin destino. */
    fun openMaps(): Boolean {
        val intent = appContext.packageManager.getLaunchIntentForPackage(MAPS_PACKAGE) ?: return false
        return launch(intent)
    }

    private fun launch(intent: Intent): Boolean = try {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(intent)
        Log.i(TAG, "Maps lanzado: ${intent.data}")
        true
    } catch (e: Exception) {
        Log.w(TAG, "No se pudo lanzar Maps con ${intent.data}", e)
        false
    }

    companion object {
        private const val TAG = "Vectra.Maps"
        private const val MAPS_PACKAGE = "com.google.android.apps.maps"
        private const val PREFS_NAME = "vectra_prefs"
        private const val PREF_HOME = "maps_home_address"
        private const val PREF_WORK = "maps_work_address"
    }
}
