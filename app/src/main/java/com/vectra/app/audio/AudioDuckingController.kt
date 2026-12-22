package com.vectra.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Cómo vuelve la música al terminar un turno de voz. */
enum class MusicReturn {
    /** Reanuda tal como estaba. */
    RESUME,

    /** Reanuda con un crescendo corto (cambio de tema), para que el pase no sea brusco. */
    RESUME_FADE_IN,

    /** Queda en pausa (el usuario pidió "pausa"). */
    KEEP_PAUSED
}

/**
 * Pausa la música durante un turno de voz y la devuelve al terminar, como los asistentes de los
 * auriculares Bluetooth.
 *
 * Por qué pausar en lugar de bajar el volumen: con el intercomunicador, Android corta la música en
 * estéreo (A2DP) mientras el micrófono del casco está abierto, así que bajarla solo agregaba cortes
 * y rampas de volumen. Además, tocar el volumen de música con Bluetooth cambia también el volumen
 * propio del intercomunicador (volumen absoluto AVRCP), que después no siempre vuelve a su valor.
 *
 * Cómo: pide foco de audio transitorio ([AudioManager.AUDIOFOCUS_GAIN_TRANSIENT]). YouTube Music,
 * Spotify y similares se pausan solos y se reanudan solos al liberarlo. Nunca toca el volumen.
 * Si el reproductor no se reanuda, se lo pide con la tecla multimedia "play".
 */
class AudioDuckingController(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var hasFocus: Boolean = false
    private val _interacting = MutableStateFlow(false)
    /** Hay un turno de voz en curso, para mostrarlo en pantalla. */
    val interacting: StateFlow<Boolean> = _interacting.asStateFlow()

    private var interactionSessionActive: Boolean = false
        set(value) {
            field = value
            _interacting.value = value
        }
    private var musicWasActiveAtStart: Boolean = false
    private var isReleased: Boolean = false
    private var hasFadeFocus: Boolean = false
    private var fadeStartedAtMs: Long = 0L

    private val focusRequest: AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener({ focusChange ->
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                    // Otra app tomó el audio (una llamada, el usuario poniendo música): soltamos
                    // el turno sin reanudar nada por nuestra cuenta.
                    synchronized(lock) {
                        hasFocus = false
                        musicWasActiveAtStart = false
                    }
                }
            }, mainHandler)
            .build()

    /**
     * Foco "puede atenuar": Android baja al reproductor y, al liberarlo, lo sube con una rampa
     * suave propia del sistema. Es la forma de hacer un crescendo sin tocar el volumen.
     */
    private val fadeFocusRequest: AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener({ focusChange ->
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                    synchronized(lock) { hasFadeFocus = false }
                }
            }, mainHandler)
            .build()

    // Espera a que el reproductor arranque (atenuado) y recién ahí suelta el foco, para que
    // Android haga la rampa de subida.
    private val fadeInReleaseRunnable = object : Runnable {
        override fun run() {
            synchronized(lock) {
                if (!hasFadeFocus) return
                val elapsed = SystemClock.uptimeMillis() - fadeStartedAtMs
                val playing = audioManager?.isMusicActive == true
                if (playing || elapsed >= FADE_IN_MAX_WAIT_MS) {
                    mainHandler.postDelayed({
                        synchronized(lock) { abandonFadeFocusLocked() }
                    }, if (playing) FADE_IN_HOLD_MS else 0L)
                } else {
                    mainHandler.postDelayed(this, FADE_IN_POLL_MS)
                }
            }
        }
    }

    private val safetyWatchdogRunnable = Runnable {
        Log.w(TAG, "Watchdog: el turno de voz no terminó; devolviendo la música.")
        endInteraction(MusicReturn.RESUME)
    }

    private val resumeFallbackRunnable = Runnable {
        synchronized(lock) {
            if (isReleased || interactionSessionActive) return@Runnable
        }
        val manager = audioManager ?: return@Runnable
        if (!manager.isMusicActive) {
            Log.i(TAG, "El reproductor no se reanudó solo; enviando tecla play.")
            val now = SystemClock.uptimeMillis()
            manager.dispatchMediaKeyEvent(
                KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0)
            )
            manager.dispatchMediaKeyEvent(
                KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY, 0)
            )
        }
    }

    /** Hay un turno de voz en curso. */
    fun isInteractionActive(): Boolean = synchronized(lock) { interactionSessionActive }

    /** Inicia (o extiende) un turno de voz: la música se pausa en el acto. */
    fun beginInteraction() {
        synchronized(lock) {
            if (isReleased) return
            mainHandler.removeCallbacks(resumeFallbackRunnable)
            mainHandler.removeCallbacks(fadeInReleaseRunnable)
            abandonFadeFocusLocked()
            if (!interactionSessionActive) {
                interactionSessionActive = true
                musicWasActiveAtStart = audioManager?.isMusicActive == true
            }
            requestFocusLocked()
            armSafetyWatchdog()
        }
    }

    /**
     * Llamado antes de que Vectra hable por el canal de música (sin casco). Devuelve si se
     * obtuvo el foco de audio.
     */
    fun prepareForMediaChannelSpeech(): Boolean {
        synchronized(lock) {
            if (isReleased) return false
            if (interactionSessionActive) armSafetyWatchdog()
            return requestFocusLocked()
        }
    }

    /**
     * Llamado al terminar una frase o sonido de [AudioHelper]. Si no hay turno de voz en curso
     * (por ejemplo, la prueba de voz de Configuración), libera el foco.
     */
    @Suppress("UNUSED_PARAMETER")
    fun onUtteranceFinished(wasWakeGreeting: Boolean, usedCommunicationChannel: Boolean) {
        synchronized(lock) {
            if (isReleased) return
            if (!interactionSessionActive) {
                abandonFocusLocked()
            }
        }
    }

    /**
     * Termina el turno y libera el foco: el reproductor se reanuda solo.
     * Con [MusicReturn.KEEP_PAUSED] no se fuerza la reanudación; con
     * [MusicReturn.RESUME_FADE_IN] arranca atenuado y sube en rampa.
     */
    fun endInteraction(musicReturn: MusicReturn = MusicReturn.RESUME) {
        synchronized(lock) {
            mainHandler.removeCallbacks(safetyWatchdogRunnable)
            val resumeMusic = musicReturn != MusicReturn.KEEP_PAUSED
            val shouldCheckResume = resumeMusic && musicWasActiveAtStart && !isReleased
            val fadeIn = musicReturn == MusicReturn.RESUME_FADE_IN && hasFocus && !isReleased
            interactionSessionActive = false
            musicWasActiveAtStart = false
            abandonFocusLocked()
            if (fadeIn) startFadeInLocked()
            mainHandler.removeCallbacks(resumeFallbackRunnable)
            if (shouldCheckResume) {
                mainHandler.postDelayed(resumeFallbackRunnable, RESUME_CHECK_DELAY_MS)
            }
        }
    }

    fun release() {
        synchronized(lock) {
            isReleased = true
            mainHandler.removeCallbacksAndMessages(null)
            interactionSessionActive = false
            abandonFocusLocked()
            abandonFadeFocusLocked()
        }
    }

    /**
     * Se pide justo después de soltar la pausa: el reproductor recibe la orden de reanudar, pero
     * cuando su audio arranca ya está atenuado, y sube al soltar este foco.
     */
    private fun startFadeInLocked() {
        val manager = audioManager ?: return
        val res = try {
            manager.requestAudioFocus(fadeFocusRequest)
        } catch (_: Exception) {
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
        hasFadeFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        Log.d(TAG, "Crescendo de música: atenuación pedida (granted=$hasFadeFocus)")
        if (hasFadeFocus) {
            fadeStartedAtMs = SystemClock.uptimeMillis()
            mainHandler.removeCallbacks(fadeInReleaseRunnable)
            mainHandler.postDelayed(fadeInReleaseRunnable, FADE_IN_POLL_MS)
        }
    }

    private fun abandonFadeFocusLocked() {
        if (!hasFadeFocus) return
        try {
            audioManager?.abandonAudioFocusRequest(fadeFocusRequest)
        } catch (_: Exception) {
        }
        hasFadeFocus = false
        Log.d(TAG, "Crescendo de música: atenuación liberada; Android sube el volumen en rampa.")
    }

    private fun requestFocusLocked(): Boolean {
        if (hasFocus) return true
        val manager = audioManager ?: return true
        val res = try {
            manager.requestAudioFocus(focusRequest)
        } catch (_: Exception) {
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
        hasFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        Log.d(TAG, "Foco de audio transitorio (música en pausa): granted=$hasFocus")
        return hasFocus
    }

    private fun abandonFocusLocked() {
        if (!hasFocus) return
        try {
            audioManager?.abandonAudioFocusRequest(focusRequest)
        } catch (_: Exception) {
        }
        hasFocus = false
        Log.d(TAG, "Foco de audio liberado; el reproductor puede reanudar.")
    }

    private fun armSafetyWatchdog() {
        mainHandler.removeCallbacks(safetyWatchdogRunnable)
        mainHandler.postDelayed(safetyWatchdogRunnable, SAFETY_WATCHDOG_MS)
    }

    companion object {
        private const val TAG = "Vectra.DuckCtrl"
        private const val SAFETY_WATCHDOG_MS = 20_000L
        private const val RESUME_CHECK_DELAY_MS = 1_200L
        private const val FADE_IN_POLL_MS = 40L
        private const val FADE_IN_HOLD_MS = 250L
        private const val FADE_IN_MAX_WAIT_MS = 2_500L
    }
}
