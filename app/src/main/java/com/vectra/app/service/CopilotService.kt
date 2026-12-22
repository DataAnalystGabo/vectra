package com.vectra.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.UserManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.vectra.app.MainActivity
import com.vectra.app.R
import com.vectra.app.admin.MountLockController
import com.vectra.app.engine.CopilotEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * ForegroundService que mantiene vivo el núcleo de Vectra en segundo plano.
 * Declarado con foregroundServiceType="microphone" para Android 14+.
 */
class CopilotService : Service() {

    private var mountLock: MountLockController? = null
    private var waitingUnlock = false

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = startEngine()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        mountLock = MountLockController(this)
        startEngine()
    }

    /** El copiloto vive en este servicio: sigue atendiendo aunque Android cierre la pantalla. */
    private fun startEngine() {
        if (getSystemService(UserManager::class.java)?.isUserUnlocked == true) {
            stopWaitingUnlock()
            CopilotEngine.get(this)
        } else if (!waitingUnlock) {
            // Arranque con PIN: sus datos están cifrados hasta el primer desbloqueo.
            waitingUnlock = true
            registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_UNLOCKED))
        }
    }

    private fun stopWaitingUnlock() {
        if (!waitingUnlock) return
        waitingUnlock = false
        unregisterReceiver(unlockReceiver)
    }

    private fun startForegroundWithTypes(notification: Notification) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            startForeground(NOTIFICATION_ID, notification)
            return
        }
        val mic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val hasLocation = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (hasLocation) {
            try {
                startForeground(NOTIFICATION_ID, notification, mic or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                return
            } catch (e: SecurityException) {
                Log.w(TAG, "Sin ubicación en segundo plano; el servicio sigue solo con micrófono.", e)
            }
        }
        startForeground(NOTIFICATION_ID, notification, mic)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Log.i(TAG, "Deteniendo CopilotService por solicitud del usuario.")
                stopCopilot()
                return START_NOT_STICKY
            }

            else -> {
                return startCopilotForeground()
            }
        }
    }

    private fun startCopilotForeground(): Int {
        val notification = buildPersistentNotification()

        return try {
            startForegroundWithTypes(notification)
            CopilotEngine.peek()?.ride?.start()
            _isRunning.value = true
            _lastError.value = null
            Log.i(TAG, "CopilotService iniciado en primer plano.")
            mountLock?.start()
            START_STICKY
        } catch (e: SecurityException) {
            Log.e(TAG, "No se pudo iniciar CopilotService: falta permiso RECORD_AUDIO.", e)
            _isRunning.value = false
            _lastError.value = "Permiso de micrófono requerido para iniciar el servicio en primer plano."
            stopSelf()
            START_NOT_STICKY
        } catch (e: Exception) {
            Log.e(TAG, "Error inesperado iniciando CopilotService.", e)
            _isRunning.value = false
            _lastError.value = "Error al iniciar el servicio: ${e.localizedMessage ?: "desconocido"}"
            stopSelf()
            START_NOT_STICKY
        }
    }

    private fun stopCopilot() {
        _isRunning.value = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopWaitingUnlock()
        mountLock?.stop()
        _isRunning.value = false
        Log.i(TAG, "CopilotService destruido.")
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.copilot_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.copilot_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildPersistentNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_CODE_OPEN_APP,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, CopilotService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQUEST_CODE_STOP_SERVICE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Vectra activo")
            .setContentText("Copiloto de voz ejecutándose en segundo plano")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppPendingIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Detener",
                stopPendingIntent
            )
            .build()
    }

    companion object {
        private const val TAG = "Vectra.CopilotSvc"
        private const val CHANNEL_ID = "vectra_copilot_channel"
        private const val NOTIFICATION_ID = 1001
        private const val REQUEST_CODE_OPEN_APP = 100
        private const val REQUEST_CODE_STOP_SERVICE = 101

        const val ACTION_START = "com.vectra.app.action.START_COPILOT"
        const val ACTION_STOP = "com.vectra.app.action.STOP_COPILOT"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _lastError = MutableStateFlow<String?>(null)
        val lastError: StateFlow<String?> = _lastError.asStateFlow()

        fun start(context: Context) {
            _lastError.value = null
            val intent = Intent(context, CopilotService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, CopilotService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
