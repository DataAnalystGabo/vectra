package com.vectra.app

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.vectra.app.admin.MountLockController
import com.vectra.app.admin.RideLauncherController
import com.vectra.app.engine.CopilotEngine
import com.vectra.app.engine.CopilotScreen
import com.vectra.app.ride.GuidanceParser
import com.vectra.app.ride.MapsGuidance
import com.vectra.app.service.CopilotService
import com.vectra.app.service.WhatsAppListenerService
import com.vectra.app.ui.BootSplashView
import com.vectra.app.ui.BrainMood
import com.vectra.app.ui.BrainScreen
import com.vectra.app.ui.CopilotDashboardScreen
import com.vectra.app.ui.CopilotHomeScreen
import com.vectra.app.ui.MusicPlayerScreen
import com.vectra.app.ui.RideScreen
import com.vectra.app.ui.theme.VectraTheme
import com.vectra.app.util.PermissionUtils
import com.vectra.app.voice.VoiceRecognitionStatus
import kotlinx.coroutines.flow.MutableStateFlow

/** Pantalla de Vectra. Solo muestra: el copiloto vive en [CopilotEngine]. */
class MainActivity : ComponentActivity() {

    private lateinit var engine: CopilotEngine
    private val rideLauncher: RideLauncherController get() = engine.launcher

    private val externalVoiceTrigger = MutableStateFlow(0L)

    // El servicio en primer plano (tipo micrófono) es lo que permite grabar con el teléfono
    // bloqueado; lo arrancamos solo una vez por pantalla para respetar si el usuario lo detiene.
    private var serviceAutoStarted: Boolean = false

    /**
     * Encendido del teléfono: la app carga invisible sobre la pantalla de arranque, le avisa
     * cuando ya dibujó, espera a que la barra de carga llegue al final y recién ahí aparece con
     * un fundido. Así hay una sola pantalla de arranque, sin cortes.
     */
    private fun handOffFromBootSplash(link: android.os.ResultReceiver) {
        val decor = window.decorView
        var revealed = false
        fun reveal() {
            if (revealed) return
            revealed = true
            Log.i("Vectra.Boot", "La app se hace visible.")
            decor.animate().alpha(1f).setDuration(320L).withEndAction { leaveTranslucent() }.start()
        }
        val reply = object : android.os.ResultReceiver(android.os.Handler(mainLooper)) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) = reveal()
        }
        decor.post {
            decor.postOnAnimation {
                Log.i("Vectra.Boot", "Primer cuadro dibujado; aviso a la pantalla de arranque.")
                try {
                    link.send(0, Bundle().apply { putParcelable(BootSplashView.KEY_REPLY, reply) })
                } catch (_: Exception) {
                }
                // Si la pantalla de arranque no contesta, la app se muestra igual.
                decor.postDelayed({ reveal() }, 2500L)
            }
        }
    }

    /** La ventana nace translúcida para no tapar la pantalla de arranque; después ya no hace falta. */
    private fun leaveTranslucent() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                setTranslucent(false)
            } catch (_: Exception) {
            }
        }
    }

    private var rehideBarsInstalled = false

    /** En modo tablero Vectra ocupa toda la pantalla: sin barra de estado ni botones de Android. */
    private fun applyImmersive() {
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        val kiosk = ::engine.isInitialized && rideLauncher.isDeviceOwner() && rideLauncher.isKioskEnabled()
        if (kiosk) {
            // Sin barras "de paso": si un deslizamiento las trae, Android avisa y se vuelven a
            // ocultar enseguida. Así no queda a la vista el botón Atrás.
            controller.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            if (!rehideBarsInstalled) {
                rehideBarsInstalled = true
                androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { view, insets ->
                    val bars = androidx.core.view.WindowInsetsCompat.Type.systemBars()
                    val shown = insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars()) ||
                        insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.statusBars())
                    if (shown && rideLauncher.isDeviceOwner() && rideLauncher.isKioskEnabled()) {
                        androidx.core.view.WindowCompat.getInsetsController(window, view).hide(bars)
                    }
                    androidx.core.view.ViewCompat.onApplyWindowInsets(view, insets)
                }
            }
        } else {
            controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::engine.isInitialized) {
            rideLauncher.applyKiosk(this)
            applyImmersive()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        fun mark(step: String) =
            Log.i("Vectra.Startup", "$step a los ${android.os.SystemClock.elapsedRealtime() - startedAt} ms")
        engine = CopilotEngine.get(this)
        applyImmersive()
        // Equipo dedicado: Vectra es la pantalla de inicio, se ocultan las apps que sobran
        // y el servicio arranca solo.
        if (rideLauncher.isDeviceOwner()) {
            MountLockController(applicationContext).ensureFreeWhenDisabled()
            // Fuera del hilo principal: son decenas de llamadas al sistema y frenaban el arranque.
            Thread {
                rideLauncher.setAsHome()
                rideLauncher.hideExtraApps()
            }.start()
            try {
                CopilotService.start(applicationContext)
            } catch (e: Exception) {
                Log.w("Vectra.Main", "No se pudo iniciar el servicio automáticamente.", e)
            }
        }
        mark("ayudantes de audio y equipo listos")
        handleVoiceLaunchIntent(intent)

        mark("antes de dibujar la pantalla")
        window.decorView.post { mark("primer cuadro pedido") }
        @Suppress("DEPRECATION")
        val splashLink = if (savedInstanceState == null) {
            intent?.getParcelableExtra<android.os.ResultReceiver>(BootSplashView.EXTRA_SPLASH_LINK)
        } else {
            null
        }
        if (splashLink != null) {
            window.decorView.alpha = 0f
            handOffFromBootSplash(splashLink)
        } else {
            leaveTranslucent()
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        // La pantalla principal ocupa toda la pantalla, también la franja de la cámara: el diseño
        // está hecho a la medida exacta del equipo y ya deja libre esa zona.
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        setContent {
            VectraTheme {
                val currentScreen by engine.screen.collectAsState()
                val rideState by engine.ride.state.collectAsState()
                val guidance by MapsGuidance.guidance.collectAsState()
                var isActivityResumed by remember { mutableStateOf(false) }
                var useFastVoskOnIntercom by remember {
                    mutableStateOf(engine.useFastVoskOnIntercom)
                }
                var permissionsState by remember {
                    mutableStateOf(PermissionUtils.checkPermissions(this))
                }
                var pendingStartServiceAfterMic by remember { mutableStateOf(false) }
                var pendingStartVoiceAfterMic by remember { mutableStateOf(false) }
                var homeAddress by remember { mutableStateOf(engine.maps.homeAddress().orEmpty()) }
                var workAddress by remember { mutableStateOf(engine.maps.workAddress().orEmpty()) }
                val mountLock = remember { MountLockController(applicationContext) }
                var mountLockPin by remember { mutableStateOf(mountLock.pin()) }
                var mountLockStatus by remember { mutableStateOf(mountLock.status()) }
                var kioskEnabled by remember { mutableStateOf(rideLauncher.isDeviceOwner() && rideLauncher.isKioskEnabled()) }

                // En modo tablero, "atrás" en la pantalla principal no cierra Vectra.
                BackHandler(enabled = currentScreen == CopilotScreen.Home && kioskEnabled) {}
                BackHandler(enabled = currentScreen != CopilotScreen.Home) {
                    engine.screen.value = CopilotScreen.Home
                }

                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_RESUME -> {
                                isActivityResumed = true
                                permissionsState = PermissionUtils.checkPermissions(this@MainActivity)
                                engine.music.refreshSessionMonitoring()
                                engine.bluetooth.refreshConnectedIntercom()
                                autoStartCopilotService()
                            }

                            Lifecycle.Event.ON_PAUSE -> {
                                isActivityResumed = false
                            }

                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                val isServiceRunning by CopilotService.isRunning.collectAsState()
                val serviceError by CopilotService.lastError.collectAsState()
                val audioState by engine.audio.state.collectAsState()
                val bluetoothState by engine.bluetooth.state.collectAsState()
                val voiceState by engine.voice.state.collectAsState()
                val voskModelState by engine.voskModel.state.collectAsState()
                val voskLiveState by engine.vosk.liveState.collectAsState()
                val isMusicPlaying by engine.music.isMusicPlaying.collectAsState()
                val lastCommandExecution by engine.router.lastExecution.collectAsState()
                val whatsAppState by WhatsAppListenerService.state.collectAsState()
                val voiceTriggerToken by externalVoiceTrigger.collectAsState()

                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) {
                    permissionsState = PermissionUtils.checkPermissions(this@MainActivity)
                }

                val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) {
                    permissionsState = PermissionUtils.checkPermissions(this@MainActivity)
                    engine.bluetooth.refreshConnectedIntercom()
                }

                val recordAudioPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { granted ->
                    permissionsState = PermissionUtils.checkPermissions(this@MainActivity)
                    if (granted) {
                        if (pendingStartServiceAfterMic) {
                            pendingStartServiceAfterMic = false
                            CopilotService.start(this@MainActivity)
                        }
                        autoStartCopilotService()
                        if (pendingStartVoiceAfterMic) {
                            pendingStartVoiceAfterMic = false
                            engine.startActiveVoiceCapture()
                        }
                    } else {
                        pendingStartServiceAfterMic = false
                        pendingStartVoiceAfterMic = false
                    }
                }

                // Activación pedida sin permiso de micrófono todavía: lo pedimos y seguimos al concederse
                LaunchedEffect(voiceTriggerToken) {
                    if (voiceTriggerToken > 0L) {
                        engine.screen.value = CopilotScreen.Home
                        if (PermissionUtils.hasRecordAudioPermission(this@MainActivity)) {
                            engine.startActiveVoiceCapture()
                        } else {
                            pendingStartVoiceAfterMic = true
                            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                }

                val displayedVoiceState = if (voskLiveState.isCapturingCommand) {
                    voiceState.copy(
                        status = VoiceRecognitionStatus.Listening,
                        partialText = voskLiveState.partialText,
                        audioLevel = voskLiveState.audioLevel
                    )
                } else {
                    voiceState
                }

                val toggleVoiceListening: () -> Unit = {
                    if (engine.stopCurrentTurn()) {
                        // Se cortó lo que estaba en curso.
                    } else if (PermissionUtils.hasRecordAudioPermission(this@MainActivity)) {
                        engine.startActiveVoiceCapture()
                    } else {
                        pendingStartVoiceAfterMic = true
                        recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }

                Crossfade(
                    targetState = currentScreen,
                    label = "copilotScreenTransition"
                ) { screen ->
                    when (screen) {
                        CopilotScreen.Home -> {
                            CopilotHomeScreen(
                                voiceState = displayedVoiceState,
                                audioState = audioState,
                                bluetoothState = bluetoothState,
                                voskModelState = voskModelState,
                                voskEngineState = voskLiveState.engineState,
                                isMusicPlaying = isMusicPlaying,
                                onWaveClick = {
                                    toggleVoiceListening()
                                },
                                onOpenSettings = {
                                    if (rideState.moving) {
                                        engine.say(STOPPED_ONLY_PHRASE)
                                    } else {
                                        engine.audio.ensureEngineLoaded()
                                        engine.screen.value = CopilotScreen.Settings
                                    }
                                },
                                dockApps = rideLauncher.dockApps(),
                                onLaunchApp = {
                                    // La música se maneja desde el reproductor propio; la app
                                    // real solo se abre si el usuario lo pide desde ahí.
                                    if (it.packageName == RideLauncherController.PKG_MUSIC) {
                                        engine.music.refreshSessionMonitoring()
                                        engine.screen.value = CopilotScreen.Music
                                    } else if (it.packageName == RideLauncherController.PKG_MAPS) {
                                        // Navegando, el mapa se abre desde el tablero.
                                        if (guidance != null) {
                                            engine.screen.value = CopilotScreen.Ride
                                        } else {
                                            rideLauncher.launch(it.packageName)
                                        }
                                    } else if (rideState.moving) {
                                        engine.say(STOPPED_ONLY_PHRASE)
                                    } else {
                                        rideLauncher.launch(it.packageName)
                                    }
                                },
                                readBattery = { rideLauncher.batteryPercent() },
                                readSignal = { rideLauncher.signalLevel() },
                                readBrightness = { rideLauncher.brightnessPercent() },
                                onStepBrightness = { rideLauncher.stepBrightness(it) },
                                onOpenRide = { engine.screen.value = CopilotScreen.Ride }
                            )
                        }

                        CopilotScreen.Ride -> {
                            RideScreen(
                                ride = rideState,
                                guidance = guidance,
                                unreadMessages = whatsAppState.unread.size,
                                voiceActive = displayedVoiceState.isListening || audioState.isSpeaking ||
                                    bluetoothState.isScoConnecting,
                                onVoice = toggleVoiceListening,
                                onMap = { rideLauncher.launch(RideLauncherController.PKG_MAPS) },
                                onMusic = {
                                    engine.music.refreshSessionMonitoring()
                                    engine.screen.value = CopilotScreen.Music
                                },
                                onMenu = { engine.screen.value = CopilotScreen.Home },
                                readBattery = { rideLauncher.batteryPercent() },
                                readSignal = { rideLauncher.signalLevel() }
                            )
                        }

                        CopilotScreen.Brain -> {
                            val demo by engine.brainDemo.collectAsState()
                            val status = displayedVoiceState.status
                            // El error se muestra un momento y vuelve al reposo.
                            var errorShown by remember { mutableStateOf(false) }
                            LaunchedEffect(status) {
                                errorShown = status is VoiceRecognitionStatus.Error
                                if (errorShown) {
                                    kotlinx.coroutines.delay(ERROR_SHOWN_MS)
                                    errorShown = false
                                }
                            }
                            val mood = when {
                                audioState.isSpeaking -> BrainMood.Speaking
                                status is VoiceRecognitionStatus.Processing -> BrainMood.Thinking
                                displayedVoiceState.isListening || bluetoothState.isScoConnecting -> BrainMood.Listening
                                errorShown -> BrainMood.Error
                                else -> BrainMood.Rest
                            }
                            BrainScreen(
                                mood = mood,
                                level = { if (audioState.isSpeaking) audioState.speechAmplitude else displayedVoiceState.audioLevel },
                                caption = when (mood) {
                                    BrainMood.Rest, BrainMood.Speaking -> ""
                                    BrainMood.Listening -> displayedVoiceState.partialText.ifBlank { mood.label }
                                    else -> mood.label
                                },
                                moving = rideState.moving,
                                yielding = GuidanceParser.isNearTurn(guidance?.distanceMeters, rideState.speedKmh),
                                demo = demo,
                                onTalk = toggleVoiceListening,
                                onNext = { engine.music.nextTrack() },
                                onPrevious = { engine.music.previousTrack() },
                                onMenu = { engine.screen.value = CopilotScreen.Home },
                                readBattery = { rideLauncher.batteryPercent() }
                            )
                        }

                        CopilotScreen.Music -> {
                            val nowPlaying by engine.music.nowPlaying.collectAsState()
                            MusicPlayerScreen(
                                nowPlaying = nowPlaying,
                                onBack = {
                                    // Andando se vuelve al tablero; detenido, al menú.
                                    engine.screen.value =
                                        if (rideState.moving || guidance != null) CopilotScreen.Ride else CopilotScreen.Home
                                },
                                canType = !rideState.moving,
                                onTypingBlocked = { engine.say(STOPPED_ONLY_PHRASE) },
                                onPlayPause = { engine.music.togglePlayPause() },
                                onNext = { engine.music.nextTrack() },
                                onPrevious = { engine.music.previousTrack() },
                                onSeek = { engine.music.seekTo(it) },
                                onExtra = { engine.music.runExtra(it) },
                                onSearch = { engine.music.playFromSearch(it) },
                                onOpenApp = { engine.music.openPlayerApp() },
                                readBattery = { rideLauncher.batteryPercent() },
                                readSignal = { rideLauncher.signalLevel() }
                            )
                        }

                        CopilotScreen.Settings -> {
                            CopilotDashboardScreen(
                                permissionsState = permissionsState,
                                isServiceRunning = isServiceRunning,
                                serviceError = serviceError,
                                audioState = audioState,
                                bluetoothState = bluetoothState,
                                voiceState = displayedVoiceState,
                                useFastVoskOnIntercom = useFastVoskOnIntercom,
                                voskModelState = voskModelState,
                                voskEngineState = voskLiveState.engineState,
                                lastCommandExecution = lastCommandExecution,
                                whatsAppState = whatsAppState,
                                onNavigateBack = {
                                    engine.screen.value = CopilotScreen.Home
                                },
                                onRequestPostNotifications = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        notificationPermissionLauncher.launch(
                                            Manifest.permission.POST_NOTIFICATIONS
                                        )
                                    }
                                },
                                onRequestRecordAudio = {
                                    recordAudioPermissionLauncher.launch(
                                        Manifest.permission.RECORD_AUDIO
                                    )
                                },
                                onRequestBluetoothConnect = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                        bluetoothPermissionLauncher.launch(
                                            Manifest.permission.BLUETOOTH_CONNECT
                                        )
                                    }
                                },
                                onOpenNotificationListenerSettings = {
                                    PermissionUtils.openNotificationListenerSettings(
                                        this@MainActivity
                                    )
                                },
                                onOpenAppSettings = {
                                    PermissionUtils.openAppDetailsSettings(this@MainActivity)
                                },
                                onToggleService = {
                                    if (isServiceRunning) {
                                        CopilotService.stop(this@MainActivity)
                                    } else if (
                                        PermissionUtils.hasRecordAudioPermission(this@MainActivity)
                                    ) {
                                        CopilotService.start(this@MainActivity)
                                    } else {
                                        pendingStartServiceAfterMic = true
                                        recordAudioPermissionLauncher.launch(
                                            Manifest.permission.RECORD_AUDIO
                                        )
                                    }
                                },
                                onToggleVoiceListening = toggleVoiceListening,
                                onToggleFastVoskOnIntercom = { enabled ->
                                    useFastVoskOnIntercom = enabled
                                    engine.useFastVoskOnIntercom = enabled
                                },
                                onDownloadVoskModel = {
                                    engine.voskModel.downloadModel()
                                },
                                onClearVoiceHistory = {
                                    engine.voice.clearHistory()
                                },
                                onSelectVoice = { voiceId ->
                                    engine.audio.selectVoice(
                                        voiceId = voiceId,
                                        useCommunicationChannel = engine.bluetooth.state.value.isScoActive
                                    )
                                },
                                onOpenSystemTtsSettings = {
                                    PermissionUtils.openTtsSettings(this@MainActivity)
                                },
                                onTestSpeech = { phrase ->
                                    engine.audio.speak(
                                        text = phrase,
                                        useCommunicationChannel = engine.bluetooth.state.value.isScoActive
                                    )
                                },
                                onTestSpeechOnHome = { phrase ->
                                    engine.screen.value = CopilotScreen.Home
                                    engine.audio.speak(
                                        text = phrase,
                                        useCommunicationChannel = engine.bluetooth.state.value.isScoActive
                                    )
                                },
                                onStopSpeech = {
                                    engine.audio.stop()
                                },
                                isKioskEnabled = kioskEnabled,
                                onToggleKiosk = {
                                    rideLauncher.setKioskEnabled(it)
                                    kioskEnabled = it
                                    rideLauncher.applyKiosk(this@MainActivity)
                                    applyImmersive()
                                },
                                onRestoreApps = { rideLauncher.restoreHiddenApps() },
                                onOpenSystemSettings = { rideLauncher.openSystemSettings() },
                                mountLockStatus = mountLockStatus,
                                mountLockPin = mountLockPin,
                                onSaveMountLockPin = {
                                    if (mountLock.savePin(it)) {
                                        mountLockPin = it.trim()
                                        // El servicio pudo arrancar antes de que hubiera PIN: se le pide reintentar.
                                        if (CopilotService.isRunning.value) CopilotService.start(applicationContext)
                                    }
                                    mountLockStatus = mountLock.status()
                                },
                                ridePrefs = engine.prefs,
                                onOpenBrain = { engine.showBrain(it) },
                                fuel = rideState.fuel,
                                onTankFilled = { engine.ride.tankFilled() },
                                onFuelChanged = { engine.ride.refreshFuel() },
                                homeAddress = homeAddress,
                                workAddress = workAddress,
                                onSaveHome = {
                                    engine.maps.saveHomeAddress(it)
                                    homeAddress = it
                                },
                                onSaveWork = {
                                    engine.maps.saveWorkAddress(it)
                                    workAddress = it
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    /** Tecla de asistente o casco con Vectra a la vista. */
    private fun onExternalVoiceTrigger() {
        if (PermissionUtils.hasRecordAudioPermission(this)) {
            engine.startActiveVoiceCapture()
        } else {
            externalVoiceTrigger.value = System.currentTimeMillis()
        }
    }

    private fun autoStartCopilotService() {
        if (serviceAutoStarted || CopilotService.isRunning.value) return
        if (!PermissionUtils.hasRecordAudioPermission(this)) return
        serviceAutoStarted = true
        CopilotService.start(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleVoiceLaunchIntent(intent)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOICE_ASSIST ||
            keyCode == KeyEvent.KEYCODE_ASSIST ||
            keyCode == KeyEvent.KEYCODE_HEADSETHOOK
        ) {
            Log.i(TAG, "Botón físico de voz/casco detectado (keyCode=$keyCode).")
            onExternalVoiceTrigger()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun handleVoiceLaunchIntent(intent: Intent?) {
        // VoiceTriggerActivity la abre solo cuando falta el permiso de micrófono.
        if (intent?.getBooleanExtra(EXTRA_REQUEST_VOICE, false) == true) {
            intent.removeExtra(EXTRA_REQUEST_VOICE)
            onExternalVoiceTrigger()
        }
    }

    companion object {
        private const val TAG = "Vectra.Main"
        const val EXTRA_REQUEST_VOICE = "com.vectra.app.REQUEST_VOICE"
        private const val ERROR_SHOWN_MS = 3_000L
        private const val STOPPED_ONLY_PHRASE = "Disponible con la moto detenida."
    }
}
