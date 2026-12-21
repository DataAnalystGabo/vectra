package com.motopilot.app.admin

import android.app.admin.DeviceAdminReceiver
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.motopilot.app.service.CopilotService

/** Receptor de administrador: MotoPilot debe ser dueño del dispositivo (device owner). */
class MotoPilotAdminReceiver : DeviceAdminReceiver()

/**
 * Al arrancar el teléfono nadie verificó todavía que esté en la moto: se cierra por defecto
 * y se enciende la vigilancia, que lo libera sola si está montado.
 * Corre antes del primer desbloqueo (arranque directo), porque con PIN puesto no hay otro momento.
 */
class MountLockBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return
        Log.i("MotoPilot.MountLock", "Arranque del equipo: se aplica el bloqueo por defecto.")
        val controller = MountLockController(context)
        if (!controller.isEnabled()) return
        controller.lockDown("arranque del equipo")
        if (controller.isReady()) {
            try {
                CopilotService.start(context)
            } catch (e: Exception) {
                Log.e("MotoPilot.MountLock", "No se pudo encender la vigilancia al arrancar.", e)
            }
        }
    }
}

/**
 * Mantenimiento por adb (solo lo puede enviar el shell, por el permiso DUMP):
 *   am broadcast -n com.motopilot.app/.admin.MaintenanceReceiver -a com.motopilot.app.SET_HIDDEN --es pkg <paquete> --ez hidden false
 * Es la vuelta atrás si ocultar algo deja el equipo inestable y la app no se puede abrir.
 */
class MaintenanceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.motopilot.app.SET_HIDDEN") return
        val pkg = intent.getStringExtra("pkg") ?: return
        val hidden = intent.getBooleanExtra("hidden", false)
        val dpm = context.getSystemService(android.app.admin.DevicePolicyManager::class.java) ?: return
        val admin = android.content.ComponentName(context, MotoPilotAdminReceiver::class.java)
        val ok = try {
            dpm.setApplicationHidden(admin, pkg, hidden)
        } catch (e: Exception) {
            Log.e("MotoPilot.Maintenance", "Fallo al cambiar $pkg", e)
            false
        }
        Log.i("MotoPilot.Maintenance", "$pkg oculto=$hidden resultado=$ok")
    }
}
