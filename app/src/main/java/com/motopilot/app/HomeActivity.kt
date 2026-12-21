package com.motopilot.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.os.UserManager
import android.view.View
import android.view.WindowManager
import android.view.WindowInsets
import android.view.WindowInsetsController
import com.motopilot.app.ui.BootSplashView

/**
 * Pantalla de inicio del equipo dedicado. Trae al frente la única instancia de MotoPilot y,
 * en el encendido del teléfono, muestra la pantalla de arranque con su barra de carga.
 *
 * Funciona desde el arranque del teléfono (antes de que Android habilite el almacenamiento),
 * para que se vea esto y no la pantalla de "iniciando" de Android. Por eso corre en un
 * proceso propio y no toca archivos ni preferencias.
 */
class HomeActivity : Activity() {

    private var waitingUnlock = false
    private var launched = false
    private var preview = false
    private var splash: BootSplashView? = null

    /**
     * Canal directo con la app (los avisos comunes de Android tardan segundos durante el
     * arranque): la app avisa que ya está dibujada debajo, invisible; se completa la barra y se
     * le contesta para que aparezca.
     */
    private val appReadyLink = object : ResultReceiver(Handler(Looper.getMainLooper())) {
        override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
            val view = splash ?: return
            // El canal de respuesta es una clase de la app: hay que leerlo con su cargador de clases.
            resultData?.classLoader = this@HomeActivity.classLoader
            @Suppress("DEPRECATION")
            val reply = try {
                resultData?.getParcelable<ResultReceiver>(BootSplashView.KEY_REPLY)
            } catch (e: Exception) {
                android.util.Log.w("MotoPilot.Boot", "No se pudo leer el canal de respuesta.", e)
                null
            }
            android.util.Log.i("MotoPilot.Boot", "App lista; completando la barra.")
            view.complete {
                android.util.Log.i("MotoPilot.Boot", "Barra completa; se muestra la app.")
                reply?.send(0, null)
            }
        }
    }

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = openMotoPilot()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // La ventana ocupa toda la pantalla, también la franja de la cámara: si no, la imagen
        // quedaba más abajo y más chica que el logo fijo del encendido.
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        window.decorView
        hideSystemBars()
        preview = intent?.getBooleanExtra(EXTRA_PREVIEW, false) == true
        val booting = getSystemService(UserManager::class.java)?.isUserUnlocked != true
        if (booting || preview) {
            // Encendido: la misma imagen que el logo fijo, y la barra sigue desde donde la dejó
            // ese logo mientras Android habilita el almacenamiento.
            // La imagen fija gris no se puede fundir desde acá, pero sí oscureciendo la luz de la
            // pantalla: se le avisa al script de arranque, que la baja a negro, y se espera a que
            // termine antes de dibujar. Así el corte del panel ocurre a oscuras.
            if (!preview) {
                try {
                    val dir = createDeviceProtectedStorageContext().cacheDir
                    java.io.File(dir, DRAWN_SIGNAL).delete()
                    val signal = java.io.File(dir, FADE_SIGNAL)
                    signal.delete()
                    signal.writeText("1")
                    Thread.sleep(FADE_OUT_WAIT_MS)
                } catch (_: Exception) {
                }
            }
            // Mismo brillo que las imágenes fijas del encendido (el cargador de arranque usa el
            // máximo). Al aparecer la app, Android vuelve solo al brillo elegido.
            if (!preview) {
                window.attributes = window.attributes.apply {
                    screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL
                }
            }
            splash = BootSplashView(this).also {
                it.startAt(BootSplashView.AFTER_BOOTLOADER)
                it.stage(BootSplashView.AFTER_BOOTLOADER, BootSplashView.WAITING_STORAGE, STORAGE_WAIT_MS)
                setContentView(it)
                if (!preview) {
                    // Primer cuadro dibujado (todavía en negro): ya puede volver la luz.
                    it.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            it.viewTreeObserver.removeOnPreDrawListener(this)
                            it.postDelayed({
                                try {
                                    java.io.File(createDeviceProtectedStorageContext().cacheDir, DRAWN_SIGNAL)
                                        .writeText("1")
                                } catch (_: Exception) {
                                }
                            }, 60L)
                            return true
                        }
                    })
                }
            }
            if (preview) window.decorView.postDelayed({ finish() }, PREVIEW_MS)
        } else {
            // Uso normal (volver a la app): pasa de largo, sin pantalla de arranque.
            setContentView(View(this).apply { setBackgroundColor(Color.BLACK) })
        }
        hideSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    /** Sin barra de estado ni botones de Android: en el arranque solo se ve el nombre. */
    private fun hideSystemBars() {
        window.navigationBarColor = Color.BLACK
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                it.hide(WindowInsets.Type.systemBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        }
    }

    override fun onResume() {
        super.onResume()
        if (preview) return
        if (getSystemService(UserManager::class.java)?.isUserUnlocked == true) {
            openMotoPilot()
        } else if (!waitingUnlock) {
            registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_UNLOCKED))
            waitingUnlock = true
        }
    }

    override fun onStop() {
        super.onStop()
        // La app ya la tapó: se cierra para que el sistema pueda recuperar la memoria de su proceso.
        if (launched) finish()
    }

    override fun onDestroy() {
        if (waitingUnlock) {
            try {
                unregisterReceiver(unlockReceiver)
            } catch (_: Exception) {
            }
        }
        super.onDestroy()
    }

    private fun openMotoPilot() {
        if (launched) return
        splash?.stage(BootSplashView.APP_STARTING, BootSplashView.APP_DRAWING, APP_START_MS)
        startActivity(
            Intent(this, MainActivity::class.java)
                .apply { if (splash != null) putExtra(BootSplashView.EXTRA_SPLASH_LINK, appReadyLink) }
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        )
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        // Queda a la vista, con la barra avanzando, mientras la app carga invisible encima. Cuando
        // la app avisa que está lista se completa la barra, la app se muestra y esta pantalla se
        // cierra (ver onStop).
        launched = true
    }

    private companion object {
        /** Archivo con el que se le pide al script de arranque que oscurezca la pantalla. */
        const val FADE_SIGNAL = "boot_fade"
        /** Archivo con el que se le avisa que la pantalla de carga ya está dibujada. */
        const val DRAWN_SIGNAL = "boot_drawn"
        /** Lo que tarda ese oscurecimiento, con algo de margen. */
        const val FADE_OUT_WAIT_MS = 750L
        /** Solo para revisar la pantalla de arranque sin reiniciar el teléfono. */
        const val EXTRA_PREVIEW = "com.motopilot.app.SPLASH_PREVIEW"
        const val PREVIEW_MS = 12000L
        /** Lo que suele tardar Android en habilitar el almacenamiento desde que aparece esta pantalla. */
        const val STORAGE_WAIT_MS = 7500L
        /** Lo que suele tardar la app en dibujar su primera pantalla. */
        const val APP_START_MS = 2500L
    }
}
