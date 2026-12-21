package com.motopilot.app.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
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
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import kotlin.math.abs
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class VoskAudioInputMode {
    PHONE_MIC,
    BLUETOOTH_SCO
}

sealed interface VoskEngineState {
    data object Idle : VoskEngineState
    data object LoadingModel : VoskEngineState
    data object Listening : VoskEngineState
    data object CapturingCommand : VoskEngineState
    data class Error(val message: String) : VoskEngineState
}

data class VoskLiveCaptureState(
    val engineState: VoskEngineState = VoskEngineState.Idle,
    val inputMode: VoskAudioInputMode = VoskAudioInputMode.PHONE_MIC,
    val partialText: String = "",
    val audioLevel: Float = 0f
) {
    val isCapturingCommand: Boolean
        get() = engineState is VoskEngineState.CapturingCommand
}

/**
 * Motor offline unificado (Wake Word "Copiloto" + Captura continua de comandos) sobre Vosk + AudioRecord.
 *
 * Optimizaciones clave de latencia y soporte de intercomunicador:
 * 1. Soporta dos fuentes determinísticas ([VoskAudioInputMode.BLUETOOTH_SCO] sobre el micrófono del
 *    casco y [VoskAudioInputMode.PHONE_MIC] fijado al micrófono integrado del teléfono cuando suena
 *    música estéreo A2DP), permitiendo que "Copiloto" funcione siempre con o sin intercomunicador.
 * 2. Pre-construye y reutiliza en RAM ambos FST de Kaldi (`cachedWakeRecognizer` y
 *    `cachedCommandRecognizer`), ahorrando ~200 ms de inicialización JNI en el Helio P35.
 * 3. Bloques PCM de 40 ms + endpointing híbrido acústico-semántico (~250-340 ms tras finalizar un
 *    comando válido, reduciendo más de 350 ms de espera frente al corte fijo anterior).
 */
class VoskWakeWordEngine(
    context: Context,
    private val onWakeWordActivated: ((VoskAudioInputMode) -> Unit)? = null,
    private val onCommandCaptured: (commandText: String, inputMode: VoskAudioInputMode) -> Unit,
    private val onCommandCancelled: ((VoskAudioInputMode) -> Unit)? = null
) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val controlExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MotoPilot-VoskControl").apply { isDaemon = true }
    }

    private val captureRunning = AtomicBoolean(false)
    private val scoSingleCaptureActive = AtomicBoolean(false)
    private val manualCommandRequested = AtomicBoolean(false)
    private val stopCommandRequested = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val audioLock = Any()
    private val recognizerLock = Any()

    @Volatile
    private var model: Model? = null

    @Volatile
    private var cachedWakeRecognizer: Recognizer? = null

    @Volatile
    private var cachedCommandRecognizer: Recognizer? = null

    @Volatile
    private var loadedModelPath: String? = null

    @Volatile
    private var currentInputMode: VoskAudioInputMode = VoskAudioInputMode.PHONE_MIC

    @Volatile
    private var activeWakeGrammarJson: String = DEFAULT_WAKE_GRAMMAR_JSON

    @Volatile
    private var activeCommandGrammarJson: String = DEFAULT_COMMAND_GRAMMAR_JSON

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var captureThread: Thread? = null

    private val _liveState = MutableStateFlow(VoskLiveCaptureState())
    val liveState: StateFlow<VoskLiveCaptureState> = _liveState.asStateFlow()

    fun isContinuousLoopRunning(expectedMode: VoskAudioInputMode? = null): Boolean {
        if (!captureRunning.get() || scoSingleCaptureActive.get() || released.get()) return false
        return expectedMode == null || currentInputMode == expectedMode
    }

    /**
     * Precarga el modelo Vosk y ambos reconocedores FST en RAM (sin abrir micrófono) para que
     * cualquier captura arranque en <15 ms.
     */
    fun preloadModel(modelPath: String) {
        if (released.get()) return
        controlExecutor.execute {
            if (released.get()) return@execute
            val alreadyLoaded = (model != null && loadedModelPath == modelPath)
            if (!alreadyLoaded) {
                ensureModelLoaded(modelPath)
                if (!released.get() && !captureRunning.get()) {
                    _liveState.value = VoskLiveCaptureState(
                        engineState = VoskEngineState.Idle,
                        inputMode = currentInputMode
                    )
                }
            }
        }
    }

    /**
     * Inicia (o conmuta limpiamente si cambió [inputMode]) el loop continuo de wake word + comandos.
     */
    fun start(
        modelPath: String,
        inputMode: VoskAudioInputMode = VoskAudioInputMode.PHONE_MIC
    ) {
        if (released.get()) return
        controlExecutor.execute {
            if (released.get()) return@execute
            if (!hasRecordAudioPermission()) {
                _liveState.value = VoskLiveCaptureState(engineState = VoskEngineState.Idle)
                return@execute
            }

            if (captureRunning.get() &&
                !scoSingleCaptureActive.get() &&
                loadedModelPath == modelPath &&
                currentInputMode == inputMode
            ) {
                return@execute
            }

            if (scoSingleCaptureActive.get()) {
                return@execute
            }

            stopCaptureInternal()

            val loadedModel = ensureModelLoaded(modelPath) ?: return@execute
            startCaptureInternal(loadedModel, inputMode)
        }
    }

    /**
     * Captura un único comando rápido offline directamente sobre el micrófono del casco
     * (Bluetooth SCO recién abierto desde A2DP) usando el reconocedor pre-cargado en RAM.
     */
    @SuppressLint("MissingPermission")
    /**
     * @param audioGate si se indica, la captura arranca ya pero descarta el audio hasta que la
     * compuerta devuelva true (micrófono del casco realmente abierto). Así el micrófono está
     * listo en el instante en que llega el audio del casco y no se pierde el comienzo de la frase.
     */
    fun captureSingleCommandOnSco(
        modelPath: String,
        onMicReady: () -> Unit,
        onCommandResult: (String?) -> Unit,
        onUnavailable: () -> Unit,
        audioGate: (() -> Boolean)? = null,
        onRealAudioStarted: (() -> Unit)? = null
    ) {
        if (released.get()) {
            mainHandler.post(onUnavailable)
            return
        }
        controlExecutor.execute {
            if (released.get() || !hasRecordAudioPermission()) {
                mainHandler.post(onUnavailable)
                return@execute
            }

            stopCaptureInternal()

            val loadedModel = ensureModelLoaded(modelPath)
            if (loadedModel == null) {
                mainHandler.post(onUnavailable)
                return@execute
            }

            val recorder = createConfiguredAudioRecord(VoskAudioInputMode.BLUETOOTH_SCO)
            if (recorder == null) {
                mainHandler.post(onUnavailable)
                return@execute
            }

            synchronized(audioLock) {
                audioRecord = recorder
            }

            currentInputMode = VoskAudioInputMode.BLUETOOTH_SCO
            stopCommandRequested.set(false)
            scoSingleCaptureActive.set(true)
            captureRunning.set(true)
            val worker = Thread({
                runSingleScoCommandLoop(
                    voskModel = loadedModel,
                    recorder = recorder,
                    onMicReady = onMicReady,
                    onCommandResult = onCommandResult,
                    onUnavailable = onUnavailable,
                    audioGate = audioGate,
                    onRealAudioStarted = onRealAudioStarted
                )
            }, "MotoPilot-VoskScoAudio").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY + 1
            }
            captureThread = worker
            worker.start()
        }
    }

    /**
     * Activa en 0 ms la captura de comando sobre el loop continuo ya abierto (sea en teléfono o
     * en standby SCO del casco) sin reabrir AudioRecord.
     */
    fun triggerCommandCapture(requiredMode: VoskAudioInputMode? = null): Boolean {
        if (!captureRunning.get() || scoSingleCaptureActive.get() || released.get()) return false
        if (requiredMode != null && currentInputMode != requiredMode) return false
        stopCommandRequested.set(false)
        manualCommandRequested.set(true)
        return true
    }

    /**
     * Finaliza anticipadamente la captura activa de comando (al volver a tocar las ondas).
     */
    fun stopCommandCapture() {
        manualCommandRequested.set(false)
        stopCommandRequested.set(true)
    }

    /**
     * Detiene solo el loop pasivo continuo (sin interrumpir una captura activa de comando).
     */
    fun stopPassiveLoop() {
        if (scoSingleCaptureActive.get()) return
        if (_liveState.value.isCapturingCommand) return
        stop()
    }

    fun stop() {
        captureRunning.set(false)
        scoSingleCaptureActive.set(false)
        manualCommandRequested.set(false)
        stopCommandRequested.set(false)
        controlExecutor.execute {
            stopCaptureInternal()
            if (!released.get()) {
                _liveState.value = VoskLiveCaptureState(
                    engineState = VoskEngineState.Idle,
                    inputMode = currentInputMode
                )
            }
        }
    }

    fun stopForImmediateMicHandoff() {
        captureRunning.set(false)
        scoSingleCaptureActive.set(false)
        manualCommandRequested.set(false)
        stopCommandRequested.set(false)
        synchronized(audioLock) {
            try {
                audioRecord?.stop()
            } catch (_: Exception) {
            }
            try {
                audioRecord?.release()
            } catch (_: Exception) {
            }
            audioRecord = null
        }
        val thread = captureThread
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(180L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        captureThread = null
        if (!released.get()) {
            _liveState.value = VoskLiveCaptureState(
                engineState = VoskEngineState.Idle,
                inputMode = currentInputMode
            )
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        captureRunning.set(false)
        controlExecutor.execute {
            stopCaptureInternal()
            synchronized(recognizerLock) {
                try {
                    cachedWakeRecognizer?.close()
                } catch (_: Exception) {
                }
                cachedWakeRecognizer = null
                try {
                    cachedCommandRecognizer?.close()
                } catch (_: Exception) {
                }
                cachedCommandRecognizer = null
                try {
                    model?.close()
                } catch (_: Exception) {
                }
                model = null
                loadedModelPath = null
            }
            _liveState.value = VoskLiveCaptureState(engineState = VoskEngineState.Idle)
        }
        controlExecutor.shutdown()
    }

    private fun ensureModelLoaded(modelPath: String): Model? {
        val existing = model
        if (existing != null && loadedModelPath == modelPath) {
            return existing
        }

        _liveState.value = VoskLiveCaptureState(
            engineState = VoskEngineState.LoadingModel,
            inputMode = currentInputMode
        )
        return try {
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            synchronized(recognizerLock) {
                val doubleCheck = model
                if (doubleCheck != null && loadedModelPath == modelPath) {
                    return doubleCheck
                }
                try {
                    cachedWakeRecognizer?.close()
                } catch (_: Exception) {
                }
                cachedWakeRecognizer = null
                try {
                    cachedCommandRecognizer?.close()
                } catch (_: Exception) {
                }
                cachedCommandRecognizer = null
                existing?.close()

                val newModel = Model(modelPath)
                val (wakeGrammar, commandGrammar) = buildOptimizedGrammars(modelPath)
                activeWakeGrammarJson = wakeGrammar
                activeCommandGrammarJson = commandGrammar

                cachedWakeRecognizer = Recognizer(
                    newModel,
                    SAMPLE_RATE_HZ.toFloat(),
                    activeWakeGrammarJson
                )
                cachedCommandRecognizer = Recognizer(
                    newModel,
                    SAMPLE_RATE_HZ.toFloat(),
                    activeCommandGrammarJson
                )
                model = newModel
                loadedModelPath = modelPath
                Log.i(
                    TAG,
                    "Modelo Vosk + reconocedores Wake/Command precargados en RAM."
                )
                newModel
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error cargando modelo Vosk desde $modelPath", e)
            model = null
            loadedModelPath = null
            _liveState.value = VoskLiveCaptureState(
                engineState = VoskEngineState.Error(
                    "Error inicializando motor offline: ${e.localizedMessage ?: "desconocido"}"
                )
            )
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun createConfiguredAudioRecord(inputMode: VoskAudioInputMode): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return null

        val bufferSizeBytes = maxOf(minBuffer * 2, READ_CHUNK_SHORTS * 2 * 4)
        val audioSource = when (inputMode) {
            VoskAudioInputMode.BLUETOOTH_SCO -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            VoskAudioInputMode.PHONE_MIC -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        }

        val recorder = try {
            AudioRecord(
                audioSource,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSizeBytes
            )
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo crear AudioRecord (mode=$inputMode).", e)
            return null
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return null
        }

        // Fijamos explícitamente el dispositivo de entrada para evitar carreras de ruteo entre
        // el micrófono del casco Bluetooth y el micrófono integrado del teléfono.
        val preferredInput = when (inputMode) {
            VoskAudioInputMode.BLUETOOTH_SCO -> findBluetoothInputDevice()
            VoskAudioInputMode.PHONE_MIC -> findBuiltinMicDevice()
        }
        if (preferredInput != null) {
            try {
                recorder.setPreferredDevice(preferredInput)
                Log.d(
                    TAG,
                    "AudioRecord ($inputMode) fijado a entrada: ${preferredInput.productName} (type=${preferredInput.type})"
                )
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo fijar preferredDevice en AudioRecord.", e)
            }
        }

        return recorder
    }

    private fun startCaptureInternal(voskModel: Model, inputMode: VoskAudioInputMode) {
        if (released.get() || !hasRecordAudioPermission()) return

        val recorder = createConfiguredAudioRecord(inputMode)
        if (recorder == null) {
            _liveState.value = VoskLiveCaptureState(
                engineState = VoskEngineState.Error("No se pudo abrir micrófono ($inputMode)."),
                inputMode = inputMode
            )
            return
        }

        synchronized(audioLock) {
            audioRecord = recorder
        }

        currentInputMode = inputMode
        captureRunning.set(true)
        val worker = Thread({
            runRecognitionLoop(voskModel, recorder, inputMode)
        }, "MotoPilot-VoskAudio-$inputMode").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
        }
        captureThread = worker
        worker.start()
    }

    private fun runRecognitionLoop(
        voskModel: Model,
        recorder: AudioRecord,
        inputMode: VoskAudioInputMode
    ) {
        var ownsWake = false
        var ownsCommand = false
        var wakeRecognizer: Recognizer? = null
        var commandRecognizer: Recognizer? = null
        val dsp = HelmetAudioDspProcessor(
            isBluetoothSco = (inputMode == VoskAudioInputMode.BLUETOOTH_SCO)
        )
        val hwEffects = HelmetAudioDspProcessor.attachHardwareEffects(recorder.audioSessionId)

        try {
            synchronized(recognizerLock) {
                val cachedWake = cachedWakeRecognizer
                if (cachedWake != null) {
                    cachedWake.reset()
                    wakeRecognizer = cachedWake
                } else {
                    wakeRecognizer = Recognizer(voskModel, SAMPLE_RATE_HZ.toFloat(), activeWakeGrammarJson)
                    ownsWake = true
                }

                val cachedCmd = cachedCommandRecognizer
                if (cachedCmd != null) {
                    cachedCmd.reset()
                    commandRecognizer = cachedCmd
                } else {
                    commandRecognizer = Recognizer(voskModel, SAMPLE_RATE_HZ.toFloat(), activeCommandGrammarJson)
                    ownsCommand = true
                }
            }

            val wakeRec = wakeRecognizer ?: return
            val commandRec = commandRecognizer ?: return

            recorder.startRecording()

            var inCommandMode = false
            var commandStartMs = 0L
            var lastSpeechChangeMs = 0L
            var lastVoiceEnergyMs = 0L
            var lastCommandPartial = ""
            var smoothedRms = 0f
            var lastWakeTriggerMs = 0L

            _liveState.value = VoskLiveCaptureState(
                engineState = VoskEngineState.Listening,
                inputMode = inputMode
            )
            Log.i(
                TAG,
                "Vosk escuchando '${WakeWordMatcher.PRIMARY_WAKE_PHRASE}' con filtro DSP anti-viento/música ($inputMode)."
            )

            val pcmBuffer = ShortArray(READ_CHUNK_SHORTS)
            while (captureRunning.get() && !released.get()) {
                if (!inCommandMode && manualCommandRequested.compareAndSet(true, false)) {
                    stopCommandRequested.set(false)
                    inCommandMode = true
                    val nowStart = SystemClock.uptimeMillis()
                    commandStartMs = nowStart
                    lastSpeechChangeMs = 0L
                    lastVoiceEnergyMs = nowStart
                    lastCommandPartial = ""
                    smoothedRms = 0.25f
                    synchronized(recognizerLock) {
                        commandRec.reset()
                        wakeRec.reset()
                    }
                    _liveState.value = VoskLiveCaptureState(
                        engineState = VoskEngineState.CapturingCommand,
                        inputMode = inputMode,
                        partialText = "",
                        audioLevel = 0.25f
                    )
                    Log.d(TAG, "Captura de comando iniciada en 0 ms sobre stream activo ($inputMode).")
                }

                val samplesRead = try {
                    recorder.read(pcmBuffer, 0, pcmBuffer.size)
                } catch (_: IllegalStateException) {
                    break
                }

                if (samplesRead < 0) {
                    if (captureRunning.get()) {
                        Log.w(TAG, "AudioRecord.read ($inputMode) devolvió código $samplesRead.")
                    }
                    break
                }
                if (samplesRead == 0) continue

                // Filtrado DSP en tiempo real (HPF 150 Hz anti-viento + realce de consonantes SCO + piso dinámico)
                val filteredRms = dsp.processInPlace(pcmBuffer, samplesRead)
                val now = SystemClock.uptimeMillis()

                if (!inCommandMode) {
                    val recognizedText = synchronized(recognizerLock) {
                        val isFinalChunk = wakeRec.acceptWaveForm(pcmBuffer, samplesRead)
                        if (isFinalChunk) {
                            extractJsonField(wakeRec.result, "text")
                        } else {
                            extractJsonField(wakeRec.partialResult, "partial")
                        }
                    }

                    if (recognizedText.isNotBlank() &&
                        WakeWordMatcher.containsWakeWord(recognizedText) &&
                        dsp.hasRecentVocalModulationOverNoise() &&
                        (now - lastWakeTriggerMs >= WAKE_COOLDOWN_MS)
                    ) {
                        lastWakeTriggerMs = now
                        val inlineTrailing = WakeWordMatcher.extractAfterWakeWord(recognizedText)
                            .orEmpty()
                        Log.i(
                            TAG,
                            "¡Wake word detectada ($inputMode)!: \"$recognizedText\" -> cambio inmediato a comando."
                        )
                        synchronized(recognizerLock) {
                            wakeRec.reset()
                            commandRec.reset()
                        }

                        // Si el usuario dijo todo junto en un solo aliento y ya coincide con un comando válido
                        if (inlineTrailing.isNotBlank() &&
                            VoiceCommandParser.parse(inlineTrailing) !is CopilotCommand.Unknown
                        ) {
                            mainHandler.post {
                                if (!released.get()) {
                                    onCommandCaptured(inlineTrailing, inputMode)
                                }
                            }
                        } else {
                            stopCommandRequested.set(false)
                            inCommandMode = true
                            commandStartMs = now
                            lastSpeechChangeMs = 0L
                            lastVoiceEnergyMs = now
                            lastCommandPartial = ""
                            smoothedRms = 0.35f
                            _liveState.value = VoskLiveCaptureState(
                                engineState = VoskEngineState.CapturingCommand,
                                inputMode = inputMode,
                                partialText = "",
                                audioLevel = 0.35f
                            )
                            mainHandler.post {
                                if (!released.get()) onWakeWordActivated?.invoke(inputMode)
                            }
                        }
                    }
                } else {
                    smoothedRms = (smoothedRms * 0.38f) + (filteredRms * 0.62f)
                    if (dsp.isCurrentFrameVocalActive(filteredRms)) {
                        lastVoiceEnergyMs = now
                    }

                    var completedCommand: String? = null
                    var shouldExitCommandMode = false

                    if (stopCommandRequested.compareAndSet(true, false)) {
                        val forcedText = synchronized(recognizerLock) {
                            cleanCommandText(extractJsonField(commandRec.finalResult, "text"))
                        }
                        completedCommand = forcedText.ifBlank { lastCommandPartial }
                            .takeIf { it.isNotBlank() }
                        shouldExitCommandMode = true
                    } else {
                        val (isFinal, rawResult) = synchronized(recognizerLock) {
                            val fin = commandRec.acceptWaveForm(pcmBuffer, samplesRead)
                            if (fin) {
                                true to extractJsonField(commandRec.result, "text")
                            } else {
                                false to extractJsonField(commandRec.partialResult, "partial")
                            }
                        }

                        if (isFinal) {
                            val finalText = cleanCommandText(rawResult)
                            if (finalText.isNotBlank()) {
                                completedCommand = finalText
                                shouldExitCommandMode = true
                            }
                        } else {
                            val partial = cleanCommandText(rawResult)
                            if (partial.isNotBlank() && partial != lastCommandPartial) {
                                lastCommandPartial = partial
                                lastSpeechChangeMs = now
                            }
                            _liveState.update {
                                it.copy(
                                    engineState = VoskEngineState.CapturingCommand,
                                    inputMode = inputMode,
                                    partialText = lastCommandPartial,
                                    audioLevel = smoothedRms
                                )
                            }

                            if (shouldEndpointNow(
                                    partial = lastCommandPartial,
                                    nowMs = now,
                                    lastSpeechChangeMs = lastSpeechChangeMs,
                                    lastVoiceEnergyMs = lastVoiceEnergyMs
                                )
                            ) {
                                val finalized = synchronized(recognizerLock) {
                                    cleanCommandText(extractJsonField(commandRec.finalResult, "text"))
                                }
                                completedCommand = finalized.ifBlank { lastCommandPartial }
                                shouldExitCommandMode = true
                            } else if (lastCommandPartial.isBlank() &&
                                (now - commandStartMs >= COMMAND_INITIAL_TIMEOUT_MS)
                            ) {
                                Log.d(TAG, "Timeout sin comando ($inputMode); restaurando reposo.")
                                shouldExitCommandMode = true
                            } else if (now - commandStartMs >= COMMAND_MAX_DURATION_MS) {
                                val finalized = synchronized(recognizerLock) {
                                    cleanCommandText(extractJsonField(commandRec.finalResult, "text"))
                                }
                                completedCommand = finalized.ifBlank { lastCommandPartial }
                                    .takeIf { it.isNotBlank() }
                                shouldExitCommandMode = true
                            }
                        }
                    }

                    if (shouldExitCommandMode) {
                        inCommandMode = false
                        lastCommandPartial = ""
                        smoothedRms = 0f
                        lastWakeTriggerMs = now
                        synchronized(recognizerLock) {
                            commandRec.reset()
                            wakeRec.reset()
                        }
                        _liveState.value = VoskLiveCaptureState(
                            engineState = VoskEngineState.Listening,
                            inputMode = inputMode,
                            partialText = "",
                            audioLevel = 0f
                        )

                        val finalCommand = completedCommand
                        if (!finalCommand.isNullOrBlank()) {
                            Log.i(TAG, "Comando capturado offline ($inputMode): \"$finalCommand\"")
                            mainHandler.post {
                                if (!released.get()) {
                                    onCommandCaptured(finalCommand, inputMode)
                                }
                            }
                        } else {
                            mainHandler.post {
                                if (!released.get()) {
                                    onCommandCancelled?.invoke(inputMode)
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            if (captureRunning.get() && !released.get()) {
                Log.e(TAG, "Error en bucle Vosk ($inputMode).", e)
                _liveState.value = VoskLiveCaptureState(
                    engineState = VoskEngineState.Error(
                        "Error en motor offline: ${e.localizedMessage ?: "desconocido"}"
                    ),
                    inputMode = inputMode
                )
            }
        } finally {
            captureRunning.set(false)
            synchronized(audioLock) {
                try {
                    if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop()
                    }
                } catch (_: Exception) {
                }
                try {
                    recorder.release()
                } catch (_: Exception) {
                }
                if (audioRecord === recorder) {
                    audioRecord = null
                }
            }
            hwEffects.release()
            synchronized(recognizerLock) {
                if (ownsWake) {
                    try {
                        wakeRecognizer?.close()
                    } catch (_: Exception) {
                    }
                }
                if (ownsCommand) {
                    try {
                        commandRecognizer?.close()
                    } catch (_: Exception) {
                    }
                }
            }
            if (!released.get() &&
                (_liveState.value.engineState is VoskEngineState.Listening ||
                    _liveState.value.engineState is VoskEngineState.CapturingCommand)
            ) {
                _liveState.value = VoskLiveCaptureState(
                    engineState = VoskEngineState.Idle,
                    inputMode = inputMode
                )
            }
        }
    }

    /**
     * Modo de prueba de la captura del casco, elegido por adb sin reinstalar:
     * `setprop log.tag.MotoPilotCapTest DEBUG` = 1, `VERBOSE` = 2, cualquier otro valor = 0.
     */
    private fun runSingleScoCommandLoop(
        voskModel: Model,
        recorder: AudioRecord,
        onMicReady: () -> Unit,
        onCommandResult: (String?) -> Unit,
        onUnavailable: () -> Unit,
        audioGate: (() -> Boolean)? = null,
        onRealAudioStarted: (() -> Unit)? = null
    ) {
        var commandRecognizer: Recognizer? = null
        var ownsRecognizer = false
        var finalCommand: String? = null
        var failedBeforeStart = false
        val dsp = HelmetAudioDspProcessor(isBluetoothSco = true)
        // El intercom ya hace su reducción de ruido (AT+NREC=0), pero los filtros de Android
        // (AEC/NS/AGC) mejoran el reconocimiento: una prueba A/B en ruta lo confirmó.
        val hwEffects = HelmetAudioDspProcessor.attachHardwareEffects(recorder.audioSessionId)

        try {
            synchronized(recognizerLock) {
                val reusable = cachedCommandRecognizer
                if (reusable != null) {
                    reusable.reset()
                    commandRecognizer = reusable
                } else {
                    commandRecognizer = Recognizer(
                        voskModel,
                        SAMPLE_RATE_HZ.toFloat(),
                        activeCommandGrammarJson
                    )
                    ownsRecognizer = true
                }
            }
            val cmdRec = commandRecognizer
            if (cmdRec == null) {
                failedBeforeStart = true
            } else {
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    failedBeforeStart = true
                } else {
                var startMs = SystemClock.uptimeMillis()
                val gateStartMs = startMs
                var gateOpen = audioGate == null
                var lastSpeechChangeMs = 0L
                var lastVoiceEnergyMs = startMs
                var lastPartial = ""
                var smoothedRms = 0.25f
                // Sin callback de audio real (toque en pantalla), no hay etapa de senal "te escucho".
                var realAudioSeen = onRealAudioStarted == null
                var voskSuppressUntilMs = 0L

                _liveState.value = VoskLiveCaptureState(
                    engineState = VoskEngineState.CapturingCommand,
                    inputMode = VoskAudioInputMode.BLUETOOTH_SCO,
                    partialText = "",
                    audioLevel = 0.25f
                )
                mainHandler.post {
                    if (!released.get()) onMicReady()
                }

                val pcmBuffer = ShortArray(READ_CHUNK_SHORTS)
                while (captureRunning.get() && !released.get()) {
                    val samplesRead = try {
                        recorder.read(pcmBuffer, 0, pcmBuffer.size)
                    } catch (_: IllegalStateException) {
                        break
                    }
                    if (samplesRead < 0) break
                    if (samplesRead == 0) continue

                    val now = SystemClock.uptimeMillis()
                    if (!gateOpen) {
                        if (audioGate?.invoke() == true) {
                            gateOpen = true
                            // Los tiempos de espera cuentan desde que el casco puede escuchar.
                            startMs = now
                            lastVoiceEnergyMs = now
                            Log.d(TAG, "Vosk SCO: audio del casco disponible a ${now - gateStartMs} ms; escuchando.")
                        } else if (now - gateStartMs >= AUDIO_GATE_MAX_WAIT_MS) {
                            Log.w(TAG, "Vosk SCO: el audio del casco no llegó en ${now - gateStartMs} ms.")
                            break
                        } else {
                            continue
                        }
                    }
                    if (!realAudioSeen) {
                        var peak = 0
                        for (i in 0 until samplesRead) {
                            val a = abs(pcmBuffer[i].toInt())
                            if (a > peak) peak = a
                        }
                        val capReached = now - gateStartMs >= REAL_AUDIO_MAX_WAIT_MS
                        if (peak >= REAL_AUDIO_PEAK_THRESHOLD || capReached) {
                            realAudioSeen = true
                            // El casco recien entrega audio real del microfono: desde aqui cuentan
                            // los tiempos de espera y aqui suena la senal "te escucho".
                            startMs = now
                            lastVoiceEnergyMs = now
                            lastSpeechChangeMs = 0L
                            voskSuppressUntilMs = now + CUE_SUPPRESS_MS
                            Log.d(TAG, "Vosk SCO: audio real del casco a ${now - gateStartMs} ms (pico=$peak, cap=$capReached); senal te-escucho.")
                            onRealAudioStarted?.let { cb -> mainHandler.post { if (!released.get()) cb() } }
                        }
                        // El cuadro que disparo la deteccion es ambiente previo: no va al reconocedor.
                        continue
                    }
                    val filteredRms = dsp.processInPlace(pcmBuffer, samplesRead)
                    smoothedRms = (smoothedRms * 0.38f) + (filteredRms * 0.62f)
                    if (dsp.isCurrentFrameVocalActive(filteredRms)) {
                        lastVoiceEnergyMs = now
                    }

                    if (now < voskSuppressUntilMs) {
                        // Mientras suena la senal "te escucho" no damos audio al reconocedor (evita su eco).
                        continue
                    }

                    if (stopCommandRequested.compareAndSet(true, false)) {
                        val forced = synchronized(recognizerLock) {
                            cleanCommandText(extractJsonField(cmdRec.finalResult, "text"))
                        }
                        finalCommand = forced.ifBlank { lastPartial }.takeIf { it.isNotBlank() }
                        break
                    }

                    val (isFinal, rawResult) = synchronized(recognizerLock) {
                        val fin = cmdRec.acceptWaveForm(pcmBuffer, samplesRead)
                        if (fin) {
                            true to extractJsonField(cmdRec.result, "text")
                        } else {
                            false to extractJsonField(cmdRec.partialResult, "partial")
                        }
                    }

                    if (isFinal) {
                        val text = cleanCommandText(rawResult)
                        if (text.isNotBlank()) {
                            finalCommand = text
                            break
                        }
                    } else {
                        val partial = cleanCommandText(rawResult)
                        if (partial.isNotBlank() && partial != lastPartial) {
                            lastPartial = partial
                            lastSpeechChangeMs = now
                        }
                        _liveState.update {
                            it.copy(
                                engineState = VoskEngineState.CapturingCommand,
                                inputMode = VoskAudioInputMode.BLUETOOTH_SCO,
                                partialText = lastPartial,
                                audioLevel = smoothedRms
                            )
                        }

                        if (shouldEndpointNow(
                                partial = lastPartial,
                                nowMs = now,
                                lastSpeechChangeMs = lastSpeechChangeMs,
                                lastVoiceEnergyMs = lastVoiceEnergyMs
                            )
                        ) {
                            val finalized = synchronized(recognizerLock) {
                                cleanCommandText(extractJsonField(cmdRec.finalResult, "text"))
                            }
                            finalCommand = finalized.ifBlank { lastPartial }
                            break
                        } else if (lastPartial.isBlank() &&
                            (now - startMs >= COMMAND_INITIAL_TIMEOUT_MS)
                        ) {
                            Log.d(TAG, "Vosk SCO: timeout sin voz del usuario.")
                            break
                        } else if (now - startMs >= COMMAND_MAX_DURATION_MS) {
                            val finalized = synchronized(recognizerLock) {
                                cleanCommandText(extractJsonField(cmdRec.finalResult, "text"))
                            }
                            finalCommand = finalized.ifBlank { lastPartial }.takeIf { it.isNotBlank() }
                            break
                        }
                    }
                }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error en captura Vosk SCO.", e)
            failedBeforeStart = true
        } finally {
            captureRunning.set(false)
            scoSingleCaptureActive.set(false)
            synchronized(audioLock) {
                try {
                    if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop()
                    }
                } catch (_: Exception) {
                }
                try {
                    recorder.release()
                } catch (_: Exception) {
                }
                if (audioRecord === recorder) {
                    audioRecord = null
                }
            }
            hwEffects.release()
            synchronized(recognizerLock) {
                try {
                    if (ownsRecognizer) {
                        commandRecognizer?.close()
                    } else {
                        commandRecognizer?.reset()
                    }
                } catch (_: Exception) {
                }
            }
            if (!released.get()) {
                _liveState.value = VoskLiveCaptureState(
                    engineState = VoskEngineState.Idle,
                    inputMode = currentInputMode,
                    partialText = "",
                    audioLevel = 0f
                )
            }
        }

        if (!released.get()) {
            if (failedBeforeStart) {
                mainHandler.post(onUnavailable)
            } else {
                val result = finalCommand
                mainHandler.post {
                    if (!released.get()) onCommandResult(result)
                }
            }
        }
    }

    /**
     * Endpointing híbrido acústico-semántico:
     * - Comando válido de 2+ palabras ("poner música", "siguiente tema"): cierra tras ~250 ms
     *   sin cambios y ~220 ms de caída de energía vocal.
     * - Comando válido de 1 palabra ("pausa", "siguiente", "música"): cierra tras ~340 ms por si
     *   el usuario agrega sustantivo ("siguiente tema").
     * - Texto aún no mapeado a comando: espera 850 ms de pausa.
     */
    private fun shouldEndpointNow(
        partial: String,
        nowMs: Long,
        lastSpeechChangeMs: Long,
        lastVoiceEnergyMs: Long
    ): Boolean {
        if (partial.isBlank() || lastSpeechChangeMs <= 0L) return false
        val sinceTextChange = nowMs - lastSpeechChangeMs
        val sinceVoiceEnergy = nowMs - lastVoiceEnergyMs

        val isKnownCommand = VoiceCommandParser.parse(partial) !is CopilotCommand.Unknown
        if (!isKnownCommand) {
            return sinceTextChange >= COMMAND_UNRECOGNIZED_SILENCE_END_MS &&
                sinceVoiceEnergy >= 320L
        }

        val hasMultipleWords = partial.indexOf(' ') > 0
        val requiredTextStableMs = if (hasMultipleWords) {
            COMMAND_MULTIWORD_RECOGNIZED_END_MS
        } else {
            COMMAND_SINGLEWORD_RECOGNIZED_END_MS
        }
        return sinceTextChange >= requiredTextStableMs &&
            sinceVoiceEnergy >= COMMAND_ACOUSTIC_SILENCE_END_MS
    }

    private fun cleanCommandText(raw: String): String {
        val withoutUnk = raw
            .replace("[unk]", " ", ignoreCase = true)
            .replace("\\s+".toRegex(), " ")
            .trim()
        if (withoutUnk.isEmpty()) return ""
        return WakeWordMatcher.extractAfterWakeWord(withoutUnk) ?: withoutUnk
    }

    private fun stopCaptureInternal() {
        captureRunning.set(false)
        synchronized(audioLock) {
            try {
                audioRecord?.stop()
            } catch (_: Exception) {
            }
        }
        val thread = captureThread
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        captureThread = null
        synchronized(audioLock) {
            try {
                audioRecord?.release()
            } catch (_: Exception) {
            }
            audioRecord = null
        }
    }

    private fun findBluetoothInputDevice(): AudioDeviceInfo? {
        val inputs = audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS) ?: return null
        return inputs.firstOrNull { device ->
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    device.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
    }

    private fun findBuiltinMicDevice(): AudioDeviceInfo? {
        val inputs = audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS) ?: return null
        return inputs.firstOrNull { device ->
            device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
        }
    }

    private fun buildOptimizedGrammars(modelPath: String): Pair<String, String> {
        val wakeCandidates = WakeWordMatcher.VOSK_GRAMMAR_CANDIDATES +
            WakeWordMatcher.VOSK_ANTI_MUSIC_DECOY_WORDS
        val commandCandidates = VoiceCommandParser.VOSK_COMMAND_GRAMMAR_CANDIDATES
        val wordsFile = File(modelPath, "graph/words.txt")
        if (!wordsFile.isFile) {
            val fullWakeJson = JSONArray(wakeCandidates.distinct() + "[unk]").toString()
            val fullCommandJson = JSONArray(commandCandidates.distinct() + "[unk]").toString()
            return fullWakeJson to fullCommandJson
        }

        return try {
            val neededTokens = (wakeCandidates + commandCandidates)
                .flatMap { it.split(" ") }
                .toSet()
            val availableTokens = HashSet<String>()
            wordsFile.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val token = line.substringBefore(' ').trim()
                    if (token in neededTokens) {
                        availableTokens.add(token)
                        if (availableTokens.size == neededTokens.size) break
                    }
                }
            }

            val validWake = wakeCandidates
                .filter { phrase -> phrase.split(" ").all { it in availableTokens } }
                .distinct()
            val validCommands = commandCandidates
                .filter { phrase -> phrase.split(" ").all { it in availableTokens } }
                .distinct()

            val wakeJson = JSONArray((validWake.ifEmpty { listOf("copiloto") }) + "[unk]").toString()
            val commandJson = if (validCommands.isNotEmpty()) {
                JSONArray(validCommands + "[unk]").toString()
            } else {
                DEFAULT_COMMAND_GRAMMAR_JSON
            }
            wakeJson to commandJson
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo inspeccionar words.txt; usando gramáticas por defecto.", e)
            DEFAULT_WAKE_GRAMMAR_JSON to DEFAULT_COMMAND_GRAMMAR_JSON
        }
    }

    private fun extractJsonField(json: String?, key: String): String {
        if (json.isNullOrBlank()) return ""
        return try {
            JSONObject(json).optString(key, "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val TAG = "MotoPilot.VoskWake"
        private const val SAMPLE_RATE_HZ = 16_000
        // 640 muestras @ 16 kHz = 40 ms por bloque
        private const val READ_CHUNK_SHORTS = 640
        private const val WAKE_COOLDOWN_MS = 500L
        private const val COMMAND_MULTIWORD_RECOGNIZED_END_MS = 250L
        private const val COMMAND_SINGLEWORD_RECOGNIZED_END_MS = 340L
        private const val COMMAND_ACOUSTIC_SILENCE_END_MS = 220L
        private const val COMMAND_UNRECOGNIZED_SILENCE_END_MS = 850L
        // Deteccion del primer audio real del casco (el silencio digital previo tiene pico <= ~8).
        private const val REAL_AUDIO_PEAK_THRESHOLD = 60
        private const val REAL_AUDIO_MAX_WAIT_MS = 1500L
        // Ventana en la que se ignora el microfono mientras suena la senal "te escucho".
        private const val CUE_SUPPRESS_MS = 800L
        private const val COMMAND_INITIAL_TIMEOUT_MS = 3_200L
        private const val AUDIO_GATE_MAX_WAIT_MS = 2_500L
        private const val COMMAND_MAX_DURATION_MS = 6_500L
        private const val DEFAULT_WAKE_GRAMMAR_JSON =
            """["copiloto", "piloto", "hola moto", "oye moto", "moto piloto", "[unk]"]"""
        private const val DEFAULT_COMMAND_GRAMMAR_JSON =
            """["música", "poner música", "activar música", "reproducir música", "pausa", "pausar música", "siguiente", "siguiente tema", "anterior", "tema anterior", "[unk]"]"""
    }
}
