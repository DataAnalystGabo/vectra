package com.motopilot.app.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Visualizer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

data class CopilotVoiceOption(
    val id: String,
    val label: String,
    val isNeuralNetwork: Boolean,
    val localeTag: String
)

data class AudioHelperState(
    val isReady: Boolean = false,
    val isSpeaking: Boolean = false,
    val speechAmplitude: Float = 0f,
    val activeLocaleTag: String? = null,
    val activeVoiceId: String? = null,
    val activeVoiceLabel: String? = null,
    val availableVoices: List<CopilotVoiceOption> = emptyList(),
    val errorMessage: String? = null
)

/**
 * Helper desacoplado de la UI encargado de la lectura de voz en español offline:
 * - Prioriza Google TTS offline si está instalado y precalienta el motor al iniciar.
 * - Pre-sintetiza en caché WAV las respuestas cortas más frecuentes de MotoPilot para
 *   reproducirlas vía AudioTrack en <25 ms (eliminando el delay de 1.5 s) con ondas
 *   sincronizadas muestra por muestra al PCM real.
 * - Enruta todo por USAGE_MEDIA + STREAM_MUSIC con LoudnessEnhancer (+6.5 dB) en sesión dedicada.
 */
class AudioHelper(
    context: Context, private val lazyEngine: Boolean = false,
    private val externalDuckingController: AudioDuckingController? = null
) {

    private data class WavHeader(
        val sampleRate: Int,
        val channelCount: Int,
        val bitsPerSample: Int,
        val dataOffset: Int,
        val dataSize: Int
    )

    private data class CachedPcmAudio(
        val sampleRate: Int,
        val channelCount: Int,
        val trimmedPcmBytes: ByteArray
    )

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val connectivityManager = appContext.getSystemService(ConnectivityManager::class.java)
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val ownedDuckingController: AudioDuckingController? =
        if (externalDuckingController == null) AudioDuckingController(appContext) else null
    private val duckingController: AudioDuckingController
        get() = externalDuckingController ?: ownedDuckingController!!
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wavPlaybackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MotoPilot-WavAudio").apply { isDaemon = true }
    }
    private val lock = Any()
    private val utteranceCounter = AtomicInteger(0)
    private val wavPlaybackGeneration = AtomicLong(0L)

    private var textToSpeech: TextToSpeech? = null
    private var selectedPrimaryVoice: Voice? = null
    private var bestOfflineFallbackVoice: Voice? = null
    private var discoveredSpanishVoices: Map<String, Voice> = emptyMap()
    private var networkPrecacheFallbackTriggered: Boolean = false
    private var visualizer: Visualizer? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var activeAudioTrack: AudioTrack? = null
    private var ttsAudioSessionId: Int = AudioManager.ERROR
    private var activeUtteranceId: String? = null
    private var activeOnComplete: (() -> Unit)? = null
    private var currentSpokenText: String = ""
    private var activeUsedCommChannel: Boolean = false
    private var isReleased: Boolean = false

    private val cachedWavFiles = ConcurrentHashMap<String, File>()
    private val ramCachedAudios = ConcurrentHashMap<String, CachedPcmAudio>()
    private val pendingPrecacheMap = ConcurrentHashMap<String, Pair<String, File>>()
    private var precacheQueue: ArrayDeque<String> = ArrayDeque()
    private var cacheVoicePrefix: String = "default"

    @Volatile
    private var utteranceActive: Boolean = false

    @Volatile
    private var audioOnsetConfirmed: Boolean = false

    @Volatile
    private var visualizerHasRealSignal: Boolean = false

    @Volatile
    private var hasReceivedRangeStart: Boolean = false

    @Volatile
    private var targetWordAmplitude: Float = 0f

    @Volatile
    private var currentFallbackAmplitude: Float = 0f

    private var fallbackTickCount: Int = 0

    private val _state = MutableStateFlow(AudioHelperState())
    val state: StateFlow<AudioHelperState> = _state.asStateFlow()

    private val speechAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val communicationAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val onsetSafetyNetRunnable = Runnable {
        if (utteranceActive && !audioOnsetConfirmed && !isReleased) {
            audioOnsetConfirmed = true
            _state.update { it.copy(isSpeaking = true, speechAmplitude = 0.42f) }
            startFallbackEnvelopeLoop()
        }
    }

    private val fallbackEnvelopeRunnable = object : Runnable {
        override fun run() {
            if (!utteranceActive || !audioOnsetConfirmed || isReleased) return

            if (!visualizerHasRealSignal) {
                fallbackTickCount++
                val nextAmplitude = if (hasReceivedRangeStart) {
                    val smoothed = (currentFallbackAmplitude * 0.55f) + (targetWordAmplitude * 0.45f)
                    targetWordAmplitude = (targetWordAmplitude * 0.84f).coerceAtLeast(0.14f)
                    smoothed
                } else {
                    val t = fallbackTickCount * 0.24f
                    val wave = 0.45f +
                        (0.24f * sin(t.toDouble()).toFloat()) +
                        (0.16f * sin((t * 2.3f).toDouble()).toFloat())
                    wave.coerceIn(0.16f, 0.88f)
                }
                currentFallbackAmplitude = nextAmplitude
                _state.update { current ->
                    if (utteranceActive) {
                        current.copy(isSpeaking = true, speechAmplitude = nextAmplitude)
                    } else {
                        current
                    }
                }
            }

            mainHandler.postDelayed(this, ENVELOPE_TICK_MS)
        }
    }

    /** Equipo dedicado: con todas las frases en caché, se suelta el motor de voz para liberar memoria. */
    @Volatile
    var parkEngineWhenCached: Boolean = false
    private var engineParked = false
    private var pendingAfterUnpark: (() -> Unit)? = null

    private val parkEngineRunnable = Runnable { parkEngineNow() }

    private fun scheduleEnginePark() {
        if (!parkEngineWhenCached || isReleased) return
        mainHandler.removeCallbacks(parkEngineRunnable)
        mainHandler.postDelayed(parkEngineRunnable, ENGINE_PARK_DELAY_MS)
    }

    private fun parkEngineNow() {
        if (!parkEngineWhenCached || isReleased || engineParked) return
        val pendingSynthesis = synchronized(lock) { precacheQueue.isNotEmpty() }
        val allCached = FREQUENT_COPILOT_PHRASES.all { ramCachedAudios.containsKey(it) }
        if (utteranceActive || activeAudioTrack != null || pendingSynthesis || !allCached) {
            mainHandler.postDelayed(parkEngineRunnable, ENGINE_PARK_DELAY_MS)
            return
        }
        try {
            textToSpeech?.shutdown()
        } catch (_: Exception) {
        }
        textToSpeech = null
        engineParked = true
        prefs.edit().putString(PREF_LAST_CACHE_PREFIX, cacheVoicePrefix).apply()
        Log.i(TAG, "Motor de voz estacionado: las frases del copiloto salen de la caché.")
    }

    /** Vuelve a cargar el motor de voz y ejecuta [then] cuando está listo. */
    private fun unparkEngine(then: () -> Unit) {
        if (!engineParked) return
        engineParked = false
        pendingAfterUnpark = then
        Log.i(TAG, "Motor de voz reactivado para una frase fuera de la caché.")
        initializeTts(preferGoogleEngine = isPackageInstalled(GOOGLE_TTS_PACKAGE))
    }

    init {
        ttsAudioSessionId = audioManager?.generateAudioSessionId() ?: AudioManager.ERROR
        setupLoudnessEnhancer()
        if (lazyEngine) {
            parkEngineWhenCached = true
            // Después de construir el objeto: usa campos declarados más abajo.
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (!startFromDiskCacheOnly()) {
                    initializeTts(preferGoogleEngine = isPackageInstalled(GOOGLE_TTS_PACKAGE))
                }
            }
        } else {
            initializeTts(preferGoogleEngine = isPackageInstalled(GOOGLE_TTS_PACKAGE))
        }
    }

    /**
     * Arranque sin motor de voz: si todas las frases del copiloto ya están guardadas en disco
     * para la última voz usada, se cargan de ahí y el motor queda estacionado.
     */
    private fun startFromDiskCacheOnly(): Boolean {
        val prefix = prefs.getString(PREF_LAST_CACHE_PREFIX, null) ?: return false
        cacheVoicePrefix = prefix
        val dir = persistentCacheDir()
        val files = FREQUENT_COPILOT_PHRASES.associateWith { cacheFileForPhrase(dir, it) }
        if (files.values.any { !it.isFile || it.length() <= 1024L }) return false
        files.forEach { (phrase, file) ->
            cachedWavFiles[phrase] = file
            preloadWavIntoRamAsync(phrase, file)
        }
        engineParked = true
        _state.update { it.copy(isReady = true, errorMessage = null) }
        Log.i(TAG, "Arranque sin motor de voz: ${files.size} frases cargadas desde disco.")
        return true
    }

    /** Carga el motor de voz si estaba estacionado (por ejemplo, para elegir otra voz en Configuración). */
    fun ensureEngineLoaded() {
        if (engineParked) unparkEngine {}
    }

    private fun setupLoudnessEnhancer() {
        if (ttsAudioSessionId == AudioManager.ERROR) return
        try {
            loudnessEnhancer = LoudnessEnhancer(ttsAudioSessionId).apply {
                setTargetGain(TTS_GAIN_MILLIBELS)
                enabled = true
            }
            Log.i(TAG, "LoudnessEnhancer activo (+${TTS_GAIN_MILLIBELS / 100f} dB) en sesión TTS.")
        } catch (e: Exception) {
            Log.w(TAG, "LoudnessEnhancer no disponible en este dispositivo.", e)
            loudnessEnhancer = null
        }
    }

    private fun initializeTts(preferGoogleEngine: Boolean) {
        val listener = TextToSpeech.OnInitListener { status ->
            if (isReleased) return@OnInitListener

            if (status != TextToSpeech.SUCCESS) {
                if (preferGoogleEngine) {
                    Log.w(TAG, "Google TTS falló (status=$status); intentando motor TTS por defecto.")
                    textToSpeech?.shutdown()
                    textToSpeech = null
                    initializeTts(preferGoogleEngine = false)
                    return@OnInitListener
                }
                Log.e(TAG, "Error inicializando TextToSpeech (status=$status).")
                _state.update {
                    it.copy(
                        isReady = false,
                        errorMessage = "No se pudo inicializar el motor de voz (TTS)."
                    )
                }
                return@OnInitListener
            }

            val tts = textToSpeech ?: return@OnInitListener
            tts.setAudioAttributes(speechAudioAttributes)
            tts.setSpeechRate(TTS_SPEECH_RATE)
            tts.setPitch(TTS_PITCH)

            val selectedLocale = configureNaturalSpanishVoice(tts)
            if (selectedLocale == null) {
                Log.w(TAG, "Idioma español no disponible en el motor TTS del dispositivo.")
                _state.update {
                    it.copy(
                        isReady = false,
                        errorMessage = "El idioma español (es-AR / es-US / es-ES) no está instalado en el motor TTS."
                    )
                }
                return@OnInitListener
            }

            updateCacheVoicePrefix(tts.voice?.name ?: selectedLocale.toLanguageTag())

            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    if (isBackgroundUtterance(utteranceId)) return
                    Log.d(TAG, "TTS inició síntesis (id=$utteranceId).")
                    utteranceActive = true
                    audioOnsetConfirmed = false
                    visualizerHasRealSignal = false
                    hasReceivedRangeStart = false
                    targetWordAmplitude = 0f
                    currentFallbackAmplitude = 0f
                    fallbackTickCount = 0
                    _state.update { it.copy(errorMessage = null) }
                    mainHandler.post {
                        startSpeechVisualizer()
                        mainHandler.removeCallbacks(onsetSafetyNetRunnable)
                        mainHandler.postDelayed(onsetSafetyNetRunnable, ONSET_SAFETY_NET_MS)
                    }
                }

                override fun onRangeStart(
                    utteranceId: String?,
                    start: Int,
                    end: Int,
                    frame: Int
                ) {
                    if (isBackgroundUtterance(utteranceId)) return
                    if (utteranceId != activeUtteranceId || !utteranceActive) return
                    hasReceivedRangeStart = true
                    val text = currentSpokenText
                    val safeStart = start.coerceIn(0, text.length)
                    val safeEnd = end.coerceIn(safeStart, text.length)
                    val word = text.substring(safeStart, safeEnd).trim()
                    val lengthFactor = (word.length / 8f).coerceIn(0.28f, 1f)
                    val punctuationBoost = if (word.endsWith("!") || word.endsWith("?")) 0.15f else 0f
                    val pulse = (0.42f + (lengthFactor * 0.48f) + punctuationBoost)
                        .coerceIn(0.36f, 0.96f)
                    targetWordAmplitude = pulse

                    if (!audioOnsetConfirmed) {
                        audioOnsetConfirmed = true
                        currentFallbackAmplitude = pulse
                        mainHandler.removeCallbacks(onsetSafetyNetRunnable)
                        _state.update { it.copy(isSpeaking = true, speechAmplitude = pulse) }
                        mainHandler.post { startFallbackEnvelopeLoop() }
                    }
                }

                override fun onDone(utteranceId: String?) {
                    if (utteranceId == WARMUP_UTTERANCE_ID) return
                    if (utteranceId != null && utteranceId.startsWith(PRECACHE_PREFIX)) {
                        handlePrecacheCompleted(utteranceId, success = true)
                        return
                    }
                    Log.d(TAG, "TTS finalizó lectura (id=$utteranceId).")
                    finishUtteranceIfCurrent(utteranceId, error = null)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == WARMUP_UTTERANCE_ID) return
                    if (utteranceId != null && utteranceId.startsWith(PRECACHE_PREFIX)) {
                        handlePrecacheCompleted(utteranceId, success = false)
                        return
                    }
                    Log.e(TAG, "TTS error en lectura (id=$utteranceId).")
                    finishUtteranceIfCurrent(
                        utteranceId,
                        error = "Error al reproducir lectura de voz."
                    )
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId == WARMUP_UTTERANCE_ID) return
                    if (utteranceId != null && utteranceId.startsWith(PRECACHE_PREFIX)) {
                        handlePrecacheCompleted(utteranceId, success = false)
                        return
                    }
                    Log.e(TAG, "TTS error en lectura (id=$utteranceId, code=$errorCode).")
                    finishUtteranceIfCurrent(
                        utteranceId,
                        error = "Error de TTS (código $errorCode)."
                    )
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    if (isBackgroundUtterance(utteranceId)) return
                    Log.d(TAG, "TTS detenido (id=$utteranceId, interrupted=$interrupted).")
                    finishUtteranceIfCurrent(utteranceId, error = null)
                }
            })

            Log.i(TAG, "TextToSpeech listo con idioma ${selectedLocale.toLanguageTag()} (voz=${tts.voice?.name}).")
            _state.update {
                it.copy(
                    isReady = true,
                    activeLocaleTag = selectedLocale.toLanguageTag(),
                    activeVoiceId = selectedPrimaryVoice?.name,
                    activeVoiceLabel = selectedPrimaryVoice?.let { v -> buildFriendlyVoiceLabel(v, 0) }
                        ?: selectedLocale.toLanguageTag(),
                    errorMessage = null
                )
            }

            // Limpiamos la caché robótica antigua si existía en cacheDir
            wavPlaybackExecutor.execute {
                try {
                    File(appContext.cacheDir, LEGACY_TTS_CACHE_DIR_NAME).deleteRecursively()
                } catch (_: Exception) {
                }
            }

            tts.playSilentUtterance(10L, TextToSpeech.QUEUE_ADD, WARMUP_UTTERANCE_ID)
            startPrecachingFrequentPhrases()
            pendingAfterUnpark?.let { pending ->
                pendingAfterUnpark = null
                mainHandler.postDelayed(pending, 250L)
            }
            scheduleEnginePark()
        }

        textToSpeech = if (preferGoogleEngine) {
            Log.i(TAG, "Inicializando Google Speech Services ($GOOGLE_TTS_PACKAGE) con soporte Neural.")
            TextToSpeech(appContext, listener, GOOGLE_TTS_PACKAGE)
        } else {
            TextToSpeech(appContext, listener)
        }
    }

    /**
     * Cambia en caliente la voz del copiloto, persiste la preferencia, re-cachea las frases
     * frecuentes en RAM/disco y reproduce una muestra inmediata.
     */
    fun selectVoice(
        voiceId: String,
        useCommunicationChannel: Boolean = false,
        playPreview: Boolean = true
    ) {
        if (engineParked) {
            unparkEngine { selectVoice(voiceId, useCommunicationChannel, playPreview) }
            return
        }
        val tts = textToSpeech ?: return
        scheduleEnginePark()
        val targetVoice = discoveredSpanishVoices[voiceId] ?: return
        stop()

        val res = tts.setVoice(targetVoice)
        if (res != TextToSpeech.SUCCESS) {
            Log.w(TAG, "No se pudo aplicar la voz $voiceId.")
            return
        }

        selectedPrimaryVoice = targetVoice
        networkPrecacheFallbackTriggered = false
        prefs.edit().putString(PREF_SELECTED_VOICE_ID, voiceId).apply()
        updateCacheVoicePrefix(targetVoice.name)

        cachedWavFiles.clear()
        ramCachedAudios.clear()
        pendingPrecacheMap.clear()
        synchronized(lock) {
            precacheQueue.clear()
        }

        val matchingOption = _state.value.availableVoices.firstOrNull { it.id == voiceId }
        _state.update {
            it.copy(
                activeLocaleTag = targetVoice.locale.toLanguageTag(),
                activeVoiceId = targetVoice.name,
                activeVoiceLabel = matchingOption?.label ?: buildFriendlyVoiceLabel(targetVoice, 0),
                errorMessage = null
            )
        }

        startPrecachingFrequentPhrases()
        if (playPreview) {
            speak(
                text = "Hola, soy Vectra. Así suena mi nueva voz.",
                useCommunicationChannel = useCommunicationChannel
            )
        }
    }

    private fun updateCacheVoicePrefix(rawName: String) {
        cacheVoicePrefix = rawName
            .replace("[^a-zA-Z0-9_-]".toRegex(), "_")
            .take(48)
    }

    private fun persistentCacheDir(): File {
        return File(appContext.filesDir, TTS_CACHE_DIR_NAME).apply { mkdirs() }
    }

    private fun startPrecachingFrequentPhrases() {
        val cacheDir = persistentCacheDir()
        val toSynthesize = ArrayDeque<String>()

        // Si la voz elegida requiere red pero no hay internet ni archivos ya guardados,
        // usamos temporalmente la mejor voz local para garantizar respuesta <10 ms offline.
        val activeVoice = selectedPrimaryVoice
        if (activeVoice != null && activeVoice.isNetworkConnectionRequired && !isNetworkAvailable()) {
            val anyCachedAlready = FREQUENT_COPILOT_PHRASES.any { phrase ->
                val f = cacheFileForPhrase(cacheDir, phrase)
                f.isFile && f.length() > 1024L
            }
            if (!anyCachedAlready) {
                switchToOfflineFallbackForPrecache()
                return
            }
        }

        for (phrase in FREQUENT_COPILOT_PHRASES) {
            val file = cacheFileForPhrase(cacheDir, phrase)
            if (file.isFile && file.length() > 1024L) {
                cachedWavFiles[phrase] = file
                preloadWavIntoRamAsync(phrase, file)
            } else {
                toSynthesize.addLast(phrase)
            }
        }

        if (toSynthesize.isEmpty()) {
            Log.i(TAG, "Caché instantánea Neural/HD lista en RAM (${cachedWavFiles.size} frases).")
            return
        }

        if (activeVoice?.isNetworkConnectionRequired == true && !isNetworkAvailable()) {
            Log.i(TAG, "Sin red para completar frases faltantes; usando las ya cacheadas en disco.")
            return
        }

        synchronized(lock) {
            precacheQueue = toSynthesize
        }
        mainHandler.postDelayed({ enqueueNextPrecacheItem() }, 180L)
    }

    private fun switchToOfflineFallbackForPrecache() {
        val tts = textToSpeech ?: return
        val fallback = bestOfflineFallbackVoice ?: return
        if (selectedPrimaryVoice?.name == fallback.name) return
        Log.i(TAG, "Sin red para pre-síntesis Neural; usando mejor voz local (${fallback.name}).")
        if (tts.setVoice(fallback) == TextToSpeech.SUCCESS) {
            updateCacheVoicePrefix(fallback.name)
            startPrecachingFrequentPhrases()
        }
    }

    private fun enqueueNextPrecacheItem() {
        if (isReleased) return
        val tts = textToSpeech ?: return
        if (utteranceActive || activeAudioTrack != null) {
            mainHandler.postDelayed({ enqueueNextPrecacheItem() }, 750L)
            return
        }

        val nextPhrase = synchronized(lock) {
            if (precacheQueue.isEmpty()) null else precacheQueue.removeFirst()
        } ?: return

        // Aseguramos que la voz primaria esté activa antes de sintetizar a disco
        selectedPrimaryVoice?.let { primary ->
            if (!networkPrecacheFallbackTriggered && tts.voice?.name != primary.name) {
                if (!primary.isNetworkConnectionRequired || isNetworkAvailable()) {
                    tts.setVoice(primary)
                }
            }
        }

        val cacheDir = persistentCacheDir()
        val outFile = cacheFileForPhrase(cacheDir, nextPhrase)
        val id = "${PRECACHE_PREFIX}${utteranceCounter.incrementAndGet()}"
        pendingPrecacheMap[id] = nextPhrase to outFile

        val res = tts.synthesizeToFile(nextPhrase, Bundle(), outFile, id)
        if (res != TextToSpeech.SUCCESS) {
            pendingPrecacheMap.remove(id)
            mainHandler.postDelayed({ enqueueNextPrecacheItem() }, 250L)
        }
    }

    private fun handlePrecacheCompleted(utteranceId: String, success: Boolean) {
        val entry = pendingPrecacheMap.remove(utteranceId)
        if (entry != null) {
            val (phrase, file) = entry
            if (success && file.isFile && file.length() > 1024L) {
                cachedWavFiles[phrase] = file
                preloadWavIntoRamAsync(phrase, file)
                Log.d(TAG, "Frase natural pre-cacheada en RAM: \"$phrase\" (${file.length()} bytes)")
            } else {
                file.delete()
                // Si el motor rechazó synthesizeToFile sobre una voz de red, caemos una sola vez a la mejor voz local
                if (!networkPrecacheFallbackTriggered &&
                    selectedPrimaryVoice?.isNetworkConnectionRequired == true
                ) {
                    networkPrecacheFallbackTriggered = true
                    synchronized(lock) { precacheQueue.clear() }
                    switchToOfflineFallbackForPrecache()
                    return
                }
            }
        }
        mainHandler.postDelayed({ enqueueNextPrecacheItem() }, 90L)
    }

    private fun preloadWavIntoRamAsync(phrase: String, wavFile: File) {
        wavPlaybackExecutor.execute {
            if (isReleased) return@execute
            loadAndTrimWav(wavFile)?.let { trimmed ->
                ramCachedAudios[phrase] = trimmed
            }
        }
    }

    private fun cacheFileForPhrase(dir: File, phrase: String): File {
        val hash = phrase.hashCode().toUInt().toString(16)
        return File(dir, "${cacheVoicePrefix}_r${(TTS_SPEECH_RATE * 100).toInt()}p${(TTS_PITCH * 100).toInt()}_$hash.wav")
    }

    private fun isBackgroundUtterance(utteranceId: String?): Boolean {
        return utteranceId == WARMUP_UTTERANCE_ID ||
            (utteranceId != null && utteranceId.startsWith(PRECACHE_PREFIX))
    }

    /**
     * Descubre y puntúa todas las voces en español disponibles en el motor TTS:
     * - Prioriza voces Neural / WaveNet de Latinoamérica (`es-AR`, `es-US`, `es-419`, `es-MX`)
     *   como `sfb`, `esd`, `esf` (mucho más humanas y cálidas que la antigua `es-es-x-eee-local`).
     * - Pre-sintetiza las frases en `filesDir` para que suenen con calidad Neural en <10 ms incluso offline.
     * - Guarda también `bestOfflineFallbackVoice` para lecturas dinámicas cuando no haya señal en ruta.
     */
    private fun configureNaturalSpanishVoice(tts: TextToSpeech): Locale? {
        try {
            val allSpanishVoices = tts.voices
                ?.filter { voice ->
                    voice.locale.language.equals("es", ignoreCase = true) &&
                        !voice.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
                }
                .orEmpty()

            if (allSpanishVoices.isNotEmpty()) {
                val onlineNow = isNetworkAvailable()
                bestOfflineFallbackVoice = allSpanishVoices
                    .filter { !it.isNetworkConnectionRequired }
                    .maxByOrNull { scoreSpanishVoice(it, allowNetworkBonus = false) }

                val sortedVoices = allSpanishVoices
                    .sortedByDescending { scoreSpanishVoice(it, allowNetworkBonus = true) }

                discoveredSpanishVoices = sortedVoices.associateBy { it.name }

                // Armamos hasta 6 opciones curadas (mejores Neurales + mejores Locales) para Configuración
                val topNeural = sortedVoices.filter { it.isNetworkConnectionRequired }.take(4)
                val topLocal = sortedVoices.filter { !it.isNetworkConnectionRequired }.take(2)
                val curated = (topNeural + topLocal).distinctBy { it.name }
                val options = curated.mapIndexed { idx, voice ->
                    CopilotVoiceOption(
                        id = voice.name,
                        label = buildFriendlyVoiceLabel(voice, idx + 1),
                        isNeuralNetwork = voice.isNetworkConnectionRequired,
                        localeTag = voice.locale.toLanguageTag()
                    )
                }
                _state.update { it.copy(availableVoices = options) }

                val savedId = prefs.getString(PREF_SELECTED_VOICE_ID, null)
                val savedVoice = savedId?.let { discoveredSpanishVoices[it] }

                val chosen = when {
                    savedVoice != null -> savedVoice
                    onlineNow -> sortedVoices.first()
                    else -> bestOfflineFallbackVoice ?: sortedVoices.first()
                }

                if (tts.setVoice(chosen) == TextToSpeech.SUCCESS) {
                    selectedPrimaryVoice = chosen
                    Log.i(
                        TAG,
                        "Voz natural seleccionada: ${chosen.name} (${chosen.locale.toLanguageTag()}, neural=${chosen.isNetworkConnectionRequired}, quality=${chosen.quality})"
                    )
                    return chosen.locale
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo consultar tts.voices; usando setLanguage.", e)
        }

        val candidates = listOf(
            Locale.forLanguageTag("es-AR"),
            Locale.forLanguageTag("es-US"),
            Locale.forLanguageTag("es-MX"),
            Locale.forLanguageTag("es-ES"),
            Locale.forLanguageTag("es")
        )
        for (locale in candidates) {
            val result = tts.setLanguage(locale)
            if ((result != TextToSpeech.LANG_MISSING_DATA) &&
                (result != TextToSpeech.LANG_NOT_SUPPORTED)
            ) {
                return locale
            }
        }
        return null
    }

    private fun scoreSpanishVoice(voice: Voice, allowNetworkBonus: Boolean): Int {
        var score = voice.quality
        val tag = voice.locale.toLanguageTag().lowercase()
        val name = voice.name.lowercase()

        // Preferimos español rioplatense / latinoamericano sobre español ibérico antiguo
        score += when {
            tag.startsWith("es-ar") -> 460
            tag.startsWith("es-us") || tag.startsWith("es-419") || tag.startsWith("es-mx") -> 420
            tag.startsWith("es-es") -> 280
            else -> 200
        }

        // Voces Neural2 / WaveNet de Google Speech Services suenan dramáticamente más humanas
        if (allowNetworkBonus && voice.isNetworkConnectionRequired) {
            score += 520
        }
        if (name.contains("neural") || name.contains("wavenet") || name.contains("studio") || name.contains("journey")) {
            score += 240
        }

        // Familias modernas de Google Assistant (sfb, esd, esf, esc, eef, eed) vs familia robótica antigua (eee)
        when {
            name.contains("-sfb-") || name.contains("-esd-") || name.contains("-esf-") -> score += 210
            name.contains("-esc-") || name.contains("-eef-") || name.contains("-eed-") -> score += 160
            name.contains("-eee-") -> score -= 240
        }

        if (!voice.isNetworkConnectionRequired && voice.latency <= Voice.LATENCY_NORMAL) {
            score += 60
        }
        return score
    }

    private fun buildFriendlyVoiceLabel(voice: Voice, index: Int): String {
        val tag = voice.locale.toLanguageTag().lowercase()
        val region = when {
            tag.startsWith("es-ar") -> "Argentina"
            tag.startsWith("es-us") || tag.startsWith("es-419") -> "LatAm"
            tag.startsWith("es-mx") -> "México"
            tag.startsWith("es-es") -> "España"
            else -> "Español"
        }
        val variantCode = voice.name
            .substringAfter("-x-", "")
            .substringBefore("-")
            .uppercase()
            .takeIf { it.isNotBlank() }
        val engineKind = if (voice.isNetworkConnectionRequired) "Neural HD" else "Local"
        return if (variantCode != null) {
            "$region $engineKind · $variantCode"
        } else if (index > 0) {
            "$region $engineKind #$index"
        } else {
            "$region $engineKind"
        }
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = connectivityManager ?: return false
        return try {
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Reproduce el saludo instantáneo "¡Ey!" del copiloto en reemplazo del bip tradicional,
     * directo desde RAM (sin silencio inicial, <10 ms de disparo).
     */
    fun playWakeGreeting(
        useCommunicationChannel: Boolean,
        animateWaves: Boolean = false,
        onComplete: (() -> Unit)? = null
    ): Boolean {
        return speakInternal(
            text = WAKE_GREETING_PHRASE,
            useCommunicationChannel = useCommunicationChannel,
            animateWaves = animateWaves,
            onComplete = onComplete
        )
    }

    /**
     * Lee el texto en español.
     * - Con [useCommunicationChannel] = true: habla directamente por la sesión Bluetooth SCO
     *   ya abierta (USAGE_VOICE_COMMUNICATION, 0 ms de pre-roll, sin tocar AudioFocus de música),
     *   eliminando el delay de cambio de perfil y permitiendo conversaciones fluidas en el casco.
     * - Con [useCommunicationChannel] = false: reproduce por STREAM_MUSIC con ducking (MAY_DUCK).
     */
    fun speak(
        text: String,
        useCommunicationChannel: Boolean = false,
        onComplete: (() -> Unit)? = null
    ): Boolean {
        return speakInternal(
            text = text,
            useCommunicationChannel = useCommunicationChannel,
            animateWaves = true,
            onComplete = onComplete
        )
    }

    private fun speakInternal(
        text: String,
        useCommunicationChannel: Boolean,
        animateWaves: Boolean,
        onComplete: (() -> Unit)?
    ): Boolean {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return false
        if (isReleased) return false

        val ramCached = ramCachedAudios[cleanText]
        if (ramCached != null) {
            return playCachedPcmInstantly(
                phraseKey = cleanText,
                cachedAudio = ramCached,
                sourceFile = cachedWavFiles[cleanText],
                useCommunicationChannel = useCommunicationChannel,
                animateWaves = animateWaves,
                onComplete = onComplete
            )
        }

        val cachedFile = cachedWavFiles[cleanText]
        if (cachedFile != null && cachedFile.isFile && cachedFile.length() > 1024L) {
            return playCachedPcmInstantly(
                phraseKey = cleanText,
                cachedAudio = null,
                sourceFile = cachedFile,
                useCommunicationChannel = useCommunicationChannel,
                animateWaves = animateWaves,
                onComplete = onComplete
            )
        }

        if (engineParked) {
            unparkEngine { speakInternal(text, useCommunicationChannel, animateWaves, onComplete) }
            return true
        }
        val tts = textToSpeech
        if (tts == null || !_state.value.isReady) {
            _state.update {
                it.copy(errorMessage = "El motor de voz aún no está listo.")
            }
            return false
        }
        scheduleEnginePark()

        stopActiveWavPlaybackOnly()

        if (!useCommunicationChannel && !requestDuckingFocus()) {
            _state.update {
                it.copy(errorMessage = "No se pudo obtener foco de audio para hablar.")
            }
            return false
        }

        val utteranceId = "motopilot_${utteranceCounter.incrementAndGet()}"
        synchronized(lock) {
            activeUtteranceId = utteranceId
            activeOnComplete = onComplete
            currentSpokenText = cleanText
            activeUsedCommChannel = useCommunicationChannel
        }

        tts.setAudioAttributes(
            if (useCommunicationChannel) communicationAudioAttributes else speechAudioAttributes
        )

        // Para frases dinámicas no cacheadas (ej. lectura de WhatsApp): si la voz activa es Neural
        // de red pero estamos en ruta sin internet, conmutamos al instante a la mejor voz local.
        val primaryVoice = selectedPrimaryVoice
        if (primaryVoice != null) {
            val voiceForNow = if (primaryVoice.isNetworkConnectionRequired && !isNetworkAvailable()) {
                bestOfflineFallbackVoice ?: primaryVoice
            } else {
                primaryVoice
            }
            if (tts.voice?.name != voiceForNow.name) {
                tts.setVoice(voiceForNow)
            }
        }

        val params = Bundle().apply {
            putInt(
                TextToSpeech.Engine.KEY_PARAM_STREAM,
                if (useCommunicationChannel) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
            )
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            if (!useCommunicationChannel && ttsAudioSessionId != AudioManager.ERROR) {
                putInt(TextToSpeech.Engine.KEY_PARAM_SESSION_ID, ttsAudioSessionId)
            }
        }

        val queueMode = if (!useCommunicationChannel && shouldInjectBluetoothWakePreRoll()) {
            Log.d(TAG, "Inyectando pre-roll de despertar A2DP (${BT_A2DP_WAKE_PREROLL_MS} ms) antes de TTS.")
            tts.playSilentUtterance(
                BT_A2DP_WAKE_PREROLL_MS.toLong(),
                TextToSpeech.QUEUE_FLUSH,
                WARMUP_UTTERANCE_ID
            )
            TextToSpeech.QUEUE_ADD
        } else {
            TextToSpeech.QUEUE_FLUSH
        }

        val speakResult = tts.speak(cleanText, queueMode, params, utteranceId)
        if (speakResult != TextToSpeech.SUCCESS) {
            Log.e(TAG, "tts.speak devolvió error ($speakResult).")
            synchronized(lock) {
                if (activeUtteranceId == utteranceId) {
                    activeOnComplete = null
                }
            }
            finishUtteranceIfCurrent(utteranceId, error = "No se pudo iniciar la lectura de voz.")
            return false
        }

        return true
    }

    private fun playCachedPcmInstantly(
        phraseKey: String,
        cachedAudio: CachedPcmAudio?,
        sourceFile: File?,
        useCommunicationChannel: Boolean,
        animateWaves: Boolean,
        onComplete: (() -> Unit)?
    ): Boolean {
        synchronized(lock) {
            activeUtteranceId = null
            activeOnComplete = null
        }
        utteranceActive = false
        audioOnsetConfirmed = false
        textToSpeech?.stop()
        stopAudioTracking()

        if (!useCommunicationChannel && !requestDuckingFocus()) {
            _state.update { it.copy(errorMessage = "No se pudo obtener foco de audio para hablar.") }
            return false
        }

        val generation = wavPlaybackGeneration.incrementAndGet()
        wavPlaybackExecutor.execute {
            if (isReleased || wavPlaybackGeneration.get() != generation) return@execute

            var track: AudioTrack? = null
            var playbackSucceeded = false
            try {
                val pcmSource = cachedAudio
                    ?: sourceFile?.let { loadAndTrimWav(it) }
                    ?: throw IllegalArgumentException("Audio PCM en caché no disponible.")

                val speechBytes = pcmSource.trimmedPcmBytes.copyOf()
                val sampleRate = pcmSource.sampleRate
                val channelCount = pcmSource.channelCount
                val bytesPerFrame = channelCount * 2
                val speechFrames = speechBytes.size / bytesPerFrame
                val fadeInSamples = ((sampleRate * channelCount * WAV_FADE_IN_MS) / 1000)
                    .coerceAtLeast(1)
                val fadeOutSamples = ((sampleRate * channelCount * WAV_FADE_OUT_MS) / 1000)
                    .coerceAtLeast(1)
                val gain = if (useCommunicationChannel) SOFTWARE_SCO_GAIN else SOFTWARE_WAV_GAIN

                val rmsBuckets = processFullPcm16AndComputeEnvelope(
                    bytes = speechBytes,
                    sampleRate = sampleRate,
                    channelCount = channelCount,
                    fadeInSamples = fadeInSamples,
                    fadeOutSamples = fadeOutSamples,
                    gain = gain
                )

                val usePreRoll = !useCommunicationChannel && shouldInjectBluetoothWakePreRoll()
                val preRollFrames = if (usePreRoll) {
                    (sampleRate * BT_A2DP_WAKE_PREROLL_MS) / 1000
                } else {
                    0
                }
                val tailMs = if (useCommunicationChannel) WAV_SILENT_TAIL_SCO_MS else WAV_SILENT_TAIL_MS
                val tailFrames = (sampleRate * tailMs) / 1000
                val preRollBytes = preRollFrames * bytesPerFrame
                val tailBytes = tailFrames * bytesPerFrame

                val fullBuffer = ByteArray(preRollBytes + speechBytes.size + tailBytes)
                System.arraycopy(speechBytes, 0, fullBuffer, preRollBytes, speechBytes.size)

                val channelMask = if (channelCount == 1) {
                    AudioFormat.CHANNEL_OUT_MONO
                } else {
                    AudioFormat.CHANNEL_OUT_STEREO
                }
                val audioFormat = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()

                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    channelMask,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(2048)

                // Importante para frases muy cortas como "¡Ey!" (~18 KB):
                // En AudioTrack.MODE_STREAM, AudioFlinger no empieza a reproducir hasta recibir
                // suficientes bytes para llenar su umbral interno. Usamos minBuf*2 (~6-8 KB)
                // y si el audio fuera menor, rellenamos silencio al final + track.stop() para
                // forzar el vaciado inmediato de todos los frames.
                val streamBufferBytes = minBuf * 2
                val paddedBuffer = if (fullBuffer.size < streamBufferBytes) {
                    ByteArray(streamBufferBytes).also { dst ->
                        System.arraycopy(fullBuffer, 0, dst, 0, fullBuffer.size)
                    }
                } else {
                    fullBuffer
                }
                val playableFrames = fullBuffer.size / bytesPerFrame

                val trackAttributes = if (useCommunicationChannel) {
                    communicationAudioAttributes
                } else {
                    speechAudioAttributes
                }

                track = AudioTrack.Builder()
                    .setAudioAttributes(trackAttributes)
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(streamBufferBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioTrack MODE_STREAM no se inicializó.")
                }

                synchronized(lock) {
                    activeAudioTrack = track
                }

                var offset = 0
                val initialPrefill = minOf(streamBufferBytes, paddedBuffer.size)
                val prefilled = track.write(
                    paddedBuffer,
                    0,
                    initialPrefill,
                    AudioTrack.WRITE_NON_BLOCKING
                )
                if (prefilled > 0) {
                    offset = prefilled
                }

                Log.d(
                    TAG,
                    "Reproduciendo PCM en RAM MODE_STREAM (sco=$useCommunicationChannel, preRoll=$usePreRoll, animate=$animateWaves, bytes=${paddedBuffer.size}, buf=$streamBufferBytes)."
                )
                track.play()

                val framesPerBucket = ((sampleRate * ENVELOPE_TICK_MS) / 1000L)
                    .toInt()
                    .coerceAtLeast(1)
                var smoothedAmp = 0f
                val writeChunkBytes = 4096

                while (offset < paddedBuffer.size && !isReleased && wavPlaybackGeneration.get() == generation) {
                    val toWrite = minOf(writeChunkBytes, paddedBuffer.size - offset)
                    val written = track.write(paddedBuffer, offset, toWrite, AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) break
                    offset += written

                    if (animateWaves) {
                        val headFrame = track.playbackHeadPosition
                        if (headFrame >= preRollFrames && headFrame < preRollFrames + speechFrames) {
                            val bucketIdx = ((headFrame - preRollFrames) / framesPerBucket)
                                .coerceIn(0, (rmsBuckets.size - 1).coerceAtLeast(0))
                            val rawAmp = if (rmsBuckets.isNotEmpty()) rmsBuckets[bucketIdx] else 0.4f
                            val boosted = (rawAmp * 4.2f).coerceIn(0f, 1f)
                            smoothedAmp = (smoothedAmp * 0.35f) + (boosted * 0.65f)
                            _state.update {
                                it.copy(
                                    isSpeaking = true,
                                    speechAmplitude = smoothedAmp,
                                    errorMessage = null
                                )
                            }
                        }
                    }
                }

                // Calculamos SOLO los frames que todavía quedan en el buffer de AudioFlinger
                // ANTES de track.stop() (en Samsung/Android track.stop() congela playbackHeadPosition).
                val headBeforeStop = track.playbackHeadPosition.coerceIn(0, playableFrames)
                val remainingFrames = (playableFrames - headBeforeStop).coerceAtLeast(0)
                val drainMarginMs = if (useCommunicationChannel) 25L else 55L
                val remainingDrainMs = ((remainingFrames * 1000L) / sampleRate) + drainMarginMs

                // Indicamos fin de stream para que AudioFlinger drene inmediatamente los últimos frames
                try {
                    track.stop()
                } catch (_: Exception) {
                }

                val drainStartMs = android.os.SystemClock.uptimeMillis()
                val drainDeadlineMs = drainStartMs + remainingDrainMs
                while (!isReleased && wavPlaybackGeneration.get() == generation) {
                    val nowMs = android.os.SystemClock.uptimeMillis()
                    val headFrame = track.playbackHeadPosition
                    if (headFrame >= playableFrames || nowMs >= drainDeadlineMs) {
                        break
                    }
                    if (animateWaves) {
                        val estimatedFrame = if (headFrame > headBeforeStop) {
                            headFrame
                        } else {
                            headBeforeStop + (((nowMs - drainStartMs) * sampleRate) / 1000L).toInt()
                        }
                        if (estimatedFrame >= preRollFrames && estimatedFrame < preRollFrames + speechFrames) {
                            val bucketIdx = ((estimatedFrame - preRollFrames) / framesPerBucket)
                                .coerceIn(0, (rmsBuckets.size - 1).coerceAtLeast(0))
                            val rawAmp = if (rmsBuckets.isNotEmpty()) rmsBuckets[bucketIdx] else 0.4f
                            val boosted = (rawAmp * 4.2f).coerceIn(0f, 1f)
                            smoothedAmp = (smoothedAmp * 0.35f) + (boosted * 0.65f)
                            _state.update {
                                it.copy(
                                    isSpeaking = true,
                                    speechAmplitude = smoothedAmp,
                                    errorMessage = null
                                )
                            }
                        } else if (estimatedFrame >= preRollFrames + speechFrames) {
                            _state.update { it.copy(isSpeaking = false, speechAmplitude = 0f) }
                        }
                    }
                    try {
                        Thread.sleep(ENVELOPE_TICK_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                }

                playbackSucceeded = !isReleased && wavPlaybackGeneration.get() == generation
            } catch (e: Exception) {
                Log.w(TAG, "Falló reproducción PCM en RAM; limpiando caché y usando respaldo TTS.", e)
                ramCachedAudios.remove(phraseKey)
                cachedWavFiles.remove(phraseKey)
                sourceFile?.delete()
            } finally {
                synchronized(lock) {
                    if (activeAudioTrack === track) {
                        activeAudioTrack = null
                    }
                }
                try {
                    track?.stop()
                } catch (_: Exception) {
                }
                try {
                    track?.release()
                } catch (_: Exception) {
                }

                if (wavPlaybackGeneration.get() == generation) {
                    duckingController.onUtteranceFinished(
                        wasWakeGreeting = (phraseKey == WAKE_GREETING_PHRASE),
                        usedCommunicationChannel = useCommunicationChannel
                    )
                    if (animateWaves) {
                        _state.update { it.copy(isSpeaking = false, speechAmplitude = 0f) }
                    }
                    if (playbackSucceeded) {
                        if (onComplete != null) {
                            mainHandler.post(onComplete)
                        }
                    } else if (!isReleased) {
                        // Respaldo garantizado: si AudioTrack falló, intentamos TTS directo
                        // y SIEMPRE aseguramos ejecutar onComplete para no bloquear acciones de música/SCO.
                        mainHandler.post {
                            val fallbackStarted = speakWithTtsDirect(
                                cleanText = phraseKey,
                                useCommunicationChannel = useCommunicationChannel,
                                onComplete = onComplete
                            )
                            if (!fallbackStarted) {
                                onComplete?.invoke()
                            }
                        }
                    }
                }
            }
        }
        return true
    }

    private fun speakWithTtsDirect(
        cleanText: String,
        useCommunicationChannel: Boolean,
        onComplete: (() -> Unit)?
    ): Boolean {
        val tts = textToSpeech
        if (isReleased || tts == null || !_state.value.isReady) return false
        if (!useCommunicationChannel && !requestDuckingFocus()) return false

        val utteranceId = "motopilot_${utteranceCounter.incrementAndGet()}"
        synchronized(lock) {
            activeUtteranceId = utteranceId
            activeOnComplete = onComplete
            currentSpokenText = cleanText
            activeUsedCommChannel = useCommunicationChannel
        }

        tts.setAudioAttributes(
            if (useCommunicationChannel) communicationAudioAttributes else speechAudioAttributes
        )

        // Para frases dinámicas no cacheadas (ej. lectura de WhatsApp): si la voz activa es Neural
        // de red pero estamos en ruta sin internet, conmutamos al instante a la mejor voz local.
        val primaryVoice = selectedPrimaryVoice
        if (primaryVoice != null) {
            val voiceForNow = if (primaryVoice.isNetworkConnectionRequired && !isNetworkAvailable()) {
                bestOfflineFallbackVoice ?: primaryVoice
            } else {
                primaryVoice
            }
            if (tts.voice?.name != voiceForNow.name) {
                tts.setVoice(voiceForNow)
            }
        }
        val params = Bundle().apply {
            putInt(
                TextToSpeech.Engine.KEY_PARAM_STREAM,
                if (useCommunicationChannel) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
            )
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            if (!useCommunicationChannel && ttsAudioSessionId != AudioManager.ERROR) {
                putInt(TextToSpeech.Engine.KEY_PARAM_SESSION_ID, ttsAudioSessionId)
            }
        }
        val res = tts.speak(cleanText, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (res != TextToSpeech.SUCCESS) {
            synchronized(lock) {
                if (activeUtteranceId == utteranceId) activeOnComplete = null
            }
            finishUtteranceIfCurrent(utteranceId, error = null)
            return false
        }
        return true
    }

    private fun stopActiveWavPlaybackOnly() {
        wavPlaybackGeneration.incrementAndGet()
        synchronized(lock) {
            try {
                activeAudioTrack?.pause()
                activeAudioTrack?.flush()
                activeAudioTrack?.stop()
            } catch (_: Exception) {
            }
            activeAudioTrack = null
        }
    }

    /**
     * Lee el WAV del disco y recorta automáticamente el silencio muerto inicial (~150-220 ms
     * que suele insertar Google/Samsung TTS) y final, ahorrando ~200 ms en cada respuesta.
     */
    private fun loadAndTrimWav(wavFile: File): CachedPcmAudio? {
        return try {
            val header = parseWavHeader(wavFile) ?: return null
            if (header.bitsPerSample != 16 || header.dataSize <= 0) return null

            val rawBytes = ByteArray(header.dataSize)
            RandomAccessFile(wavFile, "r").use { raf ->
                raf.seek(header.dataOffset.toLong())
                raf.readFully(rawBytes)
            }

            val trimmed = trimSilencePcm16(
                rawBytes = rawBytes,
                sampleRate = header.sampleRate,
                channelCount = header.channelCount
            )
            CachedPcmAudio(
                sampleRate = header.sampleRate,
                channelCount = header.channelCount,
                trimmedPcmBytes = trimmed
            )
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo leer/recortar WAV ${wavFile.name}.", e)
            null
        }
    }

    private fun trimSilencePcm16(
        rawBytes: ByteArray,
        sampleRate: Int,
        channelCount: Int
    ): ByteArray {
        val bytesPerFrame = channelCount * 2
        val totalFrames = rawBytes.size / bytesPerFrame
        if (totalFrames <= 0) return rawBytes

        var firstAudibleFrame = -1
        var lastAudibleFrame = -1

        for (frame in 0 until totalFrames) {
            val frameOffset = frame * bytesPerFrame
            var framePeak = 0
            for (ch in 0 until channelCount) {
                val idx = frameOffset + (ch * 2)
                val low = rawBytes[idx].toInt() and 0xFF
                val high = rawBytes[idx + 1].toInt()
                val sampleAbs = kotlin.math.abs(((high shl 8) or low).toShort().toInt())
                if (sampleAbs > framePeak) framePeak = sampleAbs
            }
            if (framePeak >= SILENCE_TRIM_THRESHOLD) {
                if (firstAudibleFrame == -1) firstAudibleFrame = frame
                lastAudibleFrame = frame
            }
        }

        if (firstAudibleFrame == -1 || lastAudibleFrame < firstAudibleFrame) {
            return rawBytes
        }

        val leadingMarginFrames = (sampleRate * SILENCE_LEADING_MARGIN_MS) / 1000
        val trailingMarginFrames = (sampleRate * SILENCE_TRAILING_MARGIN_MS) / 1000
        val startFrame = (firstAudibleFrame - leadingMarginFrames).coerceAtLeast(0)
        val endFrame = (lastAudibleFrame + trailingMarginFrames).coerceAtMost(totalFrames - 1)
        val startByte = startFrame * bytesPerFrame
        val endByteExclusive = (endFrame + 1) * bytesPerFrame
        return rawBytes.copyOfRange(startByte, endByteExclusive)
    }

    private fun parseWavHeader(file: File): WavHeader? {
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < 44L) return null
            val riff = ByteArray(12)
            raf.readFully(riff)
            if (String(riff, 0, 4) != "RIFF" || String(riff, 8, 4) != "WAVE") return null

            var sampleRate = 22050
            var channelCount = 1
            var bitsPerSample = 16
            var foundFmt = false

            val chunkHeader = ByteArray(8)
            while (raf.filePointer + 8 <= raf.length()) {
                raf.readFully(chunkHeader)
                val chunkId = String(chunkHeader, 0, 4)
                val chunkSize = ByteBuffer.wrap(chunkHeader, 4, 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .int
                if (chunkSize < 0) return null

                when (chunkId) {
                    "fmt " -> {
                        if (chunkSize < 16) return null
                        val fmt = ByteArray(chunkSize)
                        raf.readFully(fmt)
                        val bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                        bb.short // audioFormat
                        channelCount = bb.short.toInt()
                        sampleRate = bb.int
                        bb.int // byteRate
                        bb.short // blockAlign
                        bitsPerSample = bb.short.toInt()
                        foundFmt = true
                    }

                    "data" -> {
                        if (!foundFmt) return null
                        val dataOffset = raf.filePointer.toInt()
                        val safeDataSize = minOf(
                            chunkSize.toLong(),
                            raf.length() - raf.filePointer
                        ).toInt()
                        return WavHeader(
                            sampleRate = sampleRate,
                            channelCount = channelCount,
                            bitsPerSample = bitsPerSample,
                            dataOffset = dataOffset,
                            dataSize = safeDataSize
                        )
                    }

                    else -> {
                        val paddedSize = chunkSize + (chunkSize and 1)
                        raf.seek(raf.filePointer + paddedSize)
                    }
                }
            }
            return null
        }
    }

    /**
     * Aplica ganancia limpia por software ([SOFTWARE_WAV_GAIN]) con soft-clipping, fade-in de 40 ms
     * y fade-out de 25 ms sobre todo el buffer PCM16 en memoria, y pre-calcula los bloques RMS (~33 ms)
     * para animar las ondas en sincronía exacta con `AudioTrack.playbackHeadPosition`.
     */
    /**
     * Normalización lineal por pico real (0% distorsión armónica, sin saturación no lineal `tanh`
     * que volvía metálica/robótica la voz) + cálculo de envolvente RMS para sincronizar las ondas.
     */
    private fun processFullPcm16AndComputeEnvelope(
        bytes: ByteArray,
        sampleRate: Int,
        channelCount: Int,
        fadeInSamples: Int,
        fadeOutSamples: Int,
        gain: Float
    ): FloatArray {
        val totalSamples = bytes.size / 2
        if (totalSamples <= 0) return FloatArray(0)

        // Pasada 1 ultrarrápida: medimos pico absoluto para evitar clipping digital manteniendo
        // el timbre humano 100% limpio y lineal.
        var maxPeak = 1
        var scanIdx = 0
        while (scanIdx < bytes.size - 1) {
            val low = bytes[scanIdx].toInt() and 0xFF
            val high = bytes[scanIdx + 1].toInt()
            val sampleVal = ((high shl 8) or low).toShort().toInt()
            val absVal = abs(sampleVal)
            if (absVal > maxPeak) maxPeak = absVal
            scanIdx += 2
        }
        val safeLinearGain = minOf(gain, 31400f / maxPeak.toFloat())

        val samplesPerBucket = ((sampleRate * channelCount * ENVELOPE_TICK_MS) / 1000L)
            .toInt()
            .coerceAtLeast(1)
        val bucketCount = ((totalSamples + samplesPerBucket - 1) / samplesPerBucket).coerceAtLeast(1)
        val envelope = FloatArray(bucketCount)

        var bucketIdx = 0
        var samplesInBucket = 0
        var bucketSumSquares = 0.0

        var byteIdx = 0
        for (sampleIdx in 0 until totalSamples) {
            val low = bytes[byteIdx].toInt() and 0xFF
            val high = bytes[byteIdx + 1].toInt()
            val rawSample = ((high shl 8) or low).toShort().toFloat()

            var env = 1f
            if (sampleIdx < fadeInSamples) {
                env = sampleIdx.toFloat() / fadeInSamples.toFloat()
            } else {
                val samplesFromEnd = totalSamples - sampleIdx
                if (samplesFromEnd < fadeOutSamples) {
                    env = (samplesFromEnd.coerceAtLeast(0)).toFloat() / fadeOutSamples.toFloat()
                }
            }

            val outSample = (rawSample * safeLinearGain * env)
                .toInt()
                .coerceIn(-32767, 32767)

            bytes[byteIdx] = (outSample and 0xFF).toByte()
            bytes[byteIdx + 1] = ((outSample shr 8) and 0xFF).toByte()
            byteIdx += 2

            val norm = outSample / 32768.0
            bucketSumSquares += norm * norm
            samplesInBucket++
            if (samplesInBucket >= samplesPerBucket && bucketIdx < bucketCount) {
                envelope[bucketIdx] = sqrt(bucketSumSquares / samplesInBucket).toFloat()
                bucketIdx++
                samplesInBucket = 0
                bucketSumSquares = 0.0
            }
        }
        if (samplesInBucket > 0 && bucketIdx < bucketCount) {
            envelope[bucketIdx] = sqrt(bucketSumSquares / samplesInBucket).toFloat()
        }
        return envelope
    }

    fun stop() {
        stopActiveWavPlaybackOnly()
        synchronized(lock) {
            activeUtteranceId = null
            activeOnComplete = null
        }
        utteranceActive = false
        audioOnsetConfirmed = false
        textToSpeech?.stop()
        stopAudioTracking()
        abandonDuckingFocus()
        _state.update { it.copy(isSpeaking = false, speechAmplitude = 0f) }
    }

    fun release() {
        isReleased = true
        stopActiveWavPlaybackOnly()
        synchronized(lock) {
            activeUtteranceId = null
            activeOnComplete = null
            precacheQueue.clear()
        }
        utteranceActive = false
        audioOnsetConfirmed = false
        textToSpeech?.stop()
        textToSpeech?.shutdown()
        textToSpeech = null
        stopAudioTracking()
        try {
            loudnessEnhancer?.enabled = false
            loudnessEnhancer?.release()
        } catch (_: Exception) {
        }
        loudnessEnhancer = null
        abandonDuckingFocus()
        ownedDuckingController?.release()
        wavPlaybackExecutor.shutdownNow()
        _state.update { it.copy(isReady = false, isSpeaking = false, speechAmplitude = 0f) }
    }

    private fun startSpeechVisualizer() {
        stopVisualizerOnly()

        val hasRecordPermission = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasRecordPermission || ttsAudioSessionId == AudioManager.ERROR) {
            return
        }

        try {
            val captureRange = Visualizer.getCaptureSizeRange()
            val captureSize = captureRange.firstOrNull()?.coerceAtLeast(128) ?: return
            val captureRate = (Visualizer.getMaxCaptureRate() / 2).coerceAtLeast(10000)

            val instance = Visualizer(ttsAudioSessionId).apply {
                this.captureSize = captureSize
                setDataCaptureListener(
                    object : Visualizer.OnDataCaptureListener {
                        override fun onWaveFormDataCapture(
                            visualizer: Visualizer?,
                            waveform: ByteArray?,
                            samplingRate: Int
                        ) {
                            if (waveform == null || waveform.isEmpty() || !utteranceActive) {
                                return
                            }
                            var sumSquares = 0.0
                            for (b in waveform) {
                                val centered = (b.toInt() and 0xFF) - 128
                                sumSquares += (centered * centered).toDouble()
                            }
                            val rms = sqrt(sumSquares / waveform.size).toFloat() / 128f
                            if (rms > 0.01f) {
                                visualizerHasRealSignal = true
                                if (!audioOnsetConfirmed) {
                                    audioOnsetConfirmed = true
                                    mainHandler.removeCallbacks(onsetSafetyNetRunnable)
                                }
                            }
                            if (visualizerHasRealSignal) {
                                val boosted = (rms * 4.5f).coerceIn(0f, 1f)
                                _state.update { current ->
                                    if (utteranceActive) {
                                        val smoothed =
                                            (current.speechAmplitude * 0.35f) + (boosted * 0.65f)
                                        current.copy(isSpeaking = true, speechAmplitude = smoothed)
                                    } else {
                                        current
                                    }
                                }
                            }
                        }

                        override fun onFftDataCapture(
                            visualizer: Visualizer?,
                            fft: ByteArray?,
                            samplingRate: Int
                        ) = Unit
                    },
                    captureRate,
                    true,
                    false
                )
                enabled = true
            }
            visualizer = instance
        } catch (e: Exception) {
            Log.w(TAG, "Visualizer no disponible en sesión TTS; usando sincronización por palabras.", e)
            stopVisualizerOnly()
        }
    }

    private fun startFallbackEnvelopeLoop() {
        mainHandler.removeCallbacks(fallbackEnvelopeRunnable)
        mainHandler.post(fallbackEnvelopeRunnable)
    }

    private fun stopAudioTracking() {
        mainHandler.removeCallbacks(onsetSafetyNetRunnable)
        mainHandler.removeCallbacks(fallbackEnvelopeRunnable)
        mainHandler.post { stopVisualizerOnly() }
        visualizerHasRealSignal = false
        hasReceivedRangeStart = false
        targetWordAmplitude = 0f
        currentFallbackAmplitude = 0f
    }

    private fun stopVisualizerOnly() {
        try {
            visualizer?.enabled = false
            visualizer?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error liberando Visualizer.", e)
        } finally {
            visualizer = null
        }
    }

    private fun finishUtteranceIfCurrent(utteranceId: String?, error: String?) {
        var completionCallback: (() -> Unit)? = null
        var spokenPhrase = ""
        var usedComm = false
        val shouldAbandon = synchronized(lock) {
            if (utteranceId == null || utteranceId == activeUtteranceId) {
                activeUtteranceId = null
                completionCallback = activeOnComplete
                activeOnComplete = null
                spokenPhrase = currentSpokenText
                usedComm = activeUsedCommChannel
                true
            } else {
                false
            }
        }
        if (shouldAbandon) {
            utteranceActive = false
            audioOnsetConfirmed = false
            stopAudioTracking()
            duckingController.onUtteranceFinished(
                wasWakeGreeting = (spokenPhrase == WAKE_GREETING_PHRASE),
                usedCommunicationChannel = usedComm
            )
            _state.update {
                it.copy(
                    isSpeaking = false,
                    speechAmplitude = 0f,
                    errorMessage = error
                )
            }
            completionCallback?.let { callback ->
                mainHandler.post(callback)
            }
        }
    }

    private fun requestDuckingFocus(): Boolean {
        return duckingController.prepareForMediaChannelSpeech()
    }

    private fun abandonDuckingFocus() {
        duckingController.onUtteranceFinished(
            wasWakeGreeting = false,
            usedCommunicationChannel = false
        )
    }

    private fun shouldInjectBluetoothWakePreRoll(): Boolean {
        val manager = audioManager ?: return false
        if (manager.isMusicActive) return false
        val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { device ->
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
        }
    }

    private fun isPackageInstalled(packageName: String): Boolean {
        return try {
            appContext.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val TAG = "MotoPilot.AudioHelper"
        private const val ENGINE_PARK_DELAY_MS = 20_000L
        private const val GOOGLE_TTS_PACKAGE = "com.google.android.tts"
        private const val LEGACY_TTS_CACHE_DIR_NAME = "motopilot_tts_cache"
        private const val TTS_CACHE_DIR_NAME = "motopilot_tts_cache_v2"
        private const val PREFS_NAME = "motopilot_prefs"
        private const val PREF_SELECTED_VOICE_ID = "selected_tts_voice_id"
        private const val PREF_LAST_CACHE_PREFIX = "last_cache_voice_prefix"
        private const val WARMUP_UTTERANCE_ID = "warmup_silent"
        private const val PRECACHE_PREFIX = "precache_"

        private const val ENVELOPE_TICK_MS = 33L
        private const val ONSET_SAFETY_NET_MS = 1_500L
        private const val BT_A2DP_WAKE_PREROLL_MS = 350
        private const val WAV_SILENT_TAIL_MS = 100
        private const val WAV_SILENT_TAIL_SCO_MS = 20
        private const val WAV_FADE_IN_MS = 15
        private const val WAV_FADE_OUT_MS = 20
        private const val SILENCE_TRIM_THRESHOLD = 220
        private const val SILENCE_LEADING_MARGIN_MS = 12
        private const val SILENCE_TRAILING_MARGIN_MS = 20
        private const val SOFTWARE_WAV_GAIN = 1.28f
        private const val SOFTWARE_SCO_GAIN = 1.16f
        private const val TTS_GAIN_MILLIBELS = 250
        private const val TTS_SPEECH_RATE = 1.06f
        private const val TTS_PITCH = 0.98f

        const val WAKE_GREETING_PHRASE = "¡Ey!"
        const val RETRY_PROMPT_PHRASE = "¿Me repetís?"

        private val FREQUENT_COPILOT_PHRASES = listOf(
            WAKE_GREETING_PHRASE,
            RETRY_PROMPT_PHRASE,
            "Activando música.",
            "Reproduciendo música.",
            "Reproduciendo en YouTube Music.",
            "Reproduciendo en Spotify.",
            "Reproduciendo en Samsung Music.",
            "La música ya está reproduciéndose.",
            "En pausa.",
            "Música en pausa.",
            "Siguiente.",
            "Anterior.",
            "Te escucho.",
            "Pausado.",
            "Reproduciendo.",
            "No te entendí.",
            "Iniciando navegación.",
            "Desbloqueá el teléfono para iniciar la navegación.",
            "No tenés una dirección guardada.",
            "No se pudo abrir Google Maps.",
            // Búsqueda con opciones: la respuesta a la orden tiene que salir al instante, sin
            // esperar a que arranque el motor de voz (si tarda, parece que no escuchó).
            "Buscando farmacias.",
            "Buscando estaciones de servicio.",
            "Buscando cafés.",
            "Buscando restaurantes.",
            "Buscando cajeros.",
            "Abriendo mapas.",
            "Cancelado.",
            "No pude buscar.",
            "No te escuché. ¿Cuál elegís? Decí uno, dos o tres.",
            "No te entendí. ¿Cuál elegís? Decí uno, dos o tres.",
            "No pude entenderte. Cancelo la búsqueda."
        )

        const val DEFAULT_SAMPLE_PHRASE =
            "Hola, soy Vectra. Probando mi nueva voz natural con reducción suave de música."
    }
}
