package com.vectra.app.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

sealed interface VoiceRecognitionStatus {
    data object Idle : VoiceRecognitionStatus
    data object StandbyWakeWord : VoiceRecognitionStatus
    data object Preparing : VoiceRecognitionStatus
    data object Listening : VoiceRecognitionStatus
    data object Processing : VoiceRecognitionStatus
    data class Result(val text: String) : VoiceRecognitionStatus
    data class Error(val code: Int, val message: String) : VoiceRecognitionStatus
}

data class VoiceTranscriptEntry(
    val id: Long,
    val text: String,
    val timestampMillis: Long
)

data class VoiceCommandState(
    val status: VoiceRecognitionStatus = VoiceRecognitionStatus.Idle,
    val isWakeWordEnabled: Boolean = true,
    val partialText: String = "",
    val lastFinalText: String? = null,
    val audioLevel: Float = 0f,
    val history: List<VoiceTranscriptEntry> = emptyList()
) {
    val isListening: Boolean
        get() = (status is VoiceRecognitionStatus.Preparing) ||
            (status is VoiceRecognitionStatus.Listening) ||
            (status is VoiceRecognitionStatus.Processing)

    val isStandbyWakeWord: Boolean
        get() = status is VoiceRecognitionStatus.StandbyWakeWord
}

/**
 * Helper de reconocimiento de voz en español completamente desacoplado de la UI.
 * Soporta dos modos de activación:
 * 1. Manual: tocando las ondas en pantalla o desde un futuro botón Bluetooth ([startListening]).
 * 2. Por frase de activación ("MotoPilot"): escucha pasiva en reposo ([VoiceRecognitionStatus.StandbyWakeWord])
 *    que despierta automáticamente el copiloto al detectar la palabra clave.
 *
 * Todas las interacciones con SpeechRecognizer se despachan al hilo principal de Android.
 */
class VoiceCommandHelper(
    context: Context,
    private val languageTag: String = DEFAULT_LANGUAGE_TAG,
    private val onWakeWordDetected: (() -> Unit)? = null,
    private val onReadyForSpeech: (() -> Unit)? = null,
    private val onCommandCandidatesRecognized: ((List<String>) -> Unit)? = null,
    private val onActiveSessionEndedWithoutResult: ((noSignal: Boolean) -> Unit)? = null,
    private val prewarmRecognizer: Boolean = true
) {

    private enum class SessionMode {
        NONE,
        PASSIVE_WAKE_WORD,
        ACTIVE_COMMAND
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val entryIdCounter = AtomicLong(0L)

    private var speechRecognizer: SpeechRecognizer? = null
    private var micFeed: MicFeed? = null
    private val segments = mutableListOf<List<String>>()
    private var sessionMode: SessionMode = SessionMode.NONE
    private var promotedFromWakeWord: Boolean = false
    private var wakeWordEnabled: Boolean = true
    private var standbyPaused: Boolean = false
    private var isDestroyed: Boolean = false

    private val _state = MutableStateFlow(VoiceCommandState(isWakeWordEnabled = wakeWordEnabled))
    val state: StateFlow<VoiceCommandState> = _state.asStateFlow()

    init {
        // Pre-creamos la instancia de SpeechRecognizer en el hilo principal para evitar
        // el delay de conexión Binder en el primer toque/botón del casco.
        mainHandler.post {
            // En el equipo dedicado no se precarga: el reconocedor de Google mantiene vivo un
            // proceso de ~90 MB y el casco usa el motor offline.
            if (prewarmRecognizer && !isDestroyed && SpeechRecognizer.isRecognitionAvailable(appContext)) {
                ensureRecognizerOnMainThread()
            }
        }
    }

    /** Con señal que no pasa datos, el reconocedor se queda sin contestar: el turno no queda abierto. */
    private val noAnswerRunnable = Runnable {
        if (sessionMode != SessionMode.ACTIVE_COMMAND) return@Runnable
        Log.w(TAG, "El reconocedor no contestó.")
        speechRecognizer?.cancel()
        recognitionListener.onError(SpeechRecognizer.ERROR_NETWORK_TIMEOUT)
    }

    /** Un solo tramo conserva sus alternativas; varios se unen en una sola frase. */
    private fun joinSegments(): List<String> =
        segments.singleOrNull() ?: listOf(segments.joinToString(" ") { it.first() }).filter { it.isNotBlank() }

    private fun closeMic() {
        mainHandler.removeCallbacks(noAnswerRunnable)
        micFeed?.close()
        micFeed = null
    }

    private val scheduledStandbyRunnable = Runnable {
        if (!isDestroyed && wakeWordEnabled && !standbyPaused && sessionMode == SessionMode.NONE) {
            startPassiveWakeWordSessionOnMainThread()
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (isDestroyed) return
            when (sessionMode) {
                SessionMode.PASSIVE_WAKE_WORD -> {
                    Log.v(TAG, "Escucha pasiva activa esperando '${WakeWordMatcher.PRIMARY_WAKE_PHRASE}'.")
                    _state.update {
                        it.copy(
                            status = VoiceRecognitionStatus.StandbyWakeWord,
                            partialText = "",
                            audioLevel = 0f
                        )
                    }
                }

                SessionMode.ACTIVE_COMMAND -> {
                    Log.d(TAG, "Micrófono listo: onReadyForSpeech disparado.")
                    _state.update {
                        it.copy(
                            status = VoiceRecognitionStatus.Listening,
                            partialText = "",
                            audioLevel = 0f
                        )
                    }
                    onReadyForSpeech?.invoke()
                }

                SessionMode.NONE -> Unit
            }
        }

        override fun onBeginningOfSpeech() {
            if (sessionMode == SessionMode.ACTIVE_COMMAND) {
                Log.d(TAG, "Inicio de voz detectado.")
                micFeed?.onSpeech()
            }
        }

        override fun onRmsChanged(rmsdB: Float) {
            // En modo espera pasiva mantenemos audioLevel en 0 para que las ondas sigan quietas.
            if (sessionMode != SessionMode.ACTIVE_COMMAND) return

            val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            _state.update { current ->
                if (current.status is VoiceRecognitionStatus.Listening) {
                    val smoothed = (current.audioLevel * 0.35f) + (normalized * 0.65f)
                    current.copy(audioLevel = smoothed)
                } else {
                    current
                }
            }
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            if (sessionMode == SessionMode.ACTIVE_COMMAND) {
                Log.d(TAG, "Fin de voz detectado; procesando transcripción...")
                // El audio lo entrega Vectra: el reconocedor contesta recién cuando se lo cierran.
                micFeed?.finish()
                _state.update { current ->
                    if (current.status is VoiceRecognitionStatus.Listening) {
                        current.copy(
                            status = VoiceRecognitionStatus.Processing,
                            audioLevel = 0f
                        )
                    } else {
                        current.copy(audioLevel = 0f)
                    }
                }
            }
        }

        override fun onError(error: Int) {
            if (isDestroyed || sessionMode == SessionMode.NONE) return
            closeMic()

            val currentMode = sessionMode
            sessionMode = SessionMode.NONE
            promotedFromWakeWord = false

            if (currentMode == SessionMode.PASSIVE_WAKE_WORD) {
                handlePassiveErrorOnMainThread(error)
                return
            }

            val readableMessage = mapErrorCode(error)
            Log.w(TAG, "Error de reconocimiento ($error): $readableMessage")
            _state.update {
                it.copy(
                    status = VoiceRecognitionStatus.Error(error, readableMessage),
                    partialText = "",
                    audioLevel = 0f
                )
            }
            if ((error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) ||
                (error == SpeechRecognizer.ERROR_CLIENT)
            ) {
                resetRecognizerOnMainThread()
            }
            onActiveSessionEndedWithoutResult?.invoke(error in NO_SIGNAL_ERRORS)
            if (wakeWordEnabled && !standbyPaused) {
                scheduleStandbyRestart(STANDBY_DELAY_AFTER_ACTIVE_ERROR_MS)
            }
        }

        override fun onResults(results: Bundle?) {
            if (isDestroyed || sessionMode == SessionMode.NONE) return
            closeMic()

            val currentMode = sessionMode
            val wasPromoted = promotedFromWakeWord
            sessionMode = SessionMode.NONE
            promotedFromWakeWord = false

            val allMatches = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
                .ifEmpty { joinSegments() }
                .ifEmpty { listOfNotNull(_state.value.partialText.takeIf { it.isNotBlank() }) }
            val rawText = allMatches.firstOrNull().orEmpty()

            if (currentMode == SessionMode.PASSIVE_WAKE_WORD) {
                val trailingCommand = WakeWordMatcher.extractAfterWakeWord(rawText)
                if (trailingCommand == null) {
                    scheduleStandbyRestart(STANDBY_RESTART_NORMAL_MS)
                    return
                }

                Log.i(TAG, "Wake word detectada en resultado final: \"$rawText\"")
                onWakeWordDetected?.invoke()
                if (trailingCommand.isBlank()) {
                    startActiveListeningOnMainThread()
                } else {
                    recordFinalCandidates(listOf(trailingCommand))
                    scheduleStandbyRestart(STANDBY_DELAY_AFTER_RESULT_MS)
                }
                return
            }

            // Modo ACTIVE_COMMAND: conservamos todas las hipótesis N-best (hasta 5)
            val cleanedCandidates = if (wasPromoted) {
                allMatches.mapNotNull { candidate ->
                    (WakeWordMatcher.extractAfterWakeWord(candidate) ?: candidate)
                        .takeIf { it.isNotBlank() }
                }
            } else {
                allMatches
            }

            if (cleanedCandidates.isEmpty()) {
                if (wasPromoted) {
                    Log.i(TAG, "Wake word sin comando posterior; esperando instrucción del usuario...")
                    startActiveListeningOnMainThread()
                    return
                }

                Log.w(TAG, "Resultado vacío recibido del reconocedor.")
                _state.update {
                    it.copy(
                        status = VoiceRecognitionStatus.Error(
                            SpeechRecognizer.ERROR_NO_MATCH,
                            "No se pudo transcribir ninguna frase."
                        ),
                        partialText = "",
                        audioLevel = 0f
                    )
                }
                onActiveSessionEndedWithoutResult?.invoke(false)
                if (wakeWordEnabled && !standbyPaused) {
                    scheduleStandbyRestart(STANDBY_DELAY_AFTER_ACTIVE_ERROR_MS)
                }
                return
            }

            recordFinalCandidates(cleanedCandidates)
            if (wakeWordEnabled && !standbyPaused) {
                scheduleStandbyRestart(STANDBY_DELAY_AFTER_RESULT_MS)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (isDestroyed || sessionMode == SessionMode.NONE) return

            val texts = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            val partial = texts.firstOrNull() ?: return
            if (partialResults?.getBoolean(FINAL_RESULT) == true) segments += texts

            if (sessionMode == SessionMode.PASSIVE_WAKE_WORD) {
                val trailingCommand = WakeWordMatcher.extractAfterWakeWord(partial)
                if (trailingCommand != null) {
                    Log.i(TAG, "Wake word detectada en vivo: \"$partial\"")
                    sessionMode = SessionMode.ACTIVE_COMMAND
                    promotedFromWakeWord = true
                    onWakeWordDetected?.invoke()
                    _state.update {
                        it.copy(
                            status = VoiceRecognitionStatus.Listening,
                            partialText = trailingCommand,
                            audioLevel = 0.35f
                        )
                    }
                }
                return
            }

            val visiblePartial = if (promotedFromWakeWord) {
                WakeWordMatcher.extractAfterWakeWord(partial) ?: partial
            } else {
                partial
            }
            if (visiblePartial.isNotEmpty()) {
                _state.update { it.copy(partialText = visiblePartial) }
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    /** Inicia la escucha de un comando por el micrófono que entrega [feed]. */
    fun startListening(feed: MicFeed) {
        runOnMainThread {
            closeMic()
            if (isDestroyed) {
                feed.close()
                return@runOnMainThread
            }
            micFeed = feed
            segments.clear()
            startActiveListeningOnMainThread()
            if (sessionMode != SessionMode.ACTIVE_COMMAND) {
                closeMic()
                return@runOnMainThread
            }
            feed.start(onEnded = {
                mainHandler.post { if (micFeed === feed) mainHandler.postDelayed(noAnswerRunnable, NO_ANSWER_MS) }
            })
        }
    }

    fun stopListening() {
        runOnMainThread {
            if (isDestroyed) return@runOnMainThread
            if (sessionMode != SessionMode.ACTIVE_COMMAND) return@runOnMainThread

            micFeed?.finish()
            speechRecognizer?.stopListening()
            _state.update { current ->
                if (current.status is VoiceRecognitionStatus.Listening) {
                    current.copy(
                        status = VoiceRecognitionStatus.Processing,
                        audioLevel = 0f
                    )
                } else {
                    current
                }
            }
        }
    }

    fun cancel() {
        runOnMainThread {
            if (isDestroyed) return@runOnMainThread
            cancelScheduledStandby()
            val wasActive = sessionMode == SessionMode.ACTIVE_COMMAND
            closeMic()
            sessionMode = SessionMode.NONE
            promotedFromWakeWord = false
            speechRecognizer?.cancel()
            _state.update {
                it.copy(
                    status = VoiceRecognitionStatus.Idle,
                    partialText = "",
                    audioLevel = 0f
                )
            }
            if (wasActive) {
                onActiveSessionEndedWithoutResult?.invoke(false)
            }
            if (wakeWordEnabled && !standbyPaused) {
                scheduleStandbyRestart(STANDBY_RESTART_NORMAL_MS)
            }
        }
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        runOnMainThread {
            if (isDestroyed) return@runOnMainThread
            wakeWordEnabled = enabled
            _state.update { it.copy(isWakeWordEnabled = enabled) }

            if (enabled) {
                if (!standbyPaused && sessionMode == SessionMode.NONE) {
                    startPassiveWakeWordSessionOnMainThread()
                }
            } else {
                cancelScheduledStandby()
                if (sessionMode == SessionMode.PASSIVE_WAKE_WORD) {
                    stopPassiveSessionOnMainThread()
                }
            }
        }
    }

    /**
     * Pausa o reanuda la escucha pasiva de wake word (por ejemplo mientras TTS habla
     * o cuando la app pasa a segundo plano sin CopilotService activo).
     */
    fun setStandbyPaused(paused: Boolean) {
        runOnMainThread {
            if (isDestroyed) return@runOnMainThread
            if (standbyPaused == paused) {
                if (!paused && wakeWordEnabled && sessionMode == SessionMode.NONE) {
                    startPassiveWakeWordSessionOnMainThread()
                }
                return@runOnMainThread
            }

            standbyPaused = paused
            if (paused) {
                cancelScheduledStandby()
                if (sessionMode == SessionMode.PASSIVE_WAKE_WORD) {
                    stopPassiveSessionOnMainThread()
                }
            } else if (wakeWordEnabled && sessionMode == SessionMode.NONE) {
                scheduleStandbyRestart(STANDBY_RESTART_NORMAL_MS)
            }
        }
    }

    fun clearHistory() {
        _state.update { it.copy(history = emptyList()) }
    }

    /**
     * Registra un comando capturado por el motor offline Vosk en el mismo historial y estado
     * observable de la app (sin disparar nuevamente [onCommandRecognized]).
     */
    fun recordExternalCommand(commandText: String) {
        val clean = commandText.trim()
        if (clean.isEmpty()) return
        val entry = VoiceTranscriptEntry(
            id = entryIdCounter.incrementAndGet(),
            text = clean,
            timestampMillis = System.currentTimeMillis()
        )
        _state.update { current ->
            current.copy(
                status = VoiceRecognitionStatus.Result(clean),
                partialText = "",
                lastFinalText = clean,
                audioLevel = 0f,
                history = (listOf(entry) + current.history).take(MAX_HISTORY_SIZE)
            )
        }
    }

    fun destroy() {
        runOnMainThread {
            isDestroyed = true
            closeMic()
            cancelScheduledStandby()
            sessionMode = SessionMode.NONE
            promotedFromWakeWord = false
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
            speechRecognizer = null
            _state.update {
                it.copy(
                    status = VoiceRecognitionStatus.Idle,
                    partialText = "",
                    audioLevel = 0f
                )
            }
        }
    }

    private fun startActiveListeningOnMainThread() {
        cancelScheduledStandby()

        if (!hasRecordAudioPermission()) {
            _state.update {
                it.copy(
                    status = VoiceRecognitionStatus.Error(
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                        "Falta permiso de micrófono (RECORD_AUDIO)."
                    ),
                    audioLevel = 0f
                )
            }
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            _state.update {
                it.copy(
                    status = VoiceRecognitionStatus.Error(
                        SpeechRecognizer.ERROR_CLIENT,
                        "No hay servicio de reconocimiento de voz disponible en este dispositivo."
                    ),
                    audioLevel = 0f
                )
            }
            return
        }

        val recognizer = ensureRecognizerOnMainThread()
        // Solo llamamos cancel() si realmente había una sesión previa activa;
        // en reposo evitar cancel() ahorra ~150-250 ms de reinicio interno del servicio de voz.
        if (sessionMode != SessionMode.NONE) {
            sessionMode = SessionMode.NONE
            recognizer.cancel()
        }

        sessionMode = SessionMode.ACTIVE_COMMAND
        promotedFromWakeWord = false
        // Marcamos Preparing hasta que onReadyForSpeech() confirme que el micrófono abrió de verdad.
        _state.update {
            it.copy(
                status = VoiceRecognitionStatus.Preparing,
                partialText = "",
                audioLevel = 0f
            )
        }
        recognizer.startListening(createRecognitionIntent(isPassiveStandby = false))
    }

    private fun startPassiveWakeWordSessionOnMainThread() {
        cancelScheduledStandby()
        if (isDestroyed || !wakeWordEnabled || standbyPaused || sessionMode != SessionMode.NONE) {
            return
        }
        if (!hasRecordAudioPermission() || !SpeechRecognizer.isRecognitionAvailable(appContext)) {
            _state.update { current ->
                if (current.status is VoiceRecognitionStatus.StandbyWakeWord) {
                    current.copy(status = VoiceRecognitionStatus.Idle, audioLevel = 0f)
                } else {
                    current
                }
            }
            return
        }

        // Si hay música reproduciéndose, NO iniciamos SpeechRecognizer pasivo porque
        // el motor de voz de Android solicita AudioFocus transitorio y pausaría YouTube Music/Spotify.
        if (audioManager?.isMusicActive == true) {
            _state.update { current ->
                if (current.status is VoiceRecognitionStatus.StandbyWakeWord) {
                    current.copy(status = VoiceRecognitionStatus.Idle, audioLevel = 0f)
                } else {
                    current
                }
            }
            scheduleStandbyRestart(STANDBY_RECHECK_WHILE_MUSIC_MS)
            return
        }

        val recognizer = ensureRecognizerOnMainThread()
        recognizer.cancel()

        sessionMode = SessionMode.PASSIVE_WAKE_WORD
        promotedFromWakeWord = false
        _state.update {
            it.copy(
                status = VoiceRecognitionStatus.StandbyWakeWord,
                partialText = "",
                audioLevel = 0f
            )
        }
        recognizer.startListening(createRecognitionIntent(isPassiveStandby = true))
    }

    private fun stopPassiveSessionOnMainThread() {
        sessionMode = SessionMode.NONE
        promotedFromWakeWord = false
        speechRecognizer?.cancel()
        _state.update { current ->
            if (current.status is VoiceRecognitionStatus.StandbyWakeWord) {
                current.copy(
                    status = VoiceRecognitionStatus.Idle,
                    partialText = "",
                    audioLevel = 0f
                )
            } else {
                current
            }
        }
    }

    private fun handlePassiveErrorOnMainThread(error: Int) {
        when (error) {
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                scheduleStandbyRestart(STANDBY_RESTART_NORMAL_MS)
            }

            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                Log.w(TAG, "Escucha pasiva detenida: falta permiso RECORD_AUDIO.")
                _state.update { it.copy(status = VoiceRecognitionStatus.Idle, audioLevel = 0f) }
            }

            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_CLIENT -> {
                Log.d(TAG, "Reiniciando reconocedor pasivo tras error $error.")
                resetRecognizerOnMainThread()
                scheduleStandbyRestart(STANDBY_RESTART_BUSY_MS)
            }

            else -> {
                Log.d(TAG, "Reintentando escucha pasiva tras error $error.")
                scheduleStandbyRestart(STANDBY_RESTART_ERROR_MS)
            }
        }
    }

    private fun recordFinalCandidates(candidates: List<String>) {
        val primaryText = candidates.first()
        Log.i(TAG, "Transcripciones N-best: $candidates")
        val entry = VoiceTranscriptEntry(
            id = entryIdCounter.incrementAndGet(),
            text = primaryText,
            timestampMillis = System.currentTimeMillis()
        )
        _state.update { current ->
            current.copy(
                status = VoiceRecognitionStatus.Result(primaryText),
                partialText = "",
                lastFinalText = primaryText,
                audioLevel = 0f,
                history = (listOf(entry) + current.history).take(MAX_HISTORY_SIZE)
            )
        }
        onCommandCandidatesRecognized?.invoke(candidates)
    }

    private fun createRecognitionIntent(isPassiveStandby: Boolean): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, MAX_NBEST_RESULTS)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            // Ante la duda, que prefiera nuestros comandos.
            putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, BIASING_PHRASES)
            micFeed?.let {
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, it.source)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, MicFeed.SAMPLE_RATE_HZ)
            }
            if (isPassiveStandby) {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            }
        }
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun scheduleStandbyRestart(delayMs: Long) {
        cancelScheduledStandby()
        if (!isDestroyed && wakeWordEnabled && !standbyPaused) {
            mainHandler.postDelayed(scheduledStandbyRunnable, delayMs)
        }
    }

    private fun cancelScheduledStandby() {
        mainHandler.removeCallbacks(scheduledStandbyRunnable)
    }

    private fun ensureRecognizerOnMainThread(): SpeechRecognizer {
        return speechRecognizer ?: SpeechRecognizer.createSpeechRecognizer(appContext).also {
            it.setRecognitionListener(recognitionListener)
            speechRecognizer = it
        }
    }

    private fun resetRecognizerOnMainThread() {
        speechRecognizer?.destroy()
        speechRecognizer = null
    }

    private fun runOnMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun mapErrorCode(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "Error grabando audio del micrófono."
        SpeechRecognizer.ERROR_CLIENT -> "Error interno del cliente de reconocimiento."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Permiso de micrófono insuficiente."
        SpeechRecognizer.ERROR_NETWORK -> "Error de red al reconocer voz."
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Tiempo de espera agotado en la red."
        SpeechRecognizer.ERROR_NO_MATCH -> "No se entendió lo que dijiste. Intentá nuevamente."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "El reconocedor está ocupado. Probá de nuevo."
        SpeechRecognizer.ERROR_SERVER -> "Error del servidor de reconocimiento de voz."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No se detectó voz. Hablá al presionar el botón."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "Idioma $languageTag no soportado."
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Paquete de idioma $languageTag no disponible."
        else -> "Error de reconocimiento (código $code)."
    }

    companion object {
        private const val TAG = "Vectra.VoiceHelper"
        private const val DEFAULT_LANGUAGE_TAG = "es-AR"
        /** Desde que se terminó de hablar. Con señal, Google contesta en menos de 1 s. */
        private const val NO_ANSWER_MS = 4_000L
        /** Sin internet, Google prueba sin conexión y contesta que no tiene el idioma. */
        private val NO_SIGNAL_ERRORS = setOf(
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
        )
        /**
         * Con el audio entregado por Vectra, Google manda la frase terminada, con sus alternativas,
         * en un parcial con esta marca, y deja vacío el resultado final.
         */
        private const val FINAL_RESULT = "final_result"
        private val BIASING_PHRASES = ArrayList(VoiceCommandParser.VOSK_COMMAND_GRAMMAR_CANDIDATES.distinct())
        private const val MAX_HISTORY_SIZE = 20
        private const val MAX_NBEST_RESULTS = 5

        private const val STANDBY_RESTART_NORMAL_MS = 350L
        private const val STANDBY_RESTART_BUSY_MS = 1200L
        private const val STANDBY_RESTART_ERROR_MS = 2000L
        private const val STANDBY_DELAY_AFTER_RESULT_MS = 1200L
        private const val STANDBY_DELAY_AFTER_ACTIVE_ERROR_MS = 2500L
        private const val STANDBY_RECHECK_WHILE_MUSIC_MS = 2500L
    }
}
