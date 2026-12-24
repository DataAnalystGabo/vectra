package com.vectra.app.media

import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.KeyEvent
import com.vectra.app.MainActivity
import com.vectra.app.service.WhatsAppListenerService
import com.vectra.app.util.PermissionUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Botón propio del reproductor (aleatorio, repetir, me gusta...), tal como lo publica la app. */
data class PlayerExtra(val actionId: String, val label: String)

/** El botón de "Me gusta" (o el de quitarlo) entre los de la app; nunca el de "No me gusta". */
fun List<PlayerExtra>.likeAction(): PlayerExtra? = firstOrNull {
    val label = it.label.trim().lowercase()
    label == "like" || label == "unlike" ||
        "me gusta" in label && !label.startsWith("no me gusta") && !label.startsWith("quitar no me gusta")
}

/** Lo que está sonando en la app de música, para dibujarlo con el diseño de Vectra. */
data class NowPlaying(
    val packageName: String,
    val appName: String,
    val title: String,
    val artist: String,
    val art: Bitmap?,
    val durationMs: Long,
    val positionMs: Long,
    /** Momento (SystemClock.elapsedRealtime) en que [positionMs] era cierta. */
    val positionAtMs: Long,
    val speed: Float,
    val isPlaying: Boolean,
    val canSeek: Boolean,
    val liked: Boolean,
    val extras: List<PlayerExtra>,
    val album: String = "",
    val year: String = "",
    /** La app deja marcar "Me gusta" desde afuera. */
    val canLike: Boolean = false
) {
    fun positionNow(): Long {
        if (!isPlaying) return positionMs
        val moved = ((SystemClock.elapsedRealtime() - positionAtMs) * speed).toLong()
        val now = positionMs + moved
        return if (durationMs > 0) now.coerceIn(0L, durationMs) else now.coerceAtLeast(0L)
    }
}

sealed interface MusicActionResult {
    val spokenFeedback: String

    data class Success(
        val appName: String?,
        override val spokenFeedback: String
    ) : MusicActionResult

    data class AlreadyInState(
        val appName: String?,
        override val spokenFeedback: String
    ) : MusicActionResult

    data class FallbackDispatched(
        override val spokenFeedback: String
    ) : MusicActionResult

    data class Failure(
        val reason: String,
        override val spokenFeedback: String
    ) : MusicActionResult
}

/**
 * Controlador multimedia desacoplado de la UI con cascada en 4 niveles pensada para
 * retomar el último tema en bandeja **sin tapar Vectra**:
 *
 * 1. Nivel 1: [MediaSessionManager.getActiveSessions] -> `transportControls.play()` directo.
 * 2. Nivel 2: Broadcast explícito `ACTION_MEDIA_BUTTON` al `MediaButtonReceiver` de YouTube Music /
 *    Spotify (100% en segundo plano, retoma el último tema en bandeja).
 * 3. Nivel 3: Conexión en segundo plano vía [MediaBrowser] al `MediaBrowserService` de la app
 *    para ejecutar `transportControls.play()` sin abrir UI.
 * 4. Nivel 4 (último recurso): si a los 15 segundos la app no despertó, la abre, dispara `play()`
 *    apenas registra su MediaSession y trae Vectra de vuelta al frente. Si ya despertó y solo
 *    falta que suene, se la espera sin abrirla.
 *
 * Con la app cerrada (por ejemplo, recién encendido el teléfono), los niveles 2 y 3 alcanzan, pero
 * tarda varios segundos en despertar: abrirla antes solo tapa la pantalla y la demora más.
 */
class MusicControllerHelper(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mediaSessionManager = appContext.getSystemService(MediaSessionManager::class.java)
    private val listenerComponent = ComponentName(appContext, WhatsAppListenerService::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Leer el tema trae la tapa desde la otra app: 20 a 50 ms cada vez, y al cambiar
     * de tema llegan varios avisos seguidos. En el hilo principal trababa las animaciones.
     */
    private val readerThread = android.os.HandlerThread("vectra-music").apply { start() }
    private val reader = Handler(readerThread.looper)
    private val readRunnable = Runnable { readPlayingState() }

    private var isSessionsListenerRegistered: Boolean = false
    private val observedControllers = mutableListOf<MediaController>()
    private var activeMediaBrowser: MediaBrowser? = null

    @Volatile
    private var waitingForColdStartPlay: Boolean = false

    @Volatile
    private var shouldReturnVectraToFront: Boolean = false

    private val _isMusicPlaying = MutableStateFlow(false)
    val isMusicPlaying: StateFlow<Boolean> = _isMusicPlaying.asStateFlow()

    private val _nowPlaying = MutableStateFlow<NowPlaying?>(null)
    val nowPlaying: StateFlow<NowPlaying?> = _nowPlaying.asStateFlow()

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            updatePlayingState()
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val stateCode = state?.state
            if (waitingForColdStartPlay &&
                (stateCode == PlaybackState.STATE_PLAYING || stateCode == PlaybackState.STATE_BUFFERING)
            ) {
                Log.i(TAG, "Reproducción confirmada tras arranque en frío.")
                val returnToFront = shouldReturnVectraToFront
                cancelPendingColdStart()
                if (returnToFront) {
                    bringVectraToFront()
                }
            }
            updatePlayingState()
        }

        override fun onSessionDestroyed() {
            refreshSessionMonitoring()
        }
    }

    private val activeSessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            val list = controllers.orEmpty()
            attachControllerCallbacks(list)
            if (waitingForColdStartPlay) {
                val musicCtrl = list.maxByOrNull { scoreController(it) }
                if (musicCtrl != null) {
                    val state = musicCtrl.playbackState?.state
                    if (state != PlaybackState.STATE_PLAYING && state != PlaybackState.STATE_BUFFERING) {
                        Log.i(TAG, "Nueva MediaSession detectada (${musicCtrl.packageName}); enviando play().")
                        musicCtrl.transportControls.play()
                    }
                }
            }
            updatePlayingState()
        }

    private val delayedPlaybackCheckRunnable = Runnable {
        updatePlayingState()
    }

    private val level3MediaBrowserRunnable = Runnable {
        if (!waitingForColdStartPlay) return@Runnable
        if (hasPlayingExternalMediaSession()) {
            cancelPendingColdStart()
            updatePlayingState()
            return@Runnable
        }
        val targetPackage = findFirstInstalledMusicPackage()
        if (targetPackage != null) {
            tryBackgroundMediaBrowserPlay(targetPackage)
        }
    }

    private val level4ForegroundFallbackRunnable = Runnable {
        if (!waitingForColdStartPlay) return@Runnable
        if (hasPlayingExternalMediaSession()) {
            cancelPendingColdStart()
            updatePlayingState()
            return@Runnable
        }
        val awake = findPreferredController()
        if (awake != null) {
            // Ya despertó: recién encendido el teléfono puede demorar en sonar, y abrirla solo taparía a Vectra.
            Log.i(TAG, "${awake.packageName} ya está despierta; se la espera sin abrirla.")
            awake.transportControls.play()
            mainHandler.postDelayed(giveUpRunnable, GIVE_UP_AWAKE_DELAY_MS)
            return@Runnable
        }
        launchInstalledMusicAppAndReturnToFront()
    }

    private val coldStartPlayRetryRunnable = Runnable {
        if (!waitingForColdStartPlay) return@Runnable
        if (hasPlayingExternalMediaSession()) {
            val returnToFront = shouldReturnVectraToFront
            cancelPendingColdStart()
            if (returnToFront) bringVectraToFront()
            updatePlayingState()
            return@Runnable
        }
        val controller = findPreferredController()
        if (controller != null) {
            Log.i(TAG, "Reintento: transportControls.play() enviado a ${controller.packageName}.")
            controller.transportControls.play()
        } else {
            findFirstInstalledMusicPackage()?.let { sendExplicitMediaButtonPlay(it) }
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
        }
    }

    private val finalReturnToFrontRunnable = Runnable {
        // Vectra vuelve aunque todavía no suene; el pedido sigue en pie hasta que la app despierte.
        if (shouldReturnVectraToFront) {
            shouldReturnVectraToFront = false
            bringVectraToFront()
        }
        mainHandler.postDelayed(giveUpRunnable, GIVE_UP_DELAY_MS)
        updatePlayingState()
    }

    private val giveUpRunnable = Runnable {
        if (waitingForColdStartPlay) Log.w(TAG, "La app de música no arrancó.")
        cancelPendingColdStart()
        updatePlayingState()
    }

    init {
        refreshSessionMonitoring()
    }

    fun refreshSessionMonitoring() {
        runOnMainThread {
            val manager = mediaSessionManager
            if (manager != null && PermissionUtils.hasNotificationListenerAccess(appContext)) {
                if (!isSessionsListenerRegistered) {
                    try {
                        manager.addOnActiveSessionsChangedListener(
                            activeSessionsChangedListener,
                            listenerComponent,
                            mainHandler
                        )
                        isSessionsListenerRegistered = true
                    } catch (e: SecurityException) {
                        Log.w(TAG, "No se pudo registrar OnActiveSessionsChangedListener.", e)
                    } catch (e: Exception) {
                        Log.w(TAG, "Error registrando OnActiveSessionsChangedListener.", e)
                    }
                }
                val currentControllers = queryActiveSessionsSafely()
                attachControllerCallbacks(currentControllers)
            } else {
                detachControllerCallbacks()
            }
            updatePlayingState()
        }
    }

    fun release() {
        runOnMainThread {
            cancelPendingColdStart()
            mainHandler.removeCallbacks(delayedPlaybackCheckRunnable)
            if (isSessionsListenerRegistered) {
                try {
                    mediaSessionManager?.removeOnActiveSessionsChangedListener(
                        activeSessionsChangedListener
                    )
                } catch (_: Exception) {
                }
                isSessionsListenerRegistered = false
            }
            detachControllerCallbacks()
            readerThread.quitSafely()
        }
    }

    fun getPreferredActiveAppName(): String? {
        val controller = findPreferredController()
        if (controller != null) {
            return resolveAppDisplayName(controller.packageName)
        }
        val installed = findFirstInstalledMusicPackage()
        return resolveAppDisplayName(installed)
    }

    fun isMusicCurrentlyPlaying(): Boolean {
        val playing = computeIsMusicPlaying()
        _isMusicPlaying.value = playing
        return playing
    }

    fun playOrResume(): MusicActionResult {
        // Nivel 1: sesión activa en memoria (pausada o lista)
        val controller = findPreferredController()
        if (controller != null) {
            cancelPendingColdStart()
            val appName = resolveAppDisplayName(controller.packageName)
            val playbackState = controller.playbackState?.state
            if (playbackState == PlaybackState.STATE_PLAYING ||
                playbackState == PlaybackState.STATE_BUFFERING
            ) {
                _isMusicPlaying.value = true
                Log.d(TAG, "Nivel 1: $appName ya está reproduciendo.")
                return MusicActionResult.AlreadyInState(
                    appName = appName,
                    spokenFeedback = "La música ya está reproduciéndose."
                )
            }

            _isMusicPlaying.value = true
            controller.transportControls.play()
            schedulePlaybackRecheck()
            Log.i(TAG, "Nivel 1: transportControls.play() enviado a ${controller.packageName} ($appName).")
            val feedback = if (appName != null) {
                "Reproduciendo en $appName."
            } else {
                "Reproduciendo música."
            }
            return MusicActionResult.Success(appName = appName, spokenFeedback = feedback)
        }

        // Si ya hay una sesión externa reproduciendo, no duplicamos acciones
        if (hasPlayingExternalMediaSession()) {
            _isMusicPlaying.value = true
            return MusicActionResult.AlreadyInState(
                appName = null,
                spokenFeedback = "La música ya está reproduciéndose."
            )
        }

        // Nivel 2: despertar en segundo plano SIN abrir UI (MediaButtonReceiver explícito + AudioManager)
        cancelPendingColdStart()
        waitingForColdStartPlay = true
        shouldReturnVectraToFront = false
        _isMusicPlaying.value = true

        val targetPackage = findFirstInstalledMusicPackage()
        val appName = resolveAppDisplayName(targetPackage)
        var dispatched = false
        if (targetPackage != null) {
            dispatched = sendExplicitMediaButtonPlay(targetPackage)
        }
        if (dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)) {
            dispatched = true
        }

        if (!dispatched) {
            cancelPendingColdStart()
            _isMusicPlaying.value = false
            return MusicActionResult.Failure(
                reason = "No se pudo enviar evento de reproducción",
                spokenFeedback = "No pude activar la música."
            )
        }

        // Mientras la app despierta se insiste sin abrirla; el nivel 4 es el último recurso.
        mainHandler.postDelayed(level3MediaBrowserRunnable, LEVEL3_MEDIABROWSER_DELAY_MS)
        for (delay in BACKGROUND_RETRY_DELAYS_MS) mainHandler.postDelayed(coldStartPlayRetryRunnable, delay)
        mainHandler.postDelayed(level4ForegroundFallbackRunnable, LEVEL4_FALLBACK_DELAY_MS)
        schedulePlaybackRecheck()

        Log.i(TAG, "Nivel 2: despertar en segundo plano enviado a ${appName ?: "reproductor del sistema"}.")
        val feedback = if (appName != null) "Reproduciendo en $appName." else "Activando música."
        return MusicActionResult.FallbackDispatched(spokenFeedback = feedback)
    }

    fun pause(): MusicActionResult {
        cancelPendingColdStart()
        val controller = findPreferredController()
        if (controller != null) {
            val appName = resolveAppDisplayName(controller.packageName)
            controller.transportControls.pause()
            _isMusicPlaying.value = false
            schedulePlaybackRecheck()
            Log.i(TAG, "Nivel 1: transportControls.pause() enviado a ${controller.packageName}.")
            return MusicActionResult.Success(
                appName = appName,
                spokenFeedback = "Música en pausa."
            )
        }

        return if (dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)) {
            _isMusicPlaying.value = false
            schedulePlaybackRecheck()
            Log.i(TAG, "Nivel 2: KEYCODE_MEDIA_PAUSE enviado por AudioManager.")
            MusicActionResult.FallbackDispatched(spokenFeedback = "Música en pausa.")
        } else {
            MusicActionResult.Failure(
                reason = "AudioManager no disponible",
                spokenFeedback = "No pude pausar la música."
            )
        }
    }

    fun nextTrack(): MusicActionResult {
        val controller = findPreferredController()
        if (controller != null) {
            val appName = resolveAppDisplayName(controller.packageName)
            controller.transportControls.skipToNext()
            schedulePlaybackRecheck()
            Log.i(TAG, "Nivel 1: transportControls.skipToNext() enviado a ${controller.packageName}.")
            return MusicActionResult.Success(
                appName = appName,
                spokenFeedback = "Siguiente tema."
            )
        }

        return if (dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)) {
            schedulePlaybackRecheck()
            Log.i(TAG, "Nivel 2: KEYCODE_MEDIA_NEXT enviado por AudioManager.")
            MusicActionResult.FallbackDispatched(spokenFeedback = "Siguiente tema.")
        } else {
            MusicActionResult.Failure(
                reason = "AudioManager no disponible",
                spokenFeedback = "No pude cambiar de tema."
            )
        }
    }

    fun previousTrack(): MusicActionResult {
        val controller = findPreferredController()
        if (controller != null) {
            val appName = resolveAppDisplayName(controller.packageName)
            controller.transportControls.skipToPrevious()
            schedulePlaybackRecheck()
            Log.i(TAG, "Nivel 1: transportControls.skipToPrevious() enviado a ${controller.packageName}.")
            return MusicActionResult.Success(
                appName = appName,
                spokenFeedback = "Tema anterior."
            )
        }

        return if (dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)) {
            schedulePlaybackRecheck()
            Log.i(TAG, "Nivel 2: KEYCODE_MEDIA_PREVIOUS enviado por AudioManager.")
            MusicActionResult.FallbackDispatched(spokenFeedback = "Tema anterior.")
        } else {
            MusicActionResult.Failure(
                reason = "AudioManager no disponible",
                spokenFeedback = "No pude volver al tema anterior."
            )
        }
    }

    /**
     * Nivel 2: envía ACTION_MEDIA_BUTTON (KEYCODE_MEDIA_PLAY) explícitamente al
     * MediaButtonReceiver de la app de música para despertarla en segundo plano sin abrir UI.
     */
    private fun sendExplicitMediaButtonPlay(packageName: String): Boolean {
        return try {
            val queryIntent = Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(packageName)
            val receivers = appContext.packageManager.queryBroadcastReceivers(queryIntent, 0)
            val receiverInfo = receivers.firstOrNull()?.activityInfo ?: return false
            val component = ComponentName(receiverInfo.packageName, receiverInfo.name)

            val now = SystemClock.uptimeMillis()
            val downIntent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                this.component = component
                putExtra(
                    Intent.EXTRA_KEY_EVENT,
                    KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0)
                )
            }
            val upIntent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                this.component = component
                putExtra(
                    Intent.EXTRA_KEY_EVENT,
                    KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY, 0)
                )
            }
            appContext.sendBroadcast(downIntent)
            appContext.sendBroadcast(upIntent)
            Log.i(TAG, "Nivel 2: ACTION_MEDIA_BUTTON (PLAY) enviado directo a $component.")
            true
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo enviar ACTION_MEDIA_BUTTON explícito a $packageName.", e)
            false
        }
    }

    /**
     * Nivel 3: conecta un MediaBrowser al MediaBrowserService de la app de música en segundo plano
     * y llama a transportControls.play() sin abrir ninguna ventana sobre Vectra.
     */
    private fun tryBackgroundMediaBrowserPlay(packageName: String) {
        disconnectMediaBrowser()
        val serviceIntent = Intent("android.media.browse.MediaBrowserService").setPackage(packageName)
        val serviceInfo = try {
            appContext.packageManager.queryIntentServices(serviceIntent, 0)
                .firstOrNull()?.serviceInfo
        } catch (_: Exception) {
            null
        } ?: return

        val serviceComponent = ComponentName(serviceInfo.packageName, serviceInfo.name)
        Log.i(TAG, "Nivel 3: conectando MediaBrowser en segundo plano a $serviceComponent...")

        var browserRef: MediaBrowser? = null
        val callback = object : MediaBrowser.ConnectionCallback() {
            override fun onConnected() {
                val browser = browserRef ?: return
                try {
                    val controller = MediaController(appContext, browser.sessionToken)
                    Log.i(TAG, "Nivel 3: MediaBrowser conectado -> enviando play() en segundo plano.")
                    controller.transportControls.play()
                } catch (e: Exception) {
                    Log.w(TAG, "Nivel 3: error enviando play() vía MediaBrowser.", e)
                } finally {
                    mainHandler.postDelayed({ disconnectMediaBrowser() }, 1_000L)
                }
            }

            override fun onConnectionFailed() {
                Log.d(TAG, "Nivel 3: MediaBrowser rechazó conexión para $packageName (esperado si restringe terceros).")
                disconnectMediaBrowser()
            }

            override fun onConnectionSuspended() {
                disconnectMediaBrowser()
            }
        }

        try {
            val browser = MediaBrowser(appContext, serviceComponent, callback, null)
            browserRef = browser
            activeMediaBrowser = browser
            browser.connect()
        } catch (e: Exception) {
            Log.w(TAG, "Nivel 3: fallo al crear/conectar MediaBrowser.", e)
            disconnectMediaBrowser()
        }
    }

    private fun disconnectMediaBrowser() {
        try {
            activeMediaBrowser?.disconnect()
        } catch (_: Exception) {
        }
        activeMediaBrowser = null
    }

    /**
     * Nivel 4 (último recurso si no despertó en segundo plano):
     * abre brevemente la app de música para despertar su proceso, envía play() en cuanto
     * aparece su MediaSession y trae Vectra automáticamente de vuelta al frente.
     */
    private fun launchInstalledMusicAppAndReturnToFront() {
        val targetPackage = findFirstInstalledMusicPackage()
        if (targetPackage == null) {
            Log.w(TAG, "Nivel 4: no se encontró ninguna app de música instalada.")
            cancelPendingColdStart()
            updatePlayingState()
            return
        }

        val appName = resolveAppDisplayName(targetPackage) ?: targetPackage
        val launched = tryLaunchPackageMainActivity(targetPackage) ||
            tryLaunchWithPlayFromSearch(targetPackage)

        if (launched) {
            shouldReturnVectraToFront = true
            Log.i(TAG, "Nivel 4: despertando $appName para retomar cola y volver a Vectra.")
            mainHandler.postDelayed(coldStartPlayRetryRunnable, 900L)
            mainHandler.postDelayed(coldStartPlayRetryRunnable, 1_800L)
            mainHandler.postDelayed(coldStartPlayRetryRunnable, 2_700L)
            mainHandler.postDelayed(finalReturnToFrontRunnable, 3_200L)
        } else {
            Log.w(TAG, "Nivel 4: no se pudo abrir $appName.")
            cancelPendingColdStart()
            updatePlayingState()
        }
    }

    private fun bringVectraToFront() {
        try {
            val intent = Intent(appContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            appContext.startActivity(intent)
            Log.i(TAG, "Vectra devuelto al frente tras despertar reproductor.")
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo devolver Vectra al frente.", e)
        }
    }

    private fun attachControllerCallbacks(controllers: List<MediaController>) {
        detachControllerCallbacks()
        controllers.forEach { controller ->
            try {
                controller.registerCallback(controllerCallback, mainHandler)
                observedControllers.add(controller)
            } catch (e: Exception) {
                Log.w(TAG, "Error registrando callback en ${controller.packageName}.", e)
            }
        }
    }

    private fun detachControllerCallbacks() {
        observedControllers.forEach { controller ->
            try {
                controller.unregisterCallback(controllerCallback)
            } catch (_: Exception) {
            }
        }
        observedControllers.clear()
    }

    private fun schedulePlaybackRecheck() {
        mainHandler.removeCallbacks(delayedPlaybackCheckRunnable)
        mainHandler.postDelayed(delayedPlaybackCheckRunnable, PLAYBACK_RECHECK_DELAY_MS)
    }

    private fun updateNowPlaying() {
        val current = try {
            findPreferredController()?.let(::readNowPlaying)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo leer lo que está sonando.", e)
            null
        }
        // Cada lectura trae otra copia de la misma tapa: se conserva la anterior para que la pantalla
        // no crea que cambió algo.
        val shown = _nowPlaying.value?.art
        if (current?.art != null && shown != null && current.art !== shown && current.art.sameAs(shown)) {
            _nowPlaying.value = current.copy(art = shown)
            return
        }
        // Si la app de música se cerró, queda el último tema en pausa: reproducir la despierta.
        _nowPlaying.value = current ?: _nowPlaying.value?.let {
            it.copy(isPlaying = false, positionMs = it.positionNow(), extras = emptyList(), canLike = false)
        }
    }

    private fun readNowPlaying(controller: MediaController): NowPlaying? {
        val metadata = controller.metadata ?: return null
        val state = controller.playbackState
        val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: return null
        val artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: ""
        val art = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val stateCode = state?.state
        val extras = state?.customActions.orEmpty().map { PlayerExtra(it.action, it.name?.toString().orEmpty()) }
        return NowPlaying(
            packageName = controller.packageName,
            appName = resolveAppDisplayName(controller.packageName) ?: controller.packageName,
            title = title,
            artist = artist,
            art = art,
            durationMs = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L),
            positionMs = state?.position?.coerceAtLeast(0L) ?: 0L,
            positionAtMs = state?.lastPositionUpdateTime ?: SystemClock.elapsedRealtime(),
            speed = state?.playbackSpeed?.takeIf { it > 0f } ?: 1f,
            isPlaying = stateCode == PlaybackState.STATE_PLAYING || stateCode == PlaybackState.STATE_BUFFERING,
            canSeek = ((state?.actions ?: 0L) and PlaybackState.ACTION_SEEK_TO) != 0L,
            liked = metadata.getRating(MediaMetadata.METADATA_KEY_USER_RATING)?.let {
                it.isRated && it.ratingStyle == android.media.Rating.RATING_THUMB_UP_DOWN && it.isThumbUp
            } == true,
            extras = extras,
            album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty(),
            year = metadata.getLong(MediaMetadata.METADATA_KEY_YEAR).takeIf { it > 0 }?.toString().orEmpty(),
            canLike = extras.likeAction() != null || controller.acceptsThumbs()
        )
    }

    private fun MediaController.acceptsThumbs(): Boolean =
        ratingType == android.media.Rating.RATING_THUMB_UP_DOWN &&
            ((playbackState?.actions ?: 0L) and PlaybackState.ACTION_SET_RATING) != 0L

    /** Pone "Me gusta" si no lo tenía. Null si no se puede marcar; false si ya estaba. */
    fun like(): Boolean? {
        val song = findPreferredController()?.let(::readNowPlaying) ?: return null
        return when {
            song.liked -> false
            !song.canLike -> null
            else -> {
                toggleLike()
                true
            }
        }
    }

    /** Marca o quita el "Me gusta" del tema que suena. */
    fun toggleLike() {
        val controller = findPreferredController() ?: return
        val song = readNowPlaying(controller) ?: return
        val action = song.extras.likeAction()
        if (action != null) {
            runExtra(action)
        } else if (controller.acceptsThumbs()) {
            controller.transportControls.setRating(
                if (song.liked) android.media.Rating.newUnratedRating(android.media.Rating.RATING_THUMB_UP_DOWN)
                else android.media.Rating.newThumbRating(true)
            )
            schedulePlaybackRecheck()
        }
    }

    /** Pausa o reanuda desde el reproductor propio; sin sesión, despierta la app de música. */
    fun togglePlayPause() {
        val controller = findPreferredController()
        if (controller == null) {
            playOrResume()
            return
        }
        val code = controller.playbackState?.state
        if (code == PlaybackState.STATE_PLAYING || code == PlaybackState.STATE_BUFFERING) {
            controller.transportControls.pause()
        } else {
            controller.transportControls.play()
        }
        schedulePlaybackRecheck()
    }

    fun seekTo(positionMs: Long) {
        findPreferredController()?.transportControls?.seekTo(positionMs.coerceAtLeast(0L))
        schedulePlaybackRecheck()
    }

    /** Pulsa un botón propio de la app (aleatorio, repetir, me gusta). */
    fun runExtra(extra: PlayerExtra) {
        findPreferredController()?.transportControls?.sendCustomAction(extra.actionId, null)
        Log.i(TAG, "Acción del reproductor enviada: ${extra.label}")
        schedulePlaybackRecheck()
    }

    /**
     * Busca [query] en la app de música. YouTube Music ignora el pedido de "reproducir lo que
     * coincida" cuando viene de otra app (probado en el equipo), así que se abre su pantalla de
     * resultados para que el usuario elija ahí. Devuelve false si no se pudo abrir.
     */
    fun playFromSearch(query: String): Boolean {
        val target = findPreferredController()?.packageName ?: findFirstInstalledMusicPackage() ?: return false
        return try {
            val intent = if (target == YOUTUBE_MUSIC_PACKAGE) {
                Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://music.youtube.com/search?q=" + android.net.Uri.encode(query)))
            } else {
                Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).putExtra(SearchManager.QUERY, query)
            }
            appContext.startActivity(intent.setPackage(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            Log.i(TAG, "Búsqueda abierta en $target.")
            true
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo abrir la búsqueda en $target.", e)
            false
        }
    }

    /** Abre la app de música real: solo cuando el usuario lo pide a mano. */
    fun openPlayerApp(): Boolean {
        val target = findPreferredController()?.packageName ?: findFirstInstalledMusicPackage() ?: return false
        return tryLaunchPackageMainActivity(target)
    }

    /** Los avisos que llegan juntos se resuelven con una sola lectura. */
    private fun updatePlayingState() {
        reader.removeCallbacks(readRunnable)
        reader.postDelayed(readRunnable, READ_SETTLE_MS)
    }

    private fun readPlayingState() {
        updateNowPlaying()
        val playing = computeIsMusicPlaying()
        if (_isMusicPlaying.value != playing) {
            Log.d(TAG, "Estado de reproducción actualizado: isMusicPlaying=$playing")
            _isMusicPlaying.value = playing
        }
    }

    /**
     * Comprueba EXCLUSIVAMENTE sesiones multimedia externas (YouTube Music, Spotify, etc.),
     * sin confundirse nunca con el AudioTrack de voz del propio Vectra.
     */
    private fun hasPlayingExternalMediaSession(): Boolean {
        val controllers = queryActiveSessionsSafely()
        return controllers.any { controller ->
            val state = controller.playbackState?.state
            state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING
        }
    }

    private fun computeIsMusicPlaying(): Boolean {
        if (PermissionUtils.hasNotificationListenerAccess(appContext)) {
            return hasPlayingExternalMediaSession()
        }
        return audioManager?.isMusicActive == true
    }

    private fun findPreferredController(): MediaController? {
        val controllers = queryActiveSessionsSafely()
        if (controllers.isEmpty()) return null
        return controllers.maxByOrNull { controller -> scoreController(controller) }
    }

    private fun queryActiveSessionsSafely(): List<MediaController> {
        if (!PermissionUtils.hasNotificationListenerAccess(appContext)) {
            return emptyList()
        }
        val manager = mediaSessionManager ?: return emptyList()
        return try {
            manager.getActiveSessions(listenerComponent)
        } catch (e: SecurityException) {
            Log.w(TAG, "Sin permiso de NotificationListener para consultar sesiones activas.", e)
            emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Error consultando sesiones multimedia activas.", e)
            emptyList()
        }
    }

    private fun scoreController(controller: MediaController): Int {
        var score = 0
        if (KNOWN_MUSIC_APPS.containsKey(controller.packageName)) {
            score += 100
        }
        when (controller.playbackState?.state) {
            PlaybackState.STATE_PLAYING,
            PlaybackState.STATE_BUFFERING -> score += 40

            PlaybackState.STATE_PAUSED -> score += 35
            PlaybackState.STATE_STOPPED -> score += 10
            else -> score += 5
        }
        return score
    }

    private fun dispatchMediaKey(keyCode: Int): Boolean {
        val manager = audioManager ?: return false
        val eventTime = SystemClock.uptimeMillis()
        val downEvent = KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0)
        val upEvent = KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0)
        manager.dispatchMediaKeyEvent(downEvent)
        manager.dispatchMediaKeyEvent(upEvent)
        return true
    }

    private fun resolveAppDisplayName(packageName: String?): String? {
        if (packageName.isNullOrBlank()) return null
        KNOWN_MUSIC_APPS[packageName]?.let { return it }

        return try {
            val pm = appContext.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString().takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun cancelPendingColdStart() {
        waitingForColdStartPlay = false
        shouldReturnVectraToFront = false
        mainHandler.removeCallbacks(level3MediaBrowserRunnable)
        mainHandler.removeCallbacks(level4ForegroundFallbackRunnable)
        mainHandler.removeCallbacks(coldStartPlayRetryRunnable)
        mainHandler.removeCallbacks(finalReturnToFrontRunnable)
        mainHandler.removeCallbacks(giveUpRunnable)
        disconnectMediaBrowser()
    }

    private fun tryLaunchWithPlayFromSearch(packageName: String): Boolean {
        return try {
            val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                setPackage(packageName)
                putExtra(SearchManager.QUERY, "")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (intent.resolveActivity(appContext.packageManager) != null) {
                appContext.startActivity(intent)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "MEDIA_PLAY_FROM_SEARCH falló para $packageName.", e)
            false
        }
    }

    private fun tryLaunchPackageMainActivity(packageName: String): Boolean {
        return try {
            val launchIntent = appContext.packageManager.getLaunchIntentForPackage(packageName)
                ?: return false
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(launchIntent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo lanzar $packageName.", e)
            false
        }
    }

    private fun findFirstInstalledMusicPackage(): String? {
        val pm = appContext.packageManager
        for (pkg in COLD_START_PRIORITY_PACKAGES) {
            val isInstalled = try {
                pm.getPackageInfo(pkg, 0)
                true
            } catch (_: Exception) {
                false
            }
            if (isInstalled) return pkg
        }
        return null
    }

    private fun runOnMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val YOUTUBE_MUSIC_PACKAGE = "com.google.android.apps.youtube.music"
        private const val TAG = "Vectra.MusicCtrl"
        private const val READ_SETTLE_MS = 40L
        private const val PLAYBACK_RECHECK_DELAY_MS = 2_400L
        private const val LEVEL3_MEDIABROWSER_DELAY_MS = 900L
        private val BACKGROUND_RETRY_DELAYS_MS = longArrayOf(3_000L, 5_500L, 8_000L, 11_000L)
        /**
         * Cerrada, YouTube Music tardó de 2,5 a 5 segundos en sonar en el teléfono de prueba, y casi 8
         * recién encendido.
         */
        private const val LEVEL4_FALLBACK_DELAY_MS = 15_000L
        private const val GIVE_UP_DELAY_MS = 6_000L
        private const val GIVE_UP_AWAKE_DELAY_MS = 15_000L

        private val COLD_START_PRIORITY_PACKAGES: List<String> = listOf(
            "com.google.android.apps.youtube.music",
            "com.spotify.music",
            "com.sec.android.app.music",
            "com.amazon.mp3",
            "com.apple.android.music",
            "deezer.android.app",
            "com.aspiro.tidal",
            "com.soundcloud.android"
        )

        private val KNOWN_MUSIC_APPS: Map<String, String> = mapOf(
            "com.spotify.music" to "Spotify",
            "com.google.android.apps.youtube.music" to "YouTube Music",
            "com.sec.android.app.music" to "Samsung Music",
            "com.amazon.mp3" to "Amazon Music",
            "com.apple.android.music" to "Apple Music",
            "deezer.android.app" to "Deezer",
            "com.aspiro.tidal" to "Tidal",
            "com.soundcloud.android" to "SoundCloud"
        )
    }
}
