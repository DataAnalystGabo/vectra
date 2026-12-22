package com.vectra.app.admin

import android.app.admin.DeviceAdminReceiver
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.vectra.app.engine.CopilotEngine
import com.vectra.app.ride.MapsGuidance
import com.vectra.app.service.CopilotService
import com.vectra.app.service.WhatsAppListenerService
import com.vectra.app.service.WhatsAppMessage

/** Receptor de administrador: Vectra debe ser dueño del dispositivo (device owner). */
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
 *   am broadcast -n com.vectra.app/.admin.MaintenanceReceiver -a com.vectra.app.SET_HIDDEN --es pkg <paquete> --ez hidden false
 * Es la vuelta atrás si ocultar algo deja el equipo inestable y la app no se puede abrir.
 *
 * También simula situaciones de ruta para probar en el banco (misma restricción):
 *   am broadcast -n com.vectra.app/.admin.MaintenanceReceiver -a com.vectra.app.SIMULATE --ef speed 45 --ei seconds 20
 *   am broadcast -n com.vectra.app/.admin.MaintenanceReceiver -a com.vectra.app.SIMULATE --es sender Mamá --es text "¿Llegás?"
 *   am broadcast -n com.vectra.app/.admin.MaintenanceReceiver -a com.vectra.app.SIMULATE --es say "cuánto falta"
 */
class MaintenanceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "com.vectra.app.SIMULATE") {
            simulate(context, intent)
            return
        }
        if (intent.action != "com.vectra.app.SET_HIDDEN") return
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

    private fun simulate(context: Context, intent: Intent) {
        val engine = CopilotEngine.get(context)
        if (intent.hasExtra("speed")) {
            engine.ride.simulate(intent.getFloatExtra("speed", 0f), intent.getIntExtra("seconds", 15).coerceIn(1, 120))
        }
        if (intent.hasExtra("brain")) engine.showBrain(demo = intent.getStringExtra("brain") == "demo")
        // "350 m|Av. del Libertador|12 min · 8,4 km"; vacío la termina.
        intent.getStringExtra("guide")?.split("|")?.let { parts ->
            if (parts.size < 3) MapsGuidance.onRemoved() else MapsGuidance.simulate(parts[0], parts[1], parts[2])
        }
        // Ruta propia simulada: "lat,lon>lat,lon"; vacío la termina.
        intent.getStringExtra("route")?.let { route ->
            val points = route.split(">").mapNotNull { com.vectra.app.ride.NavText.coordinates(it) }
                .map { com.google.android.gms.maps.model.LatLng(it.first, it.second) }
            if (points.size == 2) engine.navigator.simulate(points[0], points[1], intent.getFloatExtra("pace", 1f))
            else engine.navigator.stop()
        }
        intent.getStringExtra("say")?.let { engine.simulateTranscript(it) }
        val text = intent.getStringExtra("text") ?: return
        engine.allowPromptsWithoutIntercom = true
        val now = System.currentTimeMillis()
        WhatsAppListenerService.accept(
            WhatsAppMessage("sim_$now", intent.getStringExtra("sender") ?: "Mamá", text, now, isPriority = true, chatKey = "sim"),
            announce = true
        )
    }
}
