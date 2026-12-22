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
import com.vectra.app.audio.AudioDuckingController
import com.vectra.app.audio.AudioHelper
import com.vectra.app.audio.BluetoothAudioHelper
import com.vectra.app.media.MapsNavigationHelper
import com.vectra.app.admin.MountLockController
import com.vectra.app.admin.RideLauncherController
import com.vectra.app.media.MusicControllerHelper
import com.vectra.app.service.CopilotService
import com.vectra.app.service.WhatsAppListenerService
import com.vectra.app.ui.BootSplashView
import com.vectra.app.ui.CopilotDashboardScreen
import com.vectra.app.ui.CopilotHomeScreen
import com.vectra.app.ui.MusicPlayerScreen
import com.vectra.app.ui.theme.VectraTheme
import com.vectra.app.util.PermissionUtils
import com.vectra.app.voice.VoiceCommandHelper
import com.vectra.app.voice.VoiceCommandRouter
import com.vectra.app.voice.VoiceRecognitionStatus
import com.vectra.app.voice.VoskAudioInputMode
import com.vectra.app.voice.VoskModelManager
import com.vectra.app.voice.VoskModelState
import com.vectra.app.voice.VoskWakeWordEngine
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicBoolean

private enum class CopilotScreen {
    Home,
    Music,
    Settings
}

class MainActivity : ComponentActivity() {

    private lateinit var audioDuckingController: AudioDuckingController
    private lateinit var audioHelper: AudioHelper
    private lateinit var bluetoothAudioHelper: BluetoothAudioHelper
    private lateinit var musicControllerHelper: MusicControllerHelper
    private lateinit var mapsNavigationHelper: MapsNavigationHelper
    private lateinit var rideLauncher: RideLauncherController
    private lateinit var voiceCommandRouter: VoiceCommandRouter
    private lateinit var voiceCommandHelper: VoiceCommandHelper
    private lateinit var voskModelManager: VoskModelManager
    private lateinit var voskWakeWordEngine: VoskWakeWordEngine

    private val externalVoiceTrigger = MutableStateFlow(0L)
    private val continuousLoopIsRetryTurn = AtomicBoolean(false)

    @Volatile
    private var useFastVoskOnIntercomFlag: Boolean = true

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
        val kiosk = ::rideLauncher.isInitialized && rideLauncher.isDeviceOwner() && rideLauncher.isKioskEnabled()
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
        if (hasFocus && ::rideLauncher.isInitialized) {
            rideLauncher.applyKiosk(this)
            applyImmersive()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        fun mark(step: String) =
            Log.i("Vectra.Startup", "$step a los ${android.os.SystemClock.elapsedRealtime() - startedAt} ms")
        val appPrefs = applicationContext.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        useFastVoskOnIntercomFlag = appPrefs.getBoolean(PREF_FAST_VOSK_SCO, true)

        audioDuckingController = AudioDuckingController(applicationContext)
        rideLauncher = RideLauncherController(applicationContext)
        applyImmersive()
        audioHelper = AudioHelper(
            context = applicationContext,
            lazyEngine = rideLauncher.isDeviceOwner(),
            externalDuckingController = audioDuckingController
        )
        bluetoothAudioHelper = BluetoothAudioHelper(applicationContext)
        musicControllerHelper = MusicControllerHelper(applicationContext)
        mapsNavigationHelper = MapsNavigationHelper(applicationContext)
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
        voiceCommandRouter = VoiceCommandRouter(
            musicController = musicControllerHelper,
            audioHelper = audioHelper,
            duckingController = audioDuckingController,
            mapsController = mapsNavigationHelper,
            placesFinder = com.vectra.app.media.NearbyPlacesFinder(applicationContext)
        )
        voiceCommandHelper = VoiceCommandHelper(
            context = applicationContext,
            prewarmRecognizer = !rideLauncher.isDeviceOwner(),
            onWakeWordDetected = {
                val usingSco = bluetoothAudioHelper.state.value.isScoActive
                audioDuckingController.beginInteraction()
                audioHelper.speak("Te escucho.", useCommunicationChannel = usingSco)
            },
            onReadyForSpeech = {
                if (!audioHelper.state.value.isReady) {
                    bluetoothAudioHelper.playReadyBeep()
                } else if (!bluetoothAudioHelper.state.value.isScoActive) {
                    audioDuckingController.beginInteraction()
                }
            },
            onCommandCandidatesRecognized = { candidates ->
                val inSco = bluetoothAudioHelper.state.value.isScoActive
                voiceCommandRouter.handleTranscriptCandidates(
                    candidates = candidates,
                    inActiveScoSession = inSco,
                    onCloseScoSession = { afterA2dp -> finishScoTurn(afterA2dp) },
                    onListenAgain = { voiceCommandHelper.startListening() }
                )
            },
            onActiveSessionEndedWithoutResult = {
                endTurnWithoutCommand()
            }
        )
        // Sin palabra de activación: el reconocedor del sistema nunca queda escuchando en espera.
        voiceCommandHelper.setStandbyPaused(true)
        voskModelManager = VoskModelManager(applicationContext)
        voskWakeWordEngine = VoskWakeWordEngine(
            context = applicationContext,
            onWakeWordActivated = { inputMode ->
                continuousLoopIsRetryTurn.set(false)
                val usingSco = (inputMode == VoskAudioInputMode.BLUETOOTH_SCO) &&
                    bluetoothAudioHelper.state.value.isScoActive
                if (usingSco) {
                    // Promovemos standby SCO a conversación activa en 0 ms
                    bluetoothAudioHelper.openIntercomMic(isPassiveStandby = false) {}
                }
                audioDuckingController.beginInteraction()
                audioHelper.speak("Te escucho.", useCommunicationChannel = usingSco)
            },
            onCommandCaptured = { commandText, inputMode ->
                val isRetry = continuousLoopIsRetryTurn.getAndSet(false)
                val inSco = (inputMode == VoskAudioInputMode.BLUETOOTH_SCO) &&
                    bluetoothAudioHelper.state.value.isScoActive
                routeCapturedVoskCommand(
                    commandText = commandText,
                    inSco = inSco,
                    allowRetry = !isRetry
                )
            },
            onCommandCancelled = {
                continuousLoopIsRetryTurn.set(false)
                endTurnWithoutCommand()
            }
        )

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
                var currentScreen by remember { mutableStateOf(CopilotScreen.Home) }
                var isActivityResumed by remember { mutableStateOf(false) }
                var useFastVoskOnIntercom by remember {
                    mutableStateOf(useFastVoskOnIntercomFlag)
                }
                var permissionsState by remember {
                    mutableStateOf(PermissionUtils.checkPermissions(this))
                }
                var pendingStartServiceAfterMic by remember { mutableStateOf(false) }
                var pendingStartVoiceAfterMic by remember { mutableStateOf(false) }
                var homeAddress by remember { mutableStateOf(mapsNavigationHelper.homeAddress().orEmpty()) }
                var workAddress by remember { mutableStateOf(mapsNavigationHelper.workAddress().orEmpty()) }
                val mountLock = remember { MountLockController(applicationContext) }
                var mountLockPin by remember { mutableStateOf(mountLock.pin()) }
                var mountLockStatus by remember { mutableStateOf(mountLock.status()) }
                var kioskEnabled by remember { mutableStateOf(rideLauncher.isDeviceOwner() && rideLauncher.isKioskEnabled()) }

                // En modo tablero, "atrás" en la pantalla principal no cierra Vectra.
                BackHandler(enabled = currentScreen == CopilotScreen.Home && kioskEnabled) {}
                BackHandler(enabled = currentScreen != CopilotScreen.Home) {
                    currentScreen = CopilotScreen.Home
                }

                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_RESUME -> {
                                isActivityResumed = true
                                permissionsState = PermissionUtils.checkPermissions(this@MainActivity)
                                musicControllerHelper.refreshSessionMonitoring()
                                bluetoothAudioHelper.refreshConnectedIntercom()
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
                val audioState by audioHelper.state.collectAsState()
                val bluetoothState by bluetoothAudioHelper.state.collectAsState()
                val voiceState by voiceCommandHelper.state.collectAsState()
                val voskModelState by voskModelManager.state.collectAsState()
                val voskLiveState by voskWakeWordEngine.liveState.collectAsState()
                val isMusicPlaying by musicControllerHelper.isMusicPlaying.collectAsState()
                val lastCommandExecution by voiceCommandRouter.lastExecution.collectAsState()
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
                    bluetoothAudioHelper.refreshConnectedIntercom()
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
                            startActiveVoiceCapture()
                        }
                    } else {
                        pendingStartServiceAfterMic = false
                        pendingStartVoiceAfterMic = false
                    }
                }

                // Activación pedida sin permiso de micrófono todavía: lo pedimos y seguimos al concederse
                LaunchedEffect(voiceTriggerToken) {
                    if (voiceTriggerToken > 0L) {
                        currentScreen = CopilotScreen.Home
                        if (PermissionUtils.hasRecordAudioPermission(this@MainActivity)) {
                            startActiveVoiceCapture()
                        } else {
                            pendingStartVoiceAfterMic = true
                            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                }

                // Descarga única y precarga en RAM del modelo offline Vosk + ambos reconocedores FST
                LaunchedEffect(useFastVoskOnIntercom, voskModelState) {
                    when (val modelState = voskModelState) {
                        VoskModelState.NotDownloaded -> {
                            if (useFastVoskOnIntercom) {
                                voskModelManager.ensureModelReady()
                            }
                        }

                        is VoskModelState.Ready -> {
                            voskWakeWordEngine.preloadModel(modelState.modelPath)
                        }

                        else -> Unit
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
                    if (bluetoothState.isScoConnecting) {
                        bluetoothAudioHelper.closeIntercomMic()
                        audioDuckingController.endInteraction()
                    } else if (voskLiveState.isCapturingCommand) {
                        voskWakeWordEngine.stopCommandCapture()
                    } else if (voiceState.isListening) {
                        voiceCommandHelper.stopListening()
                        finishIdleScoOrClose()
                        audioDuckingController.endInteraction()
                    } else if (PermissionUtils.hasRecordAudioPermission(this@MainActivity)) {
                        startActiveVoiceCapture()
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
                                    if (audioState.isSpeaking) {
                                        audioHelper.stop()
                                        finishIdleScoOrClose()
                                        audioDuckingController.endInteraction()
                                    } else {
                                        toggleVoiceListening()
                                    }
                                },
                                onOpenSettings = {
                                    audioHelper.ensureEngineLoaded()
                                    currentScreen = CopilotScreen.Settings
                                },
                                dockApps = rideLauncher.dockApps(),
                                onLaunchApp = {
                                    // La música se maneja desde el reproductor propio; la app
                                    // real solo se abre si el usuario lo pide desde ahí.
                                    if (it.packageName == RideLauncherController.PKG_MUSIC) {
                                        musicControllerHelper.refreshSessionMonitoring()
                                        currentScreen = CopilotScreen.Music
                                    } else {
                                        rideLauncher.launch(it.packageName)
                                    }
                                },
                                readBattery = { rideLauncher.batteryPercent() },
                                readSignal = { rideLauncher.signalLevel() },
                                readBrightness = { rideLauncher.brightnessPercent() },
                                onStepBrightness = { rideLauncher.stepBrightness(it) }
                            )
                        }

                        CopilotScreen.Music -> {
                            val nowPlaying by musicControllerHelper.nowPlaying.collectAsState()
                            MusicPlayerScreen(
                                nowPlaying = nowPlaying,
                                onBack = { currentScreen = CopilotScreen.Home },
                                onPlayPause = { musicControllerHelper.togglePlayPause() },
                                onNext = { musicControllerHelper.nextTrack() },
                                onPrevious = { musicControllerHelper.previousTrack() },
                                onSeek = { musicControllerHelper.seekTo(it) },
                                onExtra = { musicControllerHelper.runExtra(it) },
                                onSearch = { musicControllerHelper.playFromSearch(it) },
                                onOpenApp = { musicControllerHelper.openPlayerApp() },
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
                                    currentScreen = CopilotScreen.Home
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
                                    useFastVoskOnIntercomFlag = enabled
                                    appPrefs.edit().putBoolean(PREF_FAST_VOSK_SCO, enabled).apply()
                                },
                                onDownloadVoskModel = {
                                    voskModelManager.downloadModel()
                                },
                                onClearVoiceHistory = {
                                    voiceCommandHelper.clearHistory()
                                },
                                onSelectVoice = { voiceId ->
                                    audioHelper.selectVoice(
                                        voiceId = voiceId,
                                        useCommunicationChannel = bluetoothAudioHelper.state.value.isScoActive
                                    )
                                },
                                onOpenSystemTtsSettings = {
                                    PermissionUtils.openTtsSettings(this@MainActivity)
                                },
                                onTestSpeech = { phrase ->
                                    audioHelper.speak(
                                        text = phrase,
                                        useCommunicationChannel = bluetoothAudioHelper.state.value.isScoActive
                                    )
                                },
                                onTestSpeechOnHome = { phrase ->
                                    currentScreen = CopilotScreen.Home
                                    audioHelper.speak(
                                        text = phrase,
                                        useCommunicationChannel = bluetoothAudioHelper.state.value.isScoActive
                                    )
                                },
                                onStopSpeech = {
                                    audioHelper.stop()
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
                                homeAddress = homeAddress,
                                workAddress = workAddress,
                                onSaveHome = {
                                    mapsNavigationHelper.saveHomeAddress(it)
                                    homeAddress = it
                                },
                                onSaveWork = {
                                    mapsNavigationHelper.saveWorkAddress(it)
                                    workAddress = it
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    private fun startSingleScoCaptureSession(
        modelPath: String,
        greeted: Boolean,
        allowRetry: Boolean,
        audioGate: (() -> Boolean)? = null,
        onRealAudioStarted: (() -> Unit)? = null
    ) {
        voskWakeWordEngine.captureSingleCommandOnSco(
            modelPath = modelPath,
            audioGate = audioGate,
            onRealAudioStarted = onRealAudioStarted,
            onMicReady = {
                if (!greeted) {
                    bluetoothAudioHelper.playReadyBeep()
                }
            },
            onCommandResult = { commandText ->
                if (!commandText.isNullOrBlank()) {
                    routeCapturedVoskCommand(
                        commandText = commandText,
                        inSco = bluetoothAudioHelper.state.value.isScoActive,
                        allowRetry = allowRetry
                    )
                } else {
                    endTurnWithoutCommand()
                }
            },
            onUnavailable = {
                voiceCommandHelper.startListening()
            }
        )
    }

    private fun routeCapturedVoskCommand(
        commandText: String,
        inSco: Boolean,
        allowRetry: Boolean
    ) {
        voiceCommandHelper.recordExternalCommand(commandText)
        val listenAgain: () -> Unit = { listenAgain(inSco) }
        val retryCallback: (() -> Unit)? = if (allowRetry) listenAgain else null

        voiceCommandRouter.handleTranscript(
            transcript = commandText,
            inActiveScoSession = inSco,
            onImmediateRetry = retryCallback,
            onCloseScoSession = { afterA2dp -> finishScoTurn(afterA2dp) },
            onListenAgain = listenAgain
        )
    }

    /** Otra escucha dentro del mismo turno: para repetir o para contestar una pregunta. */
    private fun listenAgain(inSco: Boolean) {
        if (voskWakeWordEngine.isContinuousLoopRunning()) {
            continuousLoopIsRetryTurn.set(true)
            voskWakeWordEngine.triggerCommandCapture()
        } else {
            val readyModelPath =
                (voskModelManager.state.value as? VoskModelState.Ready)?.modelPath
            if (inSco && useFastVoskOnIntercomFlag && readyModelPath != null) {
                startSingleScoCaptureSession(
                    modelPath = readyModelPath,
                    greeted = true,
                    allowRetry = false
                )
            } else {
                voiceCommandHelper.startListening()
            }
        }
    }

    /**
     * Inicia un turno de voz: con intercomunicador abre su micrófono (canal de llamada) y suena el
     * earcon de activación; sin intercomunicador usa el micrófono del teléfono.
     * Es la acción del doble toque en el botón de llamada del casco y de tocar las ondas.
     */
    private fun startActiveVoiceCapture(fromHeadsetVoiceCommand: Boolean = false) {
        continuousLoopIsRetryTurn.set(false)
        audioHelper.stop()

        if (bluetoothAudioHelper.state.value.isIntercomConnected) {
            // Pausamos la música en el acto mientras se abre el canal del casco en paralelo.
            audioDuckingController.beginInteraction()
            voskWakeWordEngine.stopForImmediateMicHandoff()
            val readyModelPath = (voskModelManager.state.value as? VoskModelState.Ready)?.modelPath

            if (fromHeadsetVoiceCommand && useFastVoskOnIntercomFlag && readyModelPath != null) {
                // Doble toque: el usuario empieza a hablar apenas suena el bip del intercomunicador.
                // La captura se abre ya y empieza a usar audio en cuanto el casco lo entrega.
                startSingleScoCaptureSession(
                    modelPath = readyModelPath,
                    greeted = true,
                    allowRetry = true,
                    audioGate = { bluetoothAudioHelper.isHelmetAudioUp() },
                    // Senal "te escucho" en el instante en que el casco entrega audio real.
                    onRealAudioStarted = {
                        audioHelper.speak("Te escucho.", useCommunicationChannel = true)
                    }
                )
                bluetoothAudioHelper.openIntercomMic(
                    isPassiveStandby = false,
                    fromHeadsetVoiceCommand = true
                ) { usingBtSco ->
                    if (!usingBtSco) {
                        voskWakeWordEngine.stopForImmediateMicHandoff()
                        voiceCommandHelper.startListening()
                    }
                }
                return
            }

            bluetoothAudioHelper.openIntercomMic(
                isPassiveStandby = false,
                fromHeadsetVoiceCommand = fromHeadsetVoiceCommand
            ) { usingBtSco ->
                // Con el doble toque el intercomunicador ya hace su propio bip: no lo duplicamos.
                val signaled = fromHeadsetVoiceCommand ||
                    audioHelper.speak("Te escucho.", useCommunicationChannel = usingBtSco)
                if (usingBtSco && useFastVoskOnIntercomFlag && readyModelPath != null) {
                    startSingleScoCaptureSession(
                        modelPath = readyModelPath,
                        greeted = signaled,
                        allowRetry = true
                    )
                } else {
                    voiceCommandHelper.startListening()
                }
            }
        } else {
            audioDuckingController.beginInteraction()
            voskWakeWordEngine.stopForImmediateMicHandoff()
            audioHelper.speak("Te escucho.", useCommunicationChannel = false)
            voiceCommandHelper.startListening()
        }
    }

    /** Orden del intercomunicador (doble toque) o tecla de asistente: arranca sin pasar por Compose. */
    private fun onExternalVoiceTrigger(fromHeadsetVoiceCommand: Boolean) {
        if (PermissionUtils.hasRecordAudioPermission(this)) {
            startActiveVoiceCapture(fromHeadsetVoiceCommand)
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

    /** Cierra el turno: vuelve la música en estéreo en cuanto se cierra el canal del casco. */
    private fun finishScoTurn(afterA2dp: () -> Unit) {
        bluetoothAudioHelper.closeIntercomMic(onA2dpSettled = afterA2dp)
    }

    private fun finishIdleScoOrClose() {
        bluetoothAudioHelper.closeIntercomMic()
    }

    /** Terminó la escucha sin comando: sonido de cierre y vuelta a la música. */
    private fun endTurnWithoutCommand() {
        val finish = {
            finishIdleScoOrClose()
            audioDuckingController.endInteraction()
        }
        // Si la app había hecho una pregunta, no se abandona: se vuelve a preguntar.
        val inSco = bluetoothAudioHelper.state.value.isScoActive
        if (voiceCommandRouter.handleEmptyTurn(inSco, { listenAgain(inSco) }, finish)) return
        // Sin comando no hablamos: la vuelta de la musica es aviso suficiente.
        finish()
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
            onExternalVoiceTrigger(fromHeadsetVoiceCommand = false)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun handleVoiceLaunchIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VOICE_COMMAND) {
            Log.i(TAG, "Intent ACTION_VOICE_COMMAND recibido desde el intercomunicador Bluetooth.")
            onExternalVoiceTrigger(fromHeadsetVoiceCommand = true)
        }
    }

    override fun onDestroy() {
        voskWakeWordEngine.release()
        voskModelManager.release()
        voiceCommandHelper.destroy()
        bluetoothAudioHelper.release()
        musicControllerHelper.release()
        audioHelper.release()
        audioDuckingController.release()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Vectra.Main"
        private const val PREFS_NAME = "vectra_prefs"
        private const val PREF_FAST_VOSK_SCO = "fast_vosk_sco_enabled"
    }
}
