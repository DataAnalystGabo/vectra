package com.vectra.app.audio

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.pm.PackageManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class BluetoothAudioState(
    val isIntercomConnected: Boolean = false,
    val deviceName: String? = null,
    /** El último que se conectó, para nombrarlo aunque esté apagado. */
    val lastDeviceName: String? = null,
    val isScoConnecting: Boolean = false,
    val isScoActive: Boolean = false,
    val isPassiveStandbySco: Boolean = false
)

/**
 * Gestiona la detección en tiempo real del intercomunicador/auricular Bluetooth del casco
 * y el ruteo HFP/SCO en dos modos:
 * 1. Standby silencioso (`isPassiveStandby = true`): mantiene encendido el micrófono del casco
 *    en reposo (sin animar ondas de conexión ni cortar audio) para que Vosk escuche "Copiloto"
 *    directamente desde el casco y responda en 0 ms.
 * 2. Interacción activa (`isPassiveStandby = false`): si el enlace SCO ya estaba abierto por
 *    standby, entrega el micrófono en 0 ms; si veníamos de música A2DP estéreo, abre SCO con
 *    detección rápida dual (listener + broadcast + sondeo de 35 ms) sin pedir AudioFocus exclusivo
 *    para que la música nunca se corte de golpe.
 */
class BluetoothAudioHelper(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var pendingOnReady: ((Boolean) -> Unit)? = null
    private var pendingIsPassive: Boolean = false
    private var targetBtDeviceId: Int? = null
    private var isReleased: Boolean = false
    private var scoAudioLinkConfirmed: Boolean = false
    // Estado real del enlace SCO según el broadcast del sistema (no se pisa al pedir el cierre).
    private var scoLinkUpPerBroadcast: Boolean = false
    private var a2dpSettleToken: Int = 0
    private var cachedToneGenerator: ToneGenerator? = null
    private var cachedToneStream: Int = -1

    private var commDeviceListenerApi31: AudioManager.OnCommunicationDeviceChangedListener? = null
    private var scoReceiverRegistered: Boolean = false

    // Perfil de manos libres, para responder a la orden de asistente del intercomunicador
    // (doble toque). Si no se responde, Android la da por fallida a los 5 s y la cierra a mitad
    // del turno.
    @Volatile
    private var headsetProxy: BluetoothHeadset? = null
    private var headsetProxyRequested: Boolean = false
    private var voiceRecognitionDevice: BluetoothDevice? = null
    private var voiceRecognitionWaitToken: Int = 0

    private val headsetProfileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
            if (profile == BluetoothProfile.HEADSET) headsetProxy = proxy as? BluetoothHeadset
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HEADSET) {
                headsetProxy = null
                voiceRecognitionDevice = null
                headsetProxyRequested = false
            }
        }
    }

    private val prefs = appContext.getSharedPreferences("vectra_bluetooth", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(BluetoothAudioState(lastDeviceName = prefs.getString("last_intercom", null)))
    val state: StateFlow<BluetoothAudioState> = _state.asStateFlow()

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshConnectedIntercom()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshConnectedIntercom()
        }
    }

    private val scoStateReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
            val scoState = intent.getIntExtra(
                AudioManager.EXTRA_SCO_AUDIO_STATE,
                AudioManager.SCO_AUDIO_STATE_ERROR
            )
            when (scoState) {
                AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                    scoAudioLinkConfirmed = true
                    scoLinkUpPerBroadcast = true
                    Log.i(TAG, "Enlace RF Bluetooth SCO confirmado (SCO_AUDIO_STATE_CONNECTED).")
                    onScoConnectedOnMainThread()
                }

                AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                    scoAudioLinkConfirmed = false
                    scoLinkUpPerBroadcast = false
                    if (pendingOnReady == null) {
                        _state.update {
                            it.copy(
                                isScoActive = false,
                                isScoConnecting = false,
                                isPassiveStandbySco = false
                            )
                        }
                    }
                }
            }
        }
    }

    private val scoFastPollRunnable = object : Runnable {
        override fun run() {
            if (isReleased || pendingOnReady == null) return
            if (isCurrentlyRoutedToBluetooth()) {
                Log.d(TAG, "Ruta Bluetooth SCO detectada por sondeo rápido.")
                onScoConnectedOnMainThread()
            } else {
                mainHandler.postDelayed(this, SCO_FAST_POLL_INTERVAL_MS)
            }
        }
    }

    private val scoTimeoutRunnable = Runnable {
        mainHandler.removeCallbacks(scoFastPollRunnable)
        val callback = pendingOnReady ?: return@Runnable
        val wasPassive = pendingIsPassive
        pendingOnReady = null
        val currentlyConnected = isCurrentlyRoutedToBluetooth()
        Log.w(
            TAG,
            "Timeout esperando confirmación SCO; continuando (btActive=$currentlyConnected, passive=$wasPassive)."
        )
        _state.update {
            it.copy(
                isScoConnecting = false,
                isScoActive = currentlyConnected,
                isPassiveStandbySco = currentlyConnected && wasPassive
            )
        }
        callback(currentlyConnected)
    }

    init {
        audioManager?.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        registerScoStateReceiver()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerCommunicationListenerApi31()
        }
        refreshConnectedIntercom()
    }

    fun refreshConnectedIntercom() {
        runOnMainThread {
            if (isReleased) return@runOnMainThread
            ensureHeadsetProxy()
            val btDevice = findConnectedBluetoothHeadset()
            val ownName = btDevice?.productName?.toString()?.trim()?.takeIf { it.isNotBlank() }
            val name = ownName ?: if (btDevice != null) "Intercomunicador Bluetooth" else null
            if (ownName != null && ownName != _state.value.lastDeviceName) {
                prefs.edit().putString("last_intercom", ownName).apply()
            }

            _state.update { current ->
                current.copy(
                    isIntercomConnected = btDevice != null,
                    deviceName = name,
                    lastDeviceName = ownName ?: current.lastDeviceName,
                    isScoActive = if (btDevice == null) false else current.isScoActive,
                    isScoConnecting = if (btDevice == null) false else current.isScoConnecting,
                    isPassiveStandbySco = if (btDevice == null) false else current.isPassiveStandbySco
                )
            }
        }
    }

    /**
     * Abre (o reutiliza en 0 ms si ya estaba en standby) el canal HFP/SCO del intercomunicador.
     * - Con [isPassiveStandby] = true: no muestra estado "conectando" en la UI principal y deja
     *   el micrófono del casco listo para escuchar "Copiloto".
     * - Con [isPassiveStandby] = false: promueve cualquier standby activo a sesión activa en 0 ms
     *   o abre SCO sin pedir foco exclusivo (evitando cortar la música de golpe).
     */
    fun openIntercomMic(
        isPassiveStandby: Boolean = false,
        fromHeadsetVoiceCommand: Boolean = false,
        onReady: (usingBluetoothMic: Boolean) -> Unit
    ) {
        runOnMainThread {
            if (isReleased) {
                onReady(false)
                return@runOnMainThread
            }

            val btDevice = findConnectedBluetoothHeadset()
            if (btDevice == null) {
                cancelPendingOpen()
                refreshConnectedIntercom()
                onReady(false)
                return@runOnMainThread
            }

            val manager = audioManager
            if (manager == null) {
                cancelPendingOpen()
                onReady(false)
                return@runOnMainThread
            }

            // Camino ultrarrápido (0 ms): SCO ya está abierto (ej. por standby de wake word en casco)
            if (_state.value.isScoActive && isCurrentlyRoutedToBluetooth()) {
                cancelPendingOpen()
                if (!isPassiveStandby && _state.value.isPassiveStandbySco) {
                    _state.update { it.copy(isPassiveStandbySco = false, isScoConnecting = false) }
                }
                onReady(true)
                return@runOnMainThread
            }

            cancelPendingOpen()
            pendingOnReady = onReady
            pendingIsPassive = isPassiveStandby
            targetBtDeviceId = btDevice.id

            _state.update {
                it.copy(
                    isIntercomConnected = true,
                    deviceName = btDevice.productName?.toString()?.trim()
                        ?.takeIf { n -> n.isNotBlank() } ?: it.deviceName,
                    isScoConnecting = !isPassiveStandby,
                    isPassiveStandbySco = isPassiveStandby
                )
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vrDevice = if (fromHeadsetVoiceCommand) acceptHeadsetVoiceRecognition() else null
                if (vrDevice != null) {
                    // El enlace lo abre Bluetooth al aceptar la orden y Android ya enruta el audio
                    // de voz al casco: se escucha apenas está arriba, sin modo llamada ni
                    // setCommunicationDevice (que tarda hasta 600 ms y, si llega antes de tiempo,
                    // cierra la sesión de reconocimiento).
                    val token = ++voiceRecognitionWaitToken
                    waitForVoiceRecognitionAudio(token, vrDevice, SystemClock.uptimeMillis()) { audioUp ->
                        if (audioUp) {
                            scoAudioLinkConfirmed = true
                            onScoConnectedOnMainThread()
                        } else {
                            openScoApi31(manager, btDevice)
                        }
                    }
                } else {
                    openScoApi31(manager, btDevice)
                }
            } else {
                openScoLegacy(manager)
            }
        }
    }

    /**
     * Responde "aceptado" a la orden de asistente del intercomunicador. Devuelve el dispositivo si
     * Android la tomó; si no, el turno sigue por el camino normal de [openScoApi31].
     */
    private fun acceptHeadsetVoiceRecognition(): BluetoothDevice? {
        val proxy = headsetProxy ?: return null
        return try {
            val device = proxy.connectedDevices.firstOrNull() ?: return null
            val accepted = proxy.startVoiceRecognition(device)
            Log.i(TAG, "startVoiceRecognition (respuesta al doble toque) -> $accepted")
            if (accepted) device.also { voiceRecognitionDevice = it } else null
        } catch (e: SecurityException) {
            Log.w(TAG, "Sin permiso para responder la orden de voz del casco.", e)
            null
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo responder la orden de voz del casco.", e)
            null
        }
    }

    private fun waitForVoiceRecognitionAudio(
        token: Int,
        device: BluetoothDevice,
        startedAtMs: Long,
        onAudioUp: (audioUp: Boolean) -> Unit
    ) {
        if (isReleased || token != voiceRecognitionWaitToken || pendingOnReady == null) return
        val audioUp = try {
            headsetProxy?.isAudioConnected(device) == true
        } catch (_: Exception) {
            false
        }
        val elapsed = SystemClock.uptimeMillis() - startedAtMs
        when {
            audioUp -> {
                Log.d(TAG, "Audio del casco abierto por la orden de voz en $elapsed ms.")
                onAudioUp(true)
            }

            elapsed >= VR_AUDIO_MAX_WAIT_MS -> {
                Log.w(TAG, "El audio de la orden de voz no abrió en $elapsed ms; abriendo por llamada.")
                onAudioUp(false)
            }

            else -> mainHandler.postDelayed({
                waitForVoiceRecognitionAudio(token, device, startedAtMs, onAudioUp)
            }, VR_AUDIO_POLL_MS)
        }
    }

    /** true cuando el enlace de audio del casco (micrófono) está realmente abierto. */
    fun isHelmetAudioUp(): Boolean = isHeadsetAudioConnected()

    private fun isHeadsetAudioConnected(): Boolean {
        val proxy = headsetProxy ?: return false
        return try {
            proxy.connectedDevices.any { proxy.isAudioConnected(it) }
        } catch (_: Exception) {
            false
        }
    }

    private fun endHeadsetVoiceRecognition() {
        val device = voiceRecognitionDevice ?: return
        voiceRecognitionDevice = null
        try {
            headsetProxy?.stopVoiceRecognition(device)
        } catch (_: Exception) {
        }
    }

    private fun ensureHeadsetProxy() {
        if (headsetProxy != null || headsetProxyRequested) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter ?: return
            headsetProxyRequested =
                adapter.getProfileProxy(appContext, headsetProfileListener, BluetoothProfile.HEADSET)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo obtener el perfil de manos libres.", e)
        }
    }

    /**
     * Marca una sesión SCO activa como standby pasivo sin cerrar el enlace RF del casco,
     * evitando reconexiones innecesarias cuando no hay música reproduciéndose.
     */
    fun demoteToPassiveStandbyIfConnected() {
        runOnMainThread {
            if (isReleased) return@runOnMainThread
            if (_state.value.isScoActive && isCurrentlyRoutedToBluetooth()) {
                _state.update {
                    it.copy(
                        isScoConnecting = false,
                        isPassiveStandbySco = true
                    )
                }
            }
        }
    }

    /**
     * Cierra el canal Bluetooth SCO y restaura MODE_NORMAL para volver inmediatamente
     * a música estéreo A2DP.
     */
    fun closeIntercomMic(onA2dpSettled: (() -> Unit)? = null) {
        runOnMainThread {
            cancelPendingOpen()
            val wasUsingSco = _state.value.isScoActive ||
                _state.value.isScoConnecting ||
                isCurrentlyRoutedToBluetooth()

            voiceRecognitionWaitToken++
            endHeadsetVoiceRecognition()
            val manager = audioManager
            if (manager != null && wasUsingSco) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        manager.clearCommunicationDevice()
                    } else {
                        @Suppress("DEPRECATION")
                        manager.stopBluetoothSco()
                        @Suppress("DEPRECATION")
                        manager.isBluetoothScoOn = false
                    }
                    manager.mode = AudioManager.MODE_NORMAL
                    Log.i(TAG, "Bluetooth SCO cerrado; restaurando audio estéreo A2DP.")
                } catch (e: Exception) {
                    Log.w(TAG, "Error cerrando Bluetooth SCO.", e)
                }
            }

            scoAudioLinkConfirmed = false
            targetBtDeviceId = null
            _state.update {
                it.copy(
                    isScoConnecting = false,
                    isScoActive = false,
                    isPassiveStandbySco = false
                )
            }

            a2dpSettleToken++
            if (onA2dpSettled != null) {
                if (wasUsingSco) {
                    waitForA2dpResume(
                        token = a2dpSettleToken,
                        startedAtMs = SystemClock.uptimeMillis(),
                        onA2dpSettled = onA2dpSettled
                    )
                } else {
                    onA2dpSettled()
                }
            }
        }
    }

    fun release() {
        runOnMainThread {
            isReleased = true
            closeIntercomMic()
            releaseToneGenerator()
            headsetProxy?.let { proxy ->
                try {
                    appContext.getSystemService(BluetoothManager::class.java)?.adapter
                        ?.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                } catch (_: Exception) {
                }
            }
            headsetProxy = null
            try {
                audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
            } catch (_: Exception) {
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                commDeviceListenerApi31?.let { listener ->
                    try {
                        audioManager?.removeOnCommunicationDeviceChangedListener(listener)
                    } catch (_: Exception) {
                    }
                }
                commDeviceListenerApi31 = null
            }
            if (scoReceiverRegistered) {
                try {
                    appContext.unregisterReceiver(scoStateReceiver)
                } catch (_: Exception) {
                }
                scoReceiverRegistered = false
            }
        }
    }

    /**
     * Espera a que el enlace SCO caiga de verdad (broadcast del sistema + ruta de comunicación)
     * y da un margen para que el intercomunicador reanude A2DP estéreo antes de avisar, con tope
     * [A2DP_RESUME_MAX_WAIT_MS]. Evita que la música o la voz arranquen cortadas.
     */
    private fun waitForA2dpResume(token: Int, startedAtMs: Long, onA2dpSettled: () -> Unit) {
        if (isReleased || token != a2dpSettleToken) return
        val elapsed = SystemClock.uptimeMillis() - startedAtMs
        val scoDown = !scoLinkUpPerBroadcast && !isCurrentlyRoutedToBluetooth() &&
            !isHeadsetAudioConnected()
        when {
            scoDown -> {
                val settle = A2DP_RESUME_SETTLE_MS
                    .coerceAtMost((A2DP_RESUME_MAX_WAIT_MS - elapsed).coerceAtLeast(0L))
                mainHandler.postDelayed({
                    if (!isReleased && token == a2dpSettleToken) onA2dpSettled()
                }, settle)
            }

            elapsed >= A2DP_RESUME_MAX_WAIT_MS -> {
                Log.w(TAG, "SCO no confirmó cierre en ${elapsed} ms; continuando igual.")
                onA2dpSettled()
            }

            else -> mainHandler.postDelayed({
                waitForA2dpResume(token, startedAtMs, onA2dpSettled)
            }, A2DP_RESUME_POLL_MS)
        }
    }

    private fun openScoApi31(manager: AudioManager, btDevice: AudioDeviceInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            val accepted = manager.setCommunicationDevice(btDevice)
            Log.i(
                TAG,
                "setCommunicationDevice(${btDevice.productName}, type=${btDevice.type}, passive=$pendingIsPassive) -> $accepted"
            )
            if (!accepted) {
                val callback = pendingOnReady
                closeIntercomMic()
                callback?.invoke(false)
                return
            }

            if (manager.communicationDevice?.id == btDevice.id) {
                if (scoAudioLinkConfirmed) {
                    onScoConnectedOnMainThread()
                } else {
                    // Breve margen (55 ms) para que el enlace RF eSCO despierte y no recorte "¡Ey!"
                    mainHandler.postDelayed({
                        if (!isReleased && pendingOnReady != null) {
                            onScoConnectedOnMainThread()
                        }
                    }, SCO_RF_SETTLE_MS)
                }
            } else {
                mainHandler.postDelayed(scoFastPollRunnable, SCO_FAST_POLL_INTERVAL_MS)
                mainHandler.postDelayed(scoTimeoutRunnable, SCO_CONNECT_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error abriendo Bluetooth SCO en API 31+.", e)
            val callback = pendingOnReady
            closeIntercomMic()
            callback?.invoke(false)
        }
    }

    @Suppress("DEPRECATION")
    private fun openScoLegacy(manager: AudioManager) {
        try {
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            manager.isBluetoothScoOn = true
            manager.startBluetoothSco()
            Log.i(TAG, "startBluetoothSco() solicitado (API < 31, passive=$pendingIsPassive).")
            mainHandler.postDelayed(scoFastPollRunnable, SCO_FAST_POLL_INTERVAL_MS)
            mainHandler.postDelayed(scoTimeoutRunnable, SCO_CONNECT_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.e(TAG, "Error iniciando Bluetooth SCO legacy.", e)
            val callback = pendingOnReady
            closeIntercomMic()
            callback?.invoke(false)
        }
    }

    private fun registerCommunicationListenerApi31() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val manager = audioManager ?: return
        val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            val expectedId = targetBtDeviceId
            if (device != null && isBluetoothHeadsetType(device.type)) {
                if (expectedId == null || device.id == expectedId) {
                    Log.i(TAG, "CommunicationDevice activo: ${device.productName} (type=${device.type}).")
                    onScoConnectedOnMainThread()
                }
            } else if (_state.value.isScoActive && pendingOnReady == null) {
                _state.update {
                    it.copy(
                        isScoActive = false,
                        isScoConnecting = false,
                        isPassiveStandbySco = false
                    )
                }
            }
        }
        commDeviceListenerApi31 = listener
        try {
            manager.addOnCommunicationDeviceChangedListener(appContext.mainExecutor, listener)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo registrar OnCommunicationDeviceChangedListener.", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun registerScoStateReceiver() {
        if (scoReceiverRegistered) return
        try {
            ContextCompat.registerReceiver(
                appContext,
                scoStateReceiver,
                IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                ContextCompat.RECEIVER_EXPORTED
            )
            scoReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo registrar BroadcastReceiver SCO.", e)
        }
    }

    private fun onScoConnectedOnMainThread() {
        mainHandler.removeCallbacks(scoTimeoutRunnable)
        mainHandler.removeCallbacks(scoFastPollRunnable)
        val wasPassive = pendingIsPassive
        _state.update {
            it.copy(
                isScoConnecting = false,
                isScoActive = true,
                isPassiveStandbySco = wasPassive
            )
        }

        val callback = pendingOnReady ?: return
        pendingOnReady = null

        if (!isReleased && _state.value.isScoActive) {
            callback(true)
        }
    }

    /**
     * Reproduce un "bip" instantáneo y breve (55 ms) de respaldo si TTS aún no inicializó.
     */
    fun playReadyBeep() {
        runOnMainThread {
            if (isReleased) return@runOnMainThread
            try {
                val stream = if (_state.value.isScoActive) {
                    AudioManager.STREAM_VOICE_CALL
                } else {
                    AudioManager.STREAM_MUSIC
                }
                val generator = ensureToneGenerator(stream)
                generator?.startTone(ToneGenerator.TONE_PROP_BEEP, READY_BEEP_DURATION_MS)
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo reproducir el tono de confirmación.", e)
                releaseToneGenerator()
            }
        }
    }

    private fun ensureToneGenerator(stream: Int): ToneGenerator? {
        if (cachedToneGenerator != null && cachedToneStream == stream) {
            return cachedToneGenerator
        }
        releaseToneGenerator()
        return try {
            ToneGenerator(stream, 68).also {
                cachedToneGenerator = it
                cachedToneStream = stream
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo inicializar ToneGenerator (stream=$stream).", e)
            null
        }
    }

    private fun releaseToneGenerator() {
        try {
            cachedToneGenerator?.release()
        } catch (_: Exception) {
        }
        cachedToneGenerator = null
        cachedToneStream = -1
    }

    private fun findConnectedBluetoothHeadset(): AudioDeviceInfo? {
        val manager = audioManager ?: return null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val commDevices = try {
                manager.availableCommunicationDevices
            } catch (_: Exception) {
                emptyList()
            }
            val btComm = commDevices.firstOrNull { device -> isBluetoothHeadsetType(device.type) }
            if (btComm != null) return btComm
        }

        val inputDevices = manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return inputDevices.firstOrNull { device -> isBluetoothHeadsetType(device.type) }
    }

    private fun isCurrentlyRoutedToBluetooth(): Boolean {
        val manager = audioManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val current = manager.communicationDevice
            current != null && isBluetoothHeadsetType(current.type)
        } else {
            @Suppress("DEPRECATION")
            manager.isBluetoothScoOn || scoAudioLinkConfirmed
        }
    }

    private fun isBluetoothHeadsetType(type: Int): Boolean {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            type == AudioDeviceInfo.TYPE_BLE_HEADSET
    }

    private fun cancelPendingOpen() {
        mainHandler.removeCallbacks(scoTimeoutRunnable)
        mainHandler.removeCallbacks(scoFastPollRunnable)
        pendingOnReady = null
    }

    private fun runOnMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val TAG = "Vectra.BtAudio"
        private const val SCO_CONNECT_TIMEOUT_MS = 900L
        private const val SCO_FAST_POLL_INTERVAL_MS = 35L
        private const val SCO_RF_SETTLE_MS = 55L
        private const val READY_BEEP_DURATION_MS = 55
        private const val A2DP_RESUME_SETTLE_MS = 200L
        private const val A2DP_RESUME_POLL_MS = 50L
        private const val A2DP_RESUME_MAX_WAIT_MS = 1_500L
        private const val VR_AUDIO_POLL_MS = 25L
        private const val VR_AUDIO_MAX_WAIT_MS = 1_500L
    }
}
