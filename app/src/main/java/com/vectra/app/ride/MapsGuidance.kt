package com.vectra.app.ride

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Lo que Google Maps dice de la próxima maniobra y de la llegada. */
data class Guidance(
    /** "250 m", tal como lo escribe Maps; vacío si todavía no lo dice. */
    val distanceText: String = "",
    val distanceMeters: Int? = null,
    /** Calle o indicación. */
    val instruction: String = "",
    val remainingTime: String = "",
    val remainingDistance: String = "",
    val arrival: String = "",
    val arrow: Bitmap? = null,
    val updatedAt: Long = 0L
)

/** Interpreta los textos de la notificación de navegación. Sin Android, para poder probarlo. */
object GuidanceParser {
    private val SPACES = Regex("[\\u00A0\\u202F\\u2007\\s]+")
    private val DISTANCE = Regex("^(\\d+(?:[.,]\\d+)?) ?(km|m|metros|kilómetros)$", RegexOption.IGNORE_CASE)
    private val CLOCK = Regex("\\d{1,2}:\\d{2}(?: ?[ap]\\.? ?m\\.?)?", RegexOption.IGNORE_CASE)
    private val DURATION = Regex("^(?:\\d+ ?(?:h|min|d|hora|horas|día|días)\\.? ?)+$", RegexOption.IGNORE_CASE)

    fun clean(text: CharSequence?): String = text?.toString()?.replace(SPACES, " ")?.trim().orEmpty()

    fun meters(text: String): Int? {
        val match = DISTANCE.find(clean(text)) ?: return null
        val value = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val inKm = match.groupValues[2].startsWith("k", ignoreCase = true)
        return (if (inKm) value * 1000 else value).toInt()
    }

    fun parse(title: CharSequence?, text: CharSequence?, subText: CharSequence?): Guidance {
        val first = clean(title)
        val second = clean(text)
        val meters = meters(first)
        var time = ""
        var distance = ""
        var arrival = ""
        for (part in clean(subText).split("·").map { it.trim() }) {
            when {
                meters(part) != null -> distance = part
                DURATION.matches(part) -> time = part
                CLOCK.containsMatchIn(part) -> arrival = CLOCK.find(part)!!.value
            }
        }
        return Guidance(
            distanceText = if (meters != null) first else "",
            distanceMeters = meters,
            // Sin distancia adelante ("Recalculando…"), el título es la indicación.
            instruction = if (meters != null) second else listOf(first, second).filter { it.isNotEmpty() }.joinToString(" "),
            remainingTime = time,
            remainingDistance = distance,
            arrival = arrival
        )
    }

    /** Muy cerca de doblar no se habla: tapa la indicación y distrae. */
    fun isNearTurn(distanceMeters: Int?, speedKmh: Float?): Boolean {
        if (distanceMeters == null) return false
        val speed = speedKmh ?: 0f
        if (speed < 5f) return distanceMeters < 60
        return distanceMeters / (speed / 3.6f) < NEAR_TURN_SECONDS
    }

    private const val NEAR_TURN_SECONDS = 12f
}

/**
 * Estado de la navegación de Google Maps, leído de su notificación permanente. Maps corre detrás y
 * Vectra dibuja. No es una vía oficial: si Google cambia ese formato, [guidance] queda en null y la
 * app sigue mostrando Maps como siempre.
 */
object MapsGuidance {
    const val MAPS_PACKAGE = "com.google.android.apps.maps"
    private const val TAG = "Vectra.Guidance"
    private const val END_GRACE_MS = 10_000L

    private val handler = Handler(Looper.getMainLooper())
    private val _guidance = MutableStateFlow<Guidance?>(null)
    val guidance: StateFlow<Guidance?> = _guidance.asStateFlow()

    private var exitAction: PendingIntent? = null
    private var exitRequestedAt = -END_GRACE_MS
    private val endRunnable = Runnable {
        exitAction = null
        _guidance.value = null
        Log.i(TAG, "Navegación terminada.")
    }

    /** Cómo terminar la navegación propia; null si la que guía es la app Google Maps. */
    private var ownStop: (() -> Unit)? = null

    /** Desde acá guía la navegación propia: el aviso de Google Maps se ignora. */
    fun takeOver(stop: () -> Unit) {
        handler.removeCallbacks(endRunnable)
        // Si Google Maps ya estaba navegando, hablarían las dos.
        if (ownStop == null && exitAction != null) {
            exit()
            exitAction = null
            _guidance.value = null
        }
        ownStop = stop
    }

    fun publish(context: Context, guidance: Guidance) {
        if (ownStop == null) return
        if (_guidance.value == null) Log.i(TAG, "Navegación propia en curso.")
        _guidance.value = guidance
        GuidanceLog.write(
            context, guidance.distanceText, guidance.instruction,
            "${guidance.remainingTime} · ${guidance.remainingDistance} · ${guidance.arrival}", null
        )
    }

    fun release() {
        if (ownStop == null) return
        ownStop = null
        endRunnable.run()
    }

    fun onPosted(context: Context, sbn: StatusBarNotification) {
        if (ownStop != null) return
        val notification = sbn.notification ?: return
        if (notification.category != Notification.CATEGORY_NAVIGATION) return
        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
        val parsed = GuidanceParser.parse(title, text, subText)
        handler.removeCallbacks(endRunnable)
        exitAction = notification.actions?.firstOrNull()?.actionIntent
        if (parsed.distanceMeters == null && parsed.arrival.isEmpty() && _guidance.value == null) {
            // Aviso de navegación que no entendemos: no se abre el tablero con datos vacíos.
            GuidanceLog.write(context, title, text, subText, null)
            return
        }
        val arrow = try {
            notification.getLargeIcon()?.loadDrawable(context)?.let { drawable ->
                val w = drawable.intrinsicWidth.coerceIn(1, 256)
                val h = drawable.intrinsicHeight.coerceIn(1, 256)
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                    drawable.setBounds(0, 0, w, h)
                    drawable.draw(Canvas(it))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo leer la flecha.", e)
            null
        }
        if (_guidance.value == null) Log.i(TAG, "Navegación en curso.")
        _guidance.value = parsed.copy(arrow = arrow, updatedAt = SystemClock.elapsedRealtime())
        GuidanceLog.write(context, title, text, subText, arrow)
    }

    /** Solo para probar en el banco: textos con la forma de la notificación de Maps. */
    fun simulate(title: String, text: String, subText: String) {
        handler.removeCallbacks(endRunnable)
        _guidance.value = GuidanceParser.parse(title, text, subText).copy(updatedAt = SystemClock.elapsedRealtime())
    }

    /** Maps a veces retira y vuelve a publicar el aviso: se espera antes de darla por terminada. */
    fun onRemoved() {
        if (ownStop != null) return
        handler.removeCallbacks(endRunnable)
        // Si la terminó el usuario no hay nada que esperar.
        val asked = SystemClock.elapsedRealtime() - exitRequestedAt < END_GRACE_MS
        handler.postDelayed(endRunnable, if (asked) 0L else END_GRACE_MS)
    }

    /** Termina la navegación: la propia, o tocando "Salir de la navegación" en el aviso de Maps. */
    fun exit(): Boolean = try {
        ownStop?.let {
            it()
            return true
        }
        val action = exitAction
        exitRequestedAt = SystemClock.elapsedRealtime()
        action?.send()
        action != null
    } catch (e: PendingIntent.CanceledException) {
        Log.w(TAG, "Maps ya no acepta la orden de salir.", e)
        false
    }
}

/**
 * Registro de prueba: guarda en el teléfono lo que dice la notificación de Maps durante un viaje,
 * para comprobar que los datos son confiables. Sin coordenadas; no sale del equipo.
 */
private object GuidanceLog {
    private const val MAX_FILES = 5
    private const val MAX_BYTES = 1_000_000L
    private const val MAX_ARROWS = 80
    private val writer = Executors.newSingleThreadExecutor()
    private var last = ""

    fun write(context: Context, title: CharSequence?, text: CharSequence?, subText: CharSequence?, arrow: Bitmap?) {
        val line = listOf(title, text, subText).joinToString("\t") { GuidanceParser.clean(it) }
        if (line == last) return
        last = line
        val dir = File(context.filesDir, "guidance")
        writer.execute {
            try {
                dir.mkdirs()
                val now = Date()
                val arrowName = arrow?.let { "a%08x.png".format(pixelHash(it)) }.orEmpty()
                val file = File(dir, SimpleDateFormat("yyyyMMdd", Locale.US).format(now) + ".tsv")
                if (file.length() < MAX_BYTES) {
                    file.appendText(SimpleDateFormat("HH:mm:ss", Locale.US).format(now) + "\t$line\t$arrowName\n")
                }
                if (arrow != null) {
                    val png = File(dir, arrowName)
                    val saved = dir.listFiles { f -> f.extension == "png" }?.size ?: 0
                    if (!png.exists() && saved < MAX_ARROWS) {
                        png.outputStream().use { arrow.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    }
                }
                dir.listFiles { f -> f.extension == "tsv" }?.sortedByDescending { it.name }?.drop(MAX_FILES)?.forEach { it.delete() }
            } catch (e: Exception) {
                Log.w("Vectra.Guidance", "No se pudo registrar la indicación.", e)
            }
        }
    }

    private fun pixelHash(bitmap: Bitmap): Int {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return pixels.contentHashCode()
    }
}
