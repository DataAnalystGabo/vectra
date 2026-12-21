package com.motopilot.app

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager

/**
 * Actividad transparente que abre Google Maps POR ENCIMA de la pantalla de bloqueo, sin que el
 * usuario toque el teléfono (clave para usarla en la moto, con el teléfono en el bolsillo).
 *
 * Qué hace: enciende la pantalla, se muestra sobre el keyguard y, si el bloqueo no es seguro
 * (ninguno o "deslizar"), lo descarta solo y lanza la navegación. Con un PIN/patrón seguro Android
 * NO permite saltar el bloqueo (es una garantía del sistema); ahí mostramos el pedido de desbloqueo
 * y Maps arranca al autenticar. Por eso el teléfono de la moto debería usar bloqueo Ninguno o Deslizar.
 */
class MapsLaunchActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        val navUri = intent?.getStringExtra(EXTRA_NAV_URI)
        if (navUri.isNullOrBlank()) {
            finish()
            return
        }

        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked == true) {
            // Bloqueo inseguro (ninguno/deslizar): se descarta solo. Seguro (PIN): pide autenticar.
            keyguard.requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() = launchMapsAndFinish(navUri)
                    override fun onDismissCancelled() = launchMapsAndFinish(navUri)
                    override fun onDismissError() = launchMapsAndFinish(navUri)
                }
            )
        } else {
            launchMapsAndFinish(navUri)
        }
    }

    private fun launchMapsAndFinish(navUri: String) {
        val uri = Uri.parse(navUri)
        val launched = tryStart(
            Intent(Intent.ACTION_VIEW, uri).setPackage(MAPS_PACKAGE)
        ) || tryStart(
            Intent(Intent.ACTION_VIEW, uri)
        ) || tryStart(
            Intent(Intent.ACTION_VIEW, Uri.parse(navUri.substringAfter("q=").let { "geo:0,0?q=$it" }))
        )
        if (!launched) {
            Log.w(TAG, "No se pudo abrir Google Maps desde la pantalla de bloqueo.")
        }
        finish()
    }

    private fun tryStart(intent: Intent): Boolean = try {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        true
    } catch (e: Exception) {
        false
    }

    companion object {
        private const val TAG = "MotoPilot.MapsLaunch"
        private const val MAPS_PACKAGE = "com.google.android.apps.maps"
        const val EXTRA_NAV_URI = "nav_uri"
    }
}
