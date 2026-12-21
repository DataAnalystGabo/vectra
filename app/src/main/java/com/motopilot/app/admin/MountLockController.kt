package com.motopilot.app.admin

import android.app.admin.DevicePolicyManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import java.security.SecureRandom

/**
 * Prototipo del "anclaje a la moto" para un equipo dedicado.
 *
 * Montado  = alimentación externa + intercom conectado -> se quita el PIN y el copiloto opera todo.
 * Desmontado = falta cualquiera de las dos              -> se pone el PIN y se bloquea al instante.
 *
 * Requiere que Vectra Copilot sea dueño del dispositivo (adb shell dpm set-device-owner ...).
 * Ante cualquier duda o error, el equipo queda bloqueado (falla cerrado).
 */
class MountLockController(context: Context) {

    private val app = context.applicationContext
    private val dpm = app.getSystemService(DevicePolicyManager::class.java)
    private val admin = ComponentName(app, MotoPilotAdminReceiver::class.java)
    // Almacenamiento disponible antes del primer desbloqueo: sin esto, tras un reinicio
    // con PIN puesto la app no podría leer el token para quitarlo.
    private val prefs = app.createDeviceProtectedStorageContext().let { de ->
        try {
            // Solo se muda la configuración vieja si la nueva todavía no tiene token:
            // pisarla dejaría guardado un token distinto del que conoce Android.
            val hasToken = de.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(KEY_TOKEN)
            if (!hasToken && isUserUnlocked()) de.moveSharedPreferencesFrom(app, PREFS)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo migrar la configuración del anclaje.", e)
        }
        de.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
    private val handler = Handler(Looper.getMainLooper())
    private var registered = false
    private var powered = false

    private val unlockRunnable = Runnable { if (isMounted()) applyUnlocked() }
    private val lockRunnable = Runnable { if (!isMounted()) lockDown("equipo fuera de la moto") }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // El estado de batería "pegajoso" llega atrasado respecto del aviso de enchufe:
            // se confía en el propio aviso.
            when (intent.action) {
                Intent.ACTION_POWER_CONNECTED -> powered = true
                Intent.ACTION_POWER_DISCONNECTED -> powered = false
                Intent.ACTION_BATTERY_CHANGED -> {
                    val now = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                    if (now == powered) return
                    powered = now
                }
            }
            evaluate(intent.action)
        }
    }

    private fun isUserUnlocked(): Boolean =
        app.getSystemService(UserManager::class.java)?.isUserUnlocked == true

    fun isDeviceOwner(): Boolean = dpm?.isDeviceOwnerApp(app.packageName) == true

    fun pin(): String = prefs.getString(KEY_PIN, "").orEmpty()

    /** Guarda el PIN que se pondrá al desmontar. Solo dígitos, de 4 a 16. */
    fun savePin(value: String): Boolean {
        val clean = value.trim()
        if (!clean.matches(Regex("\\d{4,16}"))) return false
        prefs.edit().putString(KEY_PIN, clean).apply()
        return true
    }

    /** Texto de estado para la pantalla de configuración. */
    fun status(): String = when {
        !isDeviceOwner() -> "Vectra no es dueño del dispositivo"
        !isEnabled() -> "Apagado (equipo sin PIN)"
        pin().isEmpty() -> "Falta definir el PIN"
        activeToken() == null -> "Token inactivo: bloqueá y desbloqueá una vez con el PIN"
        !registered -> "Listo (se activa con el servicio)"
        prefs.getBoolean(KEY_PIN_CLEARED, false) -> "Montado: sin PIN"
        else -> "Desmontado: bloqueado con PIN"
    }

    /** El token puede activarse después (al desbloquear con PIN), así que no se exige acá. */
    fun isReady(): Boolean = isEnabled() && isDeviceOwner() && pin().isNotEmpty()

    /** Apagado por defecto mientras se desarrolla el resto: el equipo queda sin PIN. */
    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    /** Con el anclaje apagado, deja el equipo sin PIN ni pantalla de bloqueo. */
    fun ensureFreeWhenDisabled() {
        if (isEnabled() || !isDeviceOwner()) return
        try {
            val token = activeToken()
            if (token != null) dpm.resetPasswordWithToken(admin, "", token, 0)
            val off = dpm.setKeyguardDisabled(admin, true)
            prefs.edit().putBoolean(KEY_PIN_CLEARED, true).apply()
            Log.i(TAG, "Anclaje apagado: equipo sin PIN, pantalla de bloqueo desactivada=$off")
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo dejar el equipo sin bloqueo.", e)
        }
    }

    fun start() {
        if (registered || !isReady()) {
            Log.i(TAG, "Anclaje no iniciado: ${status()}")
            return
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        powered = readStickyPowered()
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        registered = true
        Log.i(TAG, "Anclaje a la moto activo.")
        evaluate("inicio")
    }

    /** Al detener la vigilancia nadie controla el equipo: se bloquea. */
    fun stop() {
        if (!registered) return
        try {
            app.unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
        registered = false
        handler.removeCallbacks(unlockRunnable)
        handler.removeCallbacks(lockRunnable)
        lockDown("vigilancia detenida")
    }

    private fun evaluate(reason: String?) {
        val intercom = isIntercomConnected()
        Log.i(TAG, "Evaluación ($reason): alimentación=$powered intercom=$intercom")
        if (powered && intercom) {
            handler.removeCallbacks(lockRunnable)
            handler.removeCallbacks(unlockRunnable)
            handler.postDelayed(unlockRunnable, MOUNT_DEBOUNCE_MS)
        } else {
            handler.removeCallbacks(unlockRunnable)
            if (prefs.getBoolean(KEY_PIN_CLEARED, false)) {
                handler.removeCallbacks(lockRunnable)
                handler.postDelayed(lockRunnable, DISMOUNT_DEBOUNCE_MS)
            }
        }
    }

    private fun isMounted(): Boolean = powered && isIntercomConnected()

    private fun readStickyPowered(): Boolean {
        val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }

    private fun isIntercomConnected(): Boolean = try {
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter
        adapter?.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED
    } catch (e: SecurityException) {
        Log.w(TAG, "Sin permiso de Bluetooth: se asume intercom ausente.")
        false
    }

    private fun applyUnlocked() {
        val token = activeToken()
        if (token == null) {
            Log.w(TAG, "Montado, pero el token no está activo: hace falta un desbloqueo con PIN.")
            return
        }
        try {
            val cleared = dpm.resetPasswordWithToken(admin, "", token, 0)
            if (!cleared && isUserUnlocked()) {
                // El token guardado no es el que Android tiene activo: se descarta y se crea otro,
                // que Android activa en el próximo desbloqueo con PIN.
                prefs.edit().remove(KEY_TOKEN).apply()
                activeToken()
                Log.w(TAG, "Token rechazado: se generó uno nuevo, pendiente de un desbloqueo con PIN.")
            }
            val keyguardOff = cleared && dpm.setKeyguardDisabled(admin, true)
            prefs.edit().putBoolean(KEY_PIN_CLEARED, cleared).apply()
            Log.i(TAG, "Montado: PIN quitado=$cleared, pantalla de bloqueo desactivada=$keyguardOff")
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo quitar el PIN.", e)
        }
    }

    /** Pone el PIN y bloquea. Se puede llamar sin haber iniciado la vigilancia (arranque). */
    fun lockDown(reason: String) {
        if (!isDeviceOwner() || !isEnabled()) return
        val pin = pin()
        val token = activeToken()
        var pinSet = false
        try {
            dpm.setKeyguardDisabled(admin, false)
            if (pin.isNotEmpty() && token != null) {
                pinSet = dpm.resetPasswordWithToken(admin, pin, token, 0)
                if (pinSet) prefs.edit().putBoolean(KEY_PIN_CLEARED, false).apply()
            }
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo poner el PIN.", e)
        }
        try {
            dpm.lockNow()
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo bloquear la pantalla.", e)
        }
        Log.i(TAG, "Bloqueo ($reason): PIN puesto=$pinSet")
    }

    /**
     * Token que autoriza a cambiar el PIN. Android solo lo activa solo si el equipo
     * no tiene bloqueo de pantalla en el momento de crearlo.
     */
    private fun activeToken(): ByteArray? {
        if (!isDeviceOwner()) return null
        return try {
            val stored = prefs.getString(KEY_TOKEN, null)?.let { Base64.decode(it, Base64.NO_WRAP) }
            if (stored != null && dpm.isResetPasswordTokenActive(admin)) return stored
            // Antes del primer desbloqueo no se crea nada: reemplazaría al token activo.
            if (!isUserUnlocked()) return null
            val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
            if (!dpm.setResetPasswordToken(admin, fresh)) return null
            prefs.edit().putString(KEY_TOKEN, Base64.encodeToString(fresh, Base64.NO_WRAP)).apply()
            if (dpm.isResetPasswordTokenActive(admin)) fresh else null
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo preparar el token de PIN.", e)
            null
        }
    }

    companion object {
        private const val TAG = "Vectra.MountLock"
        private const val PREFS = "motopilot_mount_lock"
        private const val KEY_PIN = "pin"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_TOKEN = "reset_token"
        private const val KEY_PIN_CLEARED = "pin_cleared"
        private const val MOUNT_DEBOUNCE_MS = 1500L
        private const val DISMOUNT_DEBOUNCE_MS = 2000L
    }
}
