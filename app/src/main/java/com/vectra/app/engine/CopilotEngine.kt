package com.vectra.app.engine

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.vectra.app.MainActivity
import com.vectra.app.admin.RideLauncherController
import com.vectra.app.audio.AudioDuckingController
import com.vectra.app.audio.AudioHelper
import com.vectra.app.audio.BluetoothAudioHelper
import com.vectra.app.media.MapsNavigationHelper
import com.vectra.app.media.MusicControllerHelper
import com.vectra.app.media.NearbyPlacesFinder
import com.vectra.app.ride.AnnounceMode
import com.vectra.app.ride.GuidanceParser
import com.vectra.app.ride.MapsGuidance
import com.vectra.app.ride.RideMonitor
import com.vectra.app.ride.RidePrefs
import com.vectra.app.ride.VectraNavigator
import com.vectra.app.service.WhatsAppListenerService
import com.vectra.app.service.WhatsAppMessage
import com.vectra.app.voice.InboxMessage
import com.vectra.app.voice.RideActions
import com.vectra.app.voice.VoiceCommandHelper
import com.vectra.app.voice.VoiceCommandRouter
import com.vectra.app.voice.VoskAudioInputMode
import com.vectra.app.voice.VoskModelManager
import com.vectra.app.voice.VoskModelState
import com.vectra.app.voice.VoskWakeWordEngine
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

enum class CopilotScreen { Home, Settings }

/**
 * El copiloto: voz, audio, Bluetooth, música, navegación y ruta. Vive lo que vive el proceso (que
 * [com.vectra.app.service.CopilotService] mantiene en pie) y no depende de que haya una pantalla
 * abierta: MainActivity solo lo muestra. Usar desde el hilo principal.
 */
class CopilotEngine private constructor(private val app: Context) {

    val prefs = RidePrefs(app)
    val ducking = AudioDuckingController(app)
    val launcher = RideLauncherController(app)
    val audio = AudioHelper(app, lazyEngine = launcher.isDeviceOwner(), externalDuckingController = ducking)
    val bluetooth = BluetoothAudioHelper(app)
    val music = MusicControllerHelper(app)
    val maps = MapsNavigationHelper(app)
    val ride = RideMonitor(app, prefs)
    private val places = NearbyPlacesFinder(app)
    val navigator = VectraNavigator(app as android.app.Application, prefs, places::currentLocation)
    val voskModel = VoskModelManager(app)

    /** Pantalla de Vectra a mostrar. Está acá para que la voz y la ruta puedan cambiarla. */
    val screen = MutableStateFlow(CopilotScreen.Home)

    /** Tarjetas a la vista y guardadas en el haz. */
    val cards = MutableStateFlow(CardShelf())

    /** Muestra de los estados del cerebro, sin voz. */
    val brainDemo = MutableStateFlow(false)

    fun showBrain(demo: Boolean) {
        brainDemo.value = demo
        showScreen(CopilotScreen.Home)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private val appPrefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val continuousLoopIsRetryTurn = AtomicBoolean(false)

    var useFastVoskOnIntercom: Boolean = appPrefs.getBoolean(PREF_FAST_VOSK_SCO, true)
        set(value) {
            field = value
            appPrefs.edit().putBoolean(PREF_FAST_VOSK_SCO, value).apply()
            if (value) voskModel.ensureModelReady()
        }

    private class Prompt(val key: String, val expiresAt: Long, val start: (inSco: Boolean) -> Unit)

    /** Avisos que esperan un buen momento para decirse. */
    private val prompts = ArrayDeque<Prompt>()
    private var fuelOffered = false
    private var drainScheduled = false

    /** Solo para probar en el banco, sin casco conectado (ver MaintenanceReceiver). */
    var allowPromptsWithoutIntercom = false

    private val rideActions = object : RideActions {
        override fun showDashboard() = showScreen(CopilotScreen.Home)

        override fun showMusic() {
            cards.update { it.show(RideCard.Music) }
        }

        override fun endNavigation(): Boolean =
            MapsGuidance.guidance.value != null && MapsGuidance.exit()

        override fun navigationStatus(): String {
            val g = MapsGuidance.guidance.value ?: return "No hay ninguna navegación en curso."
            val parts = listOfNotNull(
                g.remainingDistance.takeIf { it.isNotEmpty() }?.let { "Faltan ${spokenUnits(it)}" },
                g.arrival.takeIf { it.isNotEmpty() }?.let { "llegás a las $it" }
            )
            return if (parts.isEmpty()) "No tengo el dato de cuánto falta." else parts.joinToString(", ") + "."
        }

        override fun fuelStatus(): String = ride.state.value.fuel.spoken()

        override fun tankFilled(): String {
            ride.tankFilled()
            fuelOffered = false
            val fuel = ride.state.value.fuel
            return if (fuel.configured) "Listo. Cuento ${fuel.rangeKm} kilómetros desde ahora." else "Listo. Cuento los kilómetros desde ahora."
        }

        override fun unreadMessages(): List<InboxMessage> =
            WhatsAppListenerService.state.value.unread.map { InboxMessage(it.chatKey, it.sender, it.text, it.group) }

        override fun markRead(chatKey: String) = WhatsAppListenerService.markRead(chatKey)
        override fun canReply(chatKey: String) = WhatsAppListenerService.canReply(chatKey)
        override fun reply(chatKey: String, text: String) = WhatsAppListenerService.reply(app, chatKey, text)
        override fun quickReplies(): List<String> = prefs.quickReplies
    }

    val router = VoiceCommandRouter(
        musicController = music,
        audioHelper = audio,
        duckingController = ducking,
        mapsController = maps,
        placesFinder = places,
        rideActions = rideActions
    )

    val voice: VoiceCommandHelper = VoiceCommandHelper(
        context = app,
        prewarmRecognizer = !launcher.isDeviceOwner(),
        onReadyForSpeech = {
            if (!audio.state.value.isReady) {
                bluetooth.playReadyBeep()
            } else if (!bluetooth.state.value.isScoActive) {
                ducking.beginInteraction()
            }
        },
        onCommandCandidatesRecognized = { candidates ->
            router.handleTranscriptCandidates(
                candidates = candidates,
                inActiveScoSession = bluetooth.state.value.isScoActive,
                onCloseScoSession = ::finishScoTurn,
                onListenAgain = { listenWithSystemRecognizer() }
            )
        },
        onActiveSessionEndedWithoutResult = { endTurnWithoutCommand() }
    )

    val vosk: VoskWakeWordEngine = VoskWakeWordEngine(
        context = app,
        onWakeWordActivated = { inputMode ->
            continuousLoopIsRetryTurn.set(false)
            val usingSco = inputMode == VoskAudioInputMode.BLUETOOTH_SCO && bluetooth.state.value.isScoActive
            if (usingSco) bluetooth.openIntercomMic(isPassiveStandby = false) {}
            ducking.beginInteraction()
            audio.speak("Te escucho.", useCommunicationChannel = usingSco)
        },
        onCommandCaptured = { commandText, inputMode ->
            val isRetry = continuousLoopIsRetryTurn.getAndSet(false)
            routeCapturedVoskCommand(
                commandText = commandText,
                inSco = inputMode == VoskAudioInputMode.BLUETOOTH_SCO && bluetooth.state.value.isScoActive,
                allowRetry = !isRetry
            )
        },
        onCommandCancelled = {
            continuousLoopIsRetryTurn.set(false)
            endTurnWithoutCommand()
        }
    )

    private fun listenWithSystemRecognizer() = voice.startListening()

    init {
        // Sin palabra de activación: el reconocedor del sistema nunca queda escuchando en espera.
        voice.setStandbyPaused(true)
        if (useFastVoskOnIntercom) voskModel.ensureModelReady()
        ride.start()
        maps.ownNavigation = navigator::navigate
        scope.launch {
            // El mapa vive en Vectra: al arrancar la ruta tiene que estar a la vista.
            navigator.active.collect { if (it) showScreen(CopilotScreen.Home) }
        }
        scope.launch {
            voskModel.state.collect { if (it is VoskModelState.Ready) vosk.preloadModel(it.modelPath) }
        }
        scope.launch {
            MapsGuidance.guidance.map { it != null }.distinctUntilChanged().collectLatest { navigating ->
                if (!navigating || navigator.active.value || !prefs.autoDashboard) return@collectLatest
                // Un momento para ver la ruta elegida en Maps; después sigue Vectra.
                delay(SHOW_ROUTE_MS)
                showScreen(CopilotScreen.Home)
            }
        }
        scope.launch {
            ride.state.map { it.moving }.distinctUntilChanged().collect { moving ->
                // Andando no hay Configuración. Solo cambia la pantalla de Vectra: si está Maps, no lo tapa.
                if (moving) screen.value = CopilotScreen.Home
            }
        }
        scope.launch {
            WhatsAppListenerService.incoming.collect { message ->
                val wanted = when (prefs.announceMode) {
                    AnnounceMode.ALL -> true
                    AnnounceMode.PRIORITY -> message.isPriority
                    AnnounceMode.OFF -> false
                }
                if (wanted) enqueueMessage(message)
            }
        }
        scope.launch {
            ride.state.map { it.fuel.low to it.moving }.distinctUntilChanged().collect { (low, moving) ->
                if (!low) fuelOffered = false
                if (low && moving && !fuelOffered) {
                    fuelOffered = true
                    enqueue(Prompt("fuel", expiresAt = Long.MAX_VALUE) { inSco ->
                        router.offerFuelStop(ride.state.value.fuel.spoken(), inSco, ::finishScoTurn) { listenAgain(inSco) }
                    })
                }
            }
        }
        Log.i(TAG, "Copiloto listo.")
    }

    // ---- Pantallas ----

    /** Trae Vectra al frente en la pantalla pedida. */
    fun showScreen(target: CopilotScreen) {
        screen.value = target
        try {
            app.startActivity(
                Intent(app, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            )
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo traer Vectra al frente.", e)
        }
    }

    /** Frase suelta, fuera de un turno de voz. */
    fun say(text: String) {
        if (!ducking.isInteractionActive()) audio.speak(text)
    }

    // ---- Avisos que inicia Vectra ----

    private fun enqueueMessage(message: WhatsAppMessage) {
        // Varios mensajes seguidos del mismo chat son un solo aviso.
        enqueue(Prompt(message.chatKey, SystemClock.elapsedRealtime() + MESSAGE_PROMPT_VALID_MS) { inSco ->
            val current = WhatsAppListenerService.state.value.unread.lastOrNull { it.chatKey == message.chatKey } ?: message
            router.announceMessage(
                InboxMessage(current.chatKey, current.sender, current.text, current.group),
                inSco, ::finishScoTurn
            ) { listenAgain(inSco) }
        })
    }

    private fun enqueue(prompt: Prompt) {
        if (prompts.any { it.key == prompt.key }) return
        prompts.addLast(prompt)
        scheduleDrain(PROMPT_SETTLE_MS)
    }

    private fun scheduleDrain(delayMs: Long) {
        if (drainScheduled) return
        drainScheduled = true
        handler.postDelayed({
            drainScheduled = false
            drainPrompts()
        }, delayMs)
    }

    private fun drainPrompts() {
        val now = SystemClock.elapsedRealtime()
        prompts.removeAll { it.expiresAt < now }
        // Leído en otro teléfono mientras esperaba.
        val unreadKeys = WhatsAppListenerService.state.value.unread.map { it.chatKey }.toSet()
        prompts.removeAll { it.key != "fuel" && it.key !in unreadKeys }
        if (prompts.isEmpty()) return
        if (canInterrupt()) {
            val prompt = prompts.removeFirst()
            openPromptTurn(prompt.start)
        }
        if (prompts.isNotEmpty()) scheduleDrain(PROMPT_RETRY_MS)
    }

    /** No se habla encima de otra cosa ni cerca de una maniobra. Sin casco, nadie escucharía. */
    private fun canInterrupt(): Boolean {
        val mode = app.getSystemService(AudioManager::class.java)?.mode ?: AudioManager.MODE_NORMAL
        val state = bluetooth.state.value
        return (state.isIntercomConnected || allowPromptsWithoutIntercom) &&
            !ducking.isInteractionActive() && !audio.state.value.isSpeaking && !voice.state.value.isListening &&
            !state.isScoActive && !state.isScoConnecting && mode == AudioManager.MODE_NORMAL &&
            !GuidanceParser.isNearTurn(MapsGuidance.guidance.value?.distanceMeters, ride.state.value.speedKmh)
    }

    private fun openPromptTurn(start: (inSco: Boolean) -> Unit) {
        ducking.beginInteraction()
        vosk.stopForImmediateMicHandoff()
        if (bluetooth.state.value.isIntercomConnected) {
            bluetooth.openIntercomMic(isPassiveStandby = false) { usingBtSco -> start(usingBtSco) }
        } else {
            start(false)
        }
    }

    // ---- Turno de voz ----

    private fun readyModelPath(): String? = (voskModel.state.value as? VoskModelState.Ready)?.modelPath

    private fun startSingleScoCaptureSession(
        modelPath: String,
        greeted: Boolean,
        allowRetry: Boolean,
        audioGate: (() -> Boolean)? = null,
        onRealAudioStarted: (() -> Unit)? = null
    ) {
        vosk.captureSingleCommandOnSco(
            modelPath = modelPath,
            audioGate = audioGate,
            onRealAudioStarted = onRealAudioStarted,
            onMicReady = { if (!greeted) bluetooth.playReadyBeep() },
            onCommandResult = { commandText ->
                if (!commandText.isNullOrBlank()) {
                    routeCapturedVoskCommand(commandText, bluetooth.state.value.isScoActive, allowRetry)
                } else {
                    endTurnWithoutCommand()
                }
            },
            onUnavailable = { voice.startListening() }
        )
    }

    private fun routeCapturedVoskCommand(commandText: String, inSco: Boolean, allowRetry: Boolean) {
        voice.recordExternalCommand(commandText)
        val again: () -> Unit = { listenAgain(inSco) }
        router.handleTranscript(
            transcript = commandText,
            inActiveScoSession = inSco,
            onImmediateRetry = if (allowRetry) again else null,
            onCloseScoSession = ::finishScoTurn,
            onListenAgain = again
        )
    }

    /** Otra escucha dentro del mismo turno: para repetir o para contestar una pregunta. */
    private fun listenAgain(inSco: Boolean) {
        if (vosk.isContinuousLoopRunning()) {
            continuousLoopIsRetryTurn.set(true)
            vosk.triggerCommandCapture()
            return
        }
        val model = readyModelPath()
        if (inSco && useFastVoskOnIntercom && model != null) {
            startSingleScoCaptureSession(model, greeted = true, allowRetry = false)
        } else {
            voice.startListening()
        }
    }

    /**
     * Inicia un turno de voz: con intercomunicador abre su micrófono (canal de llamada) y suena el
     * earcon de activación; sin intercomunicador usa el micrófono del teléfono.
     * Es la acción del doble toque en el botón de llamada del casco y de tocar las ondas.
     */
    fun startActiveVoiceCapture(fromHeadsetVoiceCommand: Boolean = false) {
        continuousLoopIsRetryTurn.set(false)
        audio.stop()

        if (!bluetooth.state.value.isIntercomConnected) {
            ducking.beginInteraction()
            vosk.stopForImmediateMicHandoff()
            audio.speak("Te escucho.", useCommunicationChannel = false)
            voice.startListening()
            return
        }

        // Pausamos la música en el acto mientras se abre el canal del casco en paralelo.
        ducking.beginInteraction()
        vosk.stopForImmediateMicHandoff()
        val model = readyModelPath()

        if (fromHeadsetVoiceCommand && useFastVoskOnIntercom && model != null) {
            // Doble toque: el usuario empieza a hablar apenas suena el bip del intercomunicador.
            // La captura se abre ya y empieza a usar audio en cuanto el casco lo entrega.
            startSingleScoCaptureSession(
                modelPath = model,
                greeted = true,
                allowRetry = true,
                audioGate = { bluetooth.isHelmetAudioUp() },
                // Señal "te escucho" en el instante en que el casco entrega audio real.
                onRealAudioStarted = { audio.speak("Te escucho.", useCommunicationChannel = true) }
            )
            bluetooth.openIntercomMic(isPassiveStandby = false, fromHeadsetVoiceCommand = true) { usingBtSco ->
                if (!usingBtSco) {
                    vosk.stopForImmediateMicHandoff()
                    voice.startListening()
                }
            }
            return
        }

        bluetooth.openIntercomMic(
            isPassiveStandby = false,
            fromHeadsetVoiceCommand = fromHeadsetVoiceCommand
        ) { usingBtSco ->
            // Con el doble toque el intercomunicador ya hace su propio bip: no lo duplicamos.
            val signaled = fromHeadsetVoiceCommand ||
                audio.speak("Te escucho.", useCommunicationChannel = usingBtSco)
            if (usingBtSco && useFastVoskOnIntercom && model != null) {
                startSingleScoCaptureSession(model, greeted = signaled, allowRetry = true)
            } else {
                voice.startListening()
            }
        }
    }

    /** Solo para probar en el banco (ver MaintenanceReceiver): atiende una frase como si se la hubiera oído. */
    fun simulateTranscript(text: String) {
        voice.cancel()
        ducking.beginInteraction()
        routeCapturedVoskCommand(text, inSco = false, allowRetry = false)
    }

    /** Corta el habla o la escucha en curso. Devuelve false si no había nada que cortar. */
    fun stopCurrentTurn(): Boolean {
        when {
            audio.state.value.isSpeaking -> {
                audio.stop()
                closeTurn()
            }
            bluetooth.state.value.isScoConnecting -> closeTurn()
            vosk.liveState.value.isCapturingCommand -> vosk.stopCommandCapture()
            voice.state.value.isListening -> {
                voice.stopListening()
                closeTurn()
            }
            else -> return false
        }
        return true
    }

    /** Cierra el turno: vuelve la música en estéreo en cuanto se cierra el canal del casco. */
    private fun finishScoTurn(afterA2dp: () -> Unit) = bluetooth.closeIntercomMic(onA2dpSettled = afterA2dp)

    private fun closeTurn() {
        bluetooth.closeIntercomMic()
        ducking.endInteraction()
    }

    /** Terminó la escucha sin comando: sonido de cierre y vuelta a la música. */
    private fun endTurnWithoutCommand() {
        // Si la app había hecho una pregunta, no se abandona: se vuelve a preguntar.
        val inSco = bluetooth.state.value.isScoActive
        if (router.handleEmptyTurn(inSco, { listenAgain(inSco) }, ::closeTurn)) return
        // Sin comando no hablamos: la vuelta de la música es aviso suficiente.
        closeTurn()
    }

    companion object {
        private const val TAG = "Vectra.Engine"
        private const val PREFS_NAME = "vectra_prefs"
        private const val PREF_FAST_VOSK_SCO = "fast_vosk_sco_enabled"
        private const val SHOW_ROUTE_MS = 5_000L
        private const val PROMPT_SETTLE_MS = 1_500L
        private const val PROMPT_RETRY_MS = 2_000L
        private const val MESSAGE_PROMPT_VALID_MS = 300_000L

        private fun spokenUnits(text: String): String = text
            .replace(Regex(" ?km$"), " kilómetros").replace(Regex(" ?m$"), " metros").replace('.', ',')

        private var instance: CopilotEngine? = null

        /** Requiere el equipo desbloqueado al menos una vez: usa preferencias y archivos cifrados. */
        fun get(context: Context): CopilotEngine =
            instance ?: CopilotEngine(context.applicationContext).also { instance = it }

        fun peek(): CopilotEngine? = instance
    }
}
