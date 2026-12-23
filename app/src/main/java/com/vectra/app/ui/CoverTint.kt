package com.vectra.app.ui

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import kotlin.math.max
import kotlin.math.min
import com.vectra.app.media.NowPlaying
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/** Color que domina la tapa; null si es gris, blanca o negra. Hasta calcular el nuevo, sigue el anterior. */
@Composable
fun rememberCoverTint(song: State<NowPlaying?>): State<Color?> = produceState<Color?>(null, song) {
    snapshotFlow { song.value?.art }.collectLatest { art ->
        value = withContext(Dispatchers.Default) { art?.let(::readTint) }
    }
}

private fun readTint(art: Bitmap): Color? = try {
    // Una tapa en memoria de video no deja leer sus píxeles: se copia.
    val readable = if (art.config == Bitmap.Config.HARDWARE) art.copy(Bitmap.Config.ARGB_8888, false) else art
    val small = Bitmap.createScaledBitmap(readable, SAMPLE, SAMPLE, true)
    val pixels = IntArray(SAMPLE * SAMPLE)
    small.getPixels(pixels, 0, SAMPLE, 0, 0, SAMPLE, SAMPLE)
    dominantTint(pixels)
} catch (_: Exception) {
    null
}

/**
 * Tono más presente entre los píxeles con color. No se promedia todo: una tapa roja y azul daría un
 * violeta que no está en ella.
 */
fun dominantTint(pixels: IntArray): Color? {
    val weight = FloatArray(HUES)
    val red = FloatArray(HUES)
    val green = FloatArray(HUES)
    val blue = FloatArray(HUES)
    for (pixel in pixels) {
        val r = (pixel shr 16 and 0xFF) / 255f
        val g = (pixel shr 8 and 0xFF) / 255f
        val b = (pixel and 0xFF) / 255f
        val top = max(r, max(g, b))
        val spread = top - min(r, min(g, b))
        if (top < 0.12f || spread / top < 0.2f) continue
        val hue = when (top) {
            r -> ((g - b) / spread + 6f) % 6f
            g -> (b - r) / spread + 2f
            else -> (r - g) / spread + 4f
        }
        val bin = (hue / 6f * HUES).toInt().coerceIn(0, HUES - 1)
        weight[bin] += spread
        red[bin] += r * spread
        green[bin] += g * spread
        blue[bin] += b * spread
    }
    // Un tono puede caer entre dos casilleros: se cuenta con los vecinos.
    fun around(values: FloatArray, bin: Int) =
        values[(bin + HUES - 1) % HUES] + values[bin] + values[(bin + 1) % HUES]
    val best = (0 until HUES).maxByOrNull { around(weight, it) } ?: return null
    val total = around(weight, best)
    if (total < pixels.size * MIN_COLOR) return null
    val r = around(red, best) / total
    val g = around(green, best) / total
    val b = around(blue, best) / total
    val top = max(r, max(g, b))
    return Color(r / top, g / top, b / top)
}

/** Lleva un color del degradado hacia [tint] sin aclararlo casi: sigue siendo un fondo oscuro. */
fun Color.tinted(tint: Color, amount: Float): Color {
    val light = max(red, max(green, blue)) * 1.3f
    return lerp(this, Color(tint.red * light, tint.green * light, tint.blue * light), amount)
}

private const val SAMPLE = 24
private const val HUES = 18
/** Con menos color que esto, la tapa se considera gris. */
private const val MIN_COLOR = 0.03f
