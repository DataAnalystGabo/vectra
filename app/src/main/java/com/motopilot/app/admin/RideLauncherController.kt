package com.motopilot.app.admin

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.app.Activity
import android.app.ActivityManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.Settings
import android.util.Log
import com.motopilot.app.HomeActivity

/** App que aparece en la pantalla de inicio de Vectra Copilot. */
data class DockApp(val label: String, val packageName: String, val installed: Boolean)

/**
 * Convierte el equipo dedicado en un "tablero de moto": Vectra Copilot como pantalla de inicio
 * y las apps que no sirven para manejar, ocultas. Solo actúa si Vectra Copilot es dueño del dispositivo.
 * Todo es reversible con [restoreHiddenApps].
 */
class RideLauncherController(context: Context) {

    private val app = context.applicationContext
    private val dpm = app.getSystemService(DevicePolicyManager::class.java)
    private val admin = ComponentName(app, MotoPilotAdminReceiver::class.java)
    private val prefs = app.getSharedPreferences("motopilot_ride_launcher", Context.MODE_PRIVATE)

    fun isDeviceOwner(): Boolean = dpm?.isDeviceOwnerApp(app.packageName) == true

    fun dockApps(): List<DockApp> = DOCK.map { (label, pkg) -> DockApp(label, pkg, isInstalled(pkg)) }

    fun hiddenCount(): Int = hiddenPackages().size

    fun launch(packageName: String): Boolean = try {
        val intent = app.packageManager.getLaunchIntentForPackage(packageName)
            ?: if (packageName == PKG_DIALER) Intent(Intent.ACTION_DIAL, Uri.parse("tel:")) else null
        if (intent == null) {
            false
        } else {
            app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }
    } catch (e: Exception) {
        Log.w(TAG, "No se pudo abrir $packageName", e)
        false
    }

    /** Vectra Copilot pasa a ser la pantalla de inicio del equipo. */
    fun setAsHome() {
        if (!isDeviceOwner()) return
        try {
            val filter = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            dpm.addPersistentPreferredActivity(admin, filter, ComponentName(app, HomeActivity::class.java))
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo fijar Vectra Copilot como pantalla de inicio.", e)
        }
    }

    /** Oculta toda app con ícono que no esté en la lista de las que se conservan. */
    fun hideExtraApps(): Int {
        if (!isDeviceOwner()) return 0
        val hidden = hiddenPackages().toMutableSet()
        val launchable = app.packageManager
            .queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName }
            .toSet()
        for (pkg in launchable + BACKGROUND_BLOAT) {
            if (pkg in KEEP || pkg == app.packageName || pkg in hidden) continue
            try {
                if (dpm.setApplicationHidden(admin, pkg, true)) hidden += pkg
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo ocultar $pkg", e)
            }
        }
        prefs.edit().putStringSet(KEY_HIDDEN, hidden).apply()
        Log.i(TAG, "Apps ocultas: ${hidden.size} $hidden")
        return hidden.size
    }

    fun restoreHiddenApps() {
        if (!isDeviceOwner()) return
        for (pkg in hiddenPackages()) {
            try {
                dpm.setApplicationHidden(admin, pkg, false)
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo restaurar $pkg", e)
            }
        }
        prefs.edit().remove(KEY_HIDDEN).apply()
        Log.i(TAG, "Apps restauradas.")
    }

    // ---- Modo tablero (quiosco): sin barra de estado, sin Inicio ni Recientes, solo apps permitidas ----

    fun isKioskEnabled(): Boolean = prefs.getBoolean(KEY_KIOSK, true)

    fun setKioskEnabled(enabled: Boolean) = prefs.edit().putBoolean(KEY_KIOSK, enabled).apply()

    /** Aplica o retira el modo tablero sobre la actividad principal. */
    fun applyKiosk(activity: Activity) {
        if (!isDeviceOwner()) return
        try {
            if (isKioskEnabled()) {
                dpm.setLockTaskPackages(admin, KIOSK_PACKAGES.toTypedArray())
                // Solo se deja el menú de apagado (botón de encendido largo).
                dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS)
                dpm.setStatusBarDisabled(admin, true)
                val am = activity.getSystemService(ActivityManager::class.java)
                if (am?.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) activity.startLockTask()
            } else {
                dpm.setStatusBarDisabled(admin, false)
                activity.stopLockTask()
            }
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo aplicar el modo tablero.", e)
        }
    }

    // ---- Lo que antes mostraba la barra de Android ----

    fun batteryPercent(): Int =
        app.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1

    /** Señal del celular de 0 a 4; -1 si no se puede leer. */
    fun signalLevel(): Int = try {
        app.getSystemService(android.telephony.TelephonyManager::class.java)?.signalStrength?.level ?: -1
    } catch (_: Exception) {
        -1
    }

    /** Brillo actual de 0 a 100. */
    fun brightnessPercent(): Int = try {
        Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_BRIGHTNESS) * 100 / 255
    } catch (_: Exception) {
        50
    }

    /** Cambia el brillo en pasos; devuelve el nuevo valor de 0 a 100. */
    fun stepBrightness(deltaPercent: Int): Int {
        val target = (brightnessPercent() + deltaPercent).coerceIn(5, 100)
        if (!isDeviceOwner()) return brightnessPercent()
        try {
            dpm.setSystemSetting(admin, Settings.System.SCREEN_BRIGHTNESS_MODE, "0")
            dpm.setSystemSetting(admin, Settings.System.SCREEN_BRIGHTNESS, (target * 255 / 100).toString())
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo cambiar el brillo.", e)
        }
        return target
    }

    fun openSystemSettings() {
        try {
            app.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo abrir Ajustes.", e)
        }
    }

    private fun hiddenPackages(): Set<String> = prefs.getStringSet(KEY_HIDDEN, emptySet()).orEmpty()

    private fun isInstalled(pkg: String): Boolean = try {
        app.packageManager.getApplicationInfo(pkg, 0).enabled
    } catch (_: Exception) {
        false
    }

    companion object {
        private const val TAG = "Vectra.RideLauncher"
        private const val KEY_HIDDEN = "hidden_packages"
        private const val KEY_KIOSK = "kiosk_enabled"
        const val PKG_MAPS = "com.google.android.apps.maps"
        const val PKG_MUSIC = "com.google.android.apps.youtube.music"
        const val PKG_WHATSAPP = "com.whatsapp"
        const val PKG_DIALER = "com.samsung.android.dialer"

        private val DOCK = listOf(
            "Mapas" to PKG_MAPS,
            "Música" to PKG_MUSIC,
            "WhatsApp" to PKG_WHATSAPP,
            "Teléfono" to PKG_DIALER
        )

        /** Se conservan las del tablero y las necesarias para instalar apps y configurar el equipo. */
        private val KEEP = setOf(
            PKG_MAPS, PKG_MUSIC, PKG_WHATSAPP, PKG_DIALER,
            "com.samsung.android.app.contacts",
            "com.android.settings",
            "com.android.vending",
            "com.android.chrome",
            // Administra el acceso root del equipo: si se oculta, no se puede gestionar.
            "com.topjohnwu.magisk"
        )

        /** Servicios sin ícono que gastan memoria y no aportan nada al manejo. */
        private val BACKGROUND_BLOAT = setOf(
            "com.google.android.googlequicksearchbox",
            "com.facebook.appmanager", "com.facebook.services", "com.facebook.system",
            "com.dti.telefonica",
            "com.samsung.android.app.sharelive",
            "com.samsung.android.app.routines",
            "com.sec.android.daemonapp",
            "com.samsung.android.app.reminder",
            "com.samsung.android.kidsinstaller",
            "com.samsung.android.stickercenter",
            "com.samsung.android.themestore",
            "com.samsung.android.app.watchmanagerstub",
            "com.samsung.android.scloud",
            "com.samsung.android.app.settings.bixby",
            "com.samsung.android.mdx.kit",
            "com.android.bips", "com.android.printspooler",
            "com.google.android.printservice.recommendation",
            "com.google.android.projection.gearhead",
            "com.sec.android.diagmonagent",
            // Segunda pasada: cuenta y nube de Samsung, diagnósticos, mantenimiento y actualizaciones.
            "com.osp.app.signin",
            "com.samsung.android.networkdiagnostic",
            "com.samsung.android.scs",
            "com.samsung.android.scpm",
            "com.samsung.android.lool",
            "com.google.android.apps.turbo",
            "com.samsung.cmh",
            "com.wssyncmldm",
            "com.samsung.android.fmm",
            "com.android.settings.intelligence",
            "com.samsung.android.mapsagent",
            // Pantalla de inicio de Samsung: probado 2026-12-20, el equipo reinicia bien sin ella.
            "com.sec.android.app.launcher"
        )

        /** Apps que pueden abrirse en modo tablero. */
        private val KIOSK_PACKAGES = setOf(
            "com.motopilot.app",
            PKG_MAPS, PKG_MUSIC, PKG_WHATSAPP, PKG_DIALER,
            "com.samsung.android.app.contacts",
            "com.samsung.android.incallui",
            "com.android.settings",
            "com.android.vending",
            "com.android.chrome",
            "com.google.android.gms",
            "com.google.android.permissioncontroller",
            "com.samsung.android.permissioncontroller"
        )
    }
}
