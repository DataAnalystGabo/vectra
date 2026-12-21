package com.vectra.copilot.admin

import android.app.admin.DeviceAdminReceiver
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.vectra.copilot.service.CopilotService

/** Receptor de administrador: Vectra Copilot debe ser dueño del dispositivo (device owner). */
class VectraAdminReceiver : DeviceAdminReceiver()

/**
 * Al arrancar el teléfono nadie verificó todavía que esté en la moto: se cierra por defecto
 * y se enciende la vigilancia, que lo libera sola si está montado.
 * Corre antes del primer desbloqueo (arranque directo), porque con PIN puesto no hay otro momento.
 */
class MountLockBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return
        Log.i("Vectra.MountLock", "Arranque del equipo: se aplica el bloqueo por defecto.")
        val controller = MountLockController(context)
        if (!controller.isEnabled()) return
        controller.lockDown("arranque del equipo")
        if (controller.isReady()) {
            try {
                CopilotService.start(context)
            } catch (e: Exception) {
                Log.e("Vectra.MountLock", "No se pudo encender la vigilancia al arrancar.", e)
            }
        }
    }
}

/**
 * Mantenimiento por adb (solo lo puede enviar el shell, por el permiso DUMP):
 *   am broadcast -n com.vectra.copilot/.admin.MaintenanceReceiver -a com.vectra.copilot.SET_HIDDEN --es pkg <paquete> --ez hidden false
 * Es la vuelta atrás si ocultar algo deja el equipo inestable y la app no se puede abrir.
 */
class MaintenanceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.vectra.copilot.SET_HIDDEN") return
        val pkg = intent.getStringExtra("pkg") ?: return
        val hidden = intent.getBooleanExtra("hidden", false)
        val dpm = context.getSystemService(android.app.admin.DevicePolicyManager::class.java) ?: return
        val admin = android.content.ComponentName(context, VectraAdminReceiver::class.java)
        val ok = try {
            dpm.setApplicationHidden(admin, pkg, hidden)
        } catch (e: Exception) {
            Log.e("Vectra.Maintenance", "Fallo al cambiar $pkg", e)
            false
        }
        Log.i("Vectra.Maintenance", "$pkg oculto=$hidden resultado=$ok")
    }
}
