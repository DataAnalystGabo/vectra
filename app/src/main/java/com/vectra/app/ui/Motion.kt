package com.vectra.app.ui

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import com.vectra.app.media.NowPlaying
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/**
 * El teléfono dedicado tiene las animaciones del sistema apagadas para ir más rápido, y eso convierte
 * en saltos las de Compose. Las que explican un cambio corren con esto, a su duración real.
 *
 * Todos los valores de este archivo se leen al dibujar y no al componer: en un equipo modesto,
 * recomponer la pantalla en cada cuadro es lo que hace que una animación se vea a los tirones.
 */
object FullMotion : MotionDurationScale {
    override val scaleFactor = 1f
}

/** Persigue a [target] con [spec]. [target] se observa aparte: cambiar no recompone a quien lo usa. */
@Composable
fun rememberSmooth(spec: AnimationSpec<Float>, target: () -> Float): State<Float> {
    val value = remember { Animatable(target()) }
    LaunchedEffect(Unit) {
        withContext(FullMotion) { snapshotFlow(target).collectLatest { value.animateTo(it, spec) } }
    }
    return value.asState()
}

@Composable
fun rememberSmoothColor(spec: AnimationSpec<Color>, target: () -> Color): State<Color> {
    val value = remember { androidx.compose.animation.Animatable(target()) }
    LaunchedEffect(Unit) {
        withContext(FullMotion) { snapshotFlow(target).collectLatest { value.animateTo(it, spec) } }
    }
    return value.asState()
}

/** Dibuja en una capa propia y [by] más grande que su lugar, para que entre el resplandor. */
fun Modifier.ownLayer(by: Dp): Modifier = layout { measurable, constraints ->
    val extra = by.roundToPx()
    val placeable = measurable.measure(
        constraints.copy(
            minWidth = constraints.minWidth + extra * 2, maxWidth = constraints.maxWidth + extra * 2,
            minHeight = constraints.minHeight + extra * 2, maxHeight = constraints.maxHeight + extra * 2
        )
    )
    layout(placeable.width - extra * 2, placeable.height - extra * 2) { placeable.place(-extra, -extra) }
}.graphicsLayer {}

/** Ocupa solo lo que miden sus mayúsculas: la línea de arriba del lugar es la de las letras. */
fun Modifier.capsAtTop(capHeight: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
    val caps = ceil(capHeight.toPx()).toInt()
    layout(placeable.width, caps) { placeable.place(0, caps - placeable[FirstBaseline]) }
}

/** Los textos del tema: salen, cambian mientras no se ven, y entran. */
@Stable
class SongSwap(title: String, artist: String, album: String) {
    var title by mutableStateOf(title)
        private set
    var artist by mutableStateOf(artist)
        private set
    var album by mutableStateOf(album)
        private set
    private val shown = Animatable(1f)
    private var side by mutableFloatStateOf(0f)

    val alpha get() = shown.value
    /** De -1 a 1: hacia dónde está corrido mientras cambia. */
    val shift get() = side * (1f - shown.value)

    suspend fun change(title: String, artist: String, album: String, direction: Float) = withContext(FullMotion) {
        if (title != this@SongSwap.title || artist != this@SongSwap.artist) {
            side = direction
            shown.animateTo(0f, tween(200, easing = FastOutLinearInEasing))
            // Un renglón por cuadro, mientras no se ven: rehacerlos todos juntos se notaba como un tirón.
            this@SongSwap.title = title
            withFrameNanos {}
            this@SongSwap.artist = artist
            withFrameNanos {}
            side = -direction
        }
        this@SongSwap.album = album
        shown.animateTo(1f, tween(420, easing = LinearOutSlowInEasing))
    }
}

private fun NowPlaying.albumLine() = listOf(album, year).filter(String::isNotEmpty).joinToString(" · ")

@Composable
fun rememberSongSwap(song: State<NowPlaying?>, motion: MusicMotion): SongSwap {
    val swap = remember { song.value.let { SongSwap(it?.title.orEmpty(), it?.artist.orEmpty(), it?.albumLine().orEmpty()) } }
    LaunchedEffect(song, motion) {
        snapshotFlow { song.value?.let { Triple(it.title, it.artist, it.albumLine()) } }.collectLatest { text ->
            if (text != null) swap.change(text.first, text.second, text.third, motion.recentSide())
        }
    }
    return swap
}

/** La tapa nueva se funde sobre la anterior, entrando desde el lado del gesto. */
@Stable
class CoverSwap(art: Bitmap?) {
    private var bitmap = art
    var current by mutableStateOf<ImageBitmap?>(art?.asImageBitmap())
        private set
    var previous by mutableStateOf<ImageBitmap?>(null)
        private set
    var side by mutableFloatStateOf(0f)
        private set
    private val shown = Animatable(1f)
    val progress get() = shown.value

    suspend fun change(art: Bitmap?, direction: Float) {
        // Al cambiar de tema la app suele quedar un momento sin tapa: no hace falta mostrar el hueco.
        if (art == null) delay(EMPTY_COVER_MS)
        val old = bitmap
        val same = withContext(Dispatchers.Default) {
            art === old || art != null && old != null && art.sameAs(old)
        }
        if (!same) {
            art?.prepareToDraw()
            shown.snapTo(0f)
            previous = current
            side = direction
            bitmap = art
            current = art?.asImageBitmap()
        }
        withContext(FullMotion) { shown.animateTo(1f, tween(650, easing = FastOutSlowInEasing)) }
        previous = null
    }

    private companion object {
        const val EMPTY_COVER_MS = 900L
    }
}

@Composable
fun rememberCoverSwap(song: State<NowPlaying?>, motion: MusicMotion): CoverSwap {
    val swap = remember { CoverSwap(song.value?.art) }
    LaunchedEffect(song, motion) {
        snapshotFlow { song.value?.art }.collectLatest { swap.change(it, motion.recentSide()) }
    }
    return swap
}

/** Reloj de los gestos, para saber si un cambio de tema vino de un deslizamiento. */
internal fun now() = SystemClock.uptimeMillis()
