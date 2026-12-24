package com.vectra.app.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Lo que hace el único botón de la música mientras se toca la tarjeta: ondas al tocar, flechas con
 * estela al deslizar. En reposo no anima nada.
 */
@Stable
class MusicMotion(private val scope: CoroutineScope) {
    /** Cuánto se deslizó: positivo hacia la derecha; en 1 el gesto está completo. */
    var pull by mutableFloatStateOf(0f)
        private set
    /** Salida de las flechas y vuelta del ícono, todo en un solo movimiento de 0 a 1. */
    var leave by mutableFloatStateOf(0f)
        private set
    /** Avance de las ondas del toque; 1 es sin ondas. */
    var wave by mutableFloatStateOf(1f)
        private set
    private var job: Job? = null
    /** Dónde está el dedo; [pull] lo persigue cuadro a cuadro. */
    private var finger = 0f
    private var dragging = false
    private var lastSide = 0f
    private var lastAt = 0L

    /** Lado del último gesto completo, si fue recién; 0 si el tema cambió por otra cosa. */
    fun recentSide() = if (now() - lastAt < RECENT_MS) lastSide else 0f

    fun drag(amount: Float) {
        finger = amount.coerceIn(-1f, 1f)
        if (dragging) return
        // Un solo seguimiento por gesto: empareja los saltos entre una lectura del dedo y la siguiente.
        play {
            wave = 1f
            if (leave > 0f) pull = 0f
            leave = 0f
            var last = 0L
            while (true) withFrameNanos { frame ->
                chase(finger, if (last == 0L) 0.016f else (frame - last) / 1e9f)
                last = frame
            }
        }
        dragging = true
    }

    private fun chase(target: Float, seconds: Float) {
        pull += (target - pull) * (1f - exp(-seconds.coerceAtMost(0.05f) * 30f))
    }

    fun release(done: Boolean, side: Float) {
        if (done) {
            lastSide = side
            lastAt = now()
        }
        play {
            if (done) {
                animate(0f, 1f, animationSpec = tween(950, easing = LinearEasing)) { value, _ ->
                    chase(side, (value - leave) * 0.95f)
                    leave = value
                }
                pull = 0f
                leave = 0f
            } else {
                animate(pull, 0f, animationSpec = spring(0.85f, 420f)) { value, _ -> pull = value }
            }
        }
    }

    fun tap() = play {
        leave = 0f
        pull = 0f
        animate(0f, 1f, animationSpec = tween(900, easing = LinearOutSlowInEasing)) { value, _ -> wave = value }
    }

    private fun play(block: suspend CoroutineScope.() -> Unit) {
        job?.cancel()
        dragging = false
        job = scope.launch(FullMotion, block = block)
    }

    private companion object {
        const val RECENT_MS = 4_000L
    }
}

@Composable
fun rememberMusicMotion(): MusicMotion {
    val scope = rememberCoroutineScope()
    return remember(scope) { MusicMotion(scope) }
}

/**
 * Toda la superficie es el botón. Deslizar a la izquierda trae el tema siguiente, y a la derecha el
 * anterior, como al pasar una página. [step] son los píxeles que hay que deslizar: un roce del guante no
 * alcanza, y volver atrás antes de soltar cancela.
 */
fun Modifier.musicGestures(
    motion: MusicMotion,
    step: Float,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit
) = this
    .pointerInput(motion) { detectTapGestures(onTap = { onTap() }, onLongPress = { onLongPress() }) }
    .pointerInput(motion, step) {
        var moved = 0f
        detectHorizontalDragGestures(
            onDragStart = { moved = 0f },
            onDragEnd = {
                val done = abs(moved) >= step
                motion.release(done, sign(moved))
                if (done) if (moved < 0) onNext() else onPrevious()
            },
            onDragCancel = { motion.release(false, 0f) }
        ) { change, amount ->
            change.consume()
            moved += amount
            motion.drag(moved / step)
        }
    }

private val Beam = Color(0xFF3CC8FF)
private val IceTop = Color(0xFFE4F7FF)
private val IceBottom = Color(0xFFA6DFF3)

/** Pasa de 0 a 1 entre [from] y [to], arrancando y frenando suave. */
internal fun ramp(from: Float, to: Float, x: Float): Float {
    val t = ((x - from) / (to - from)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * El botón, centrado en el lienzo. [unit] son los píxeles de una unidad del diseño; [paused], 0 para
 * el ícono de pausa y 1 para el de reproducir; [reach], cuántas unidades se corren las flechas.
 */
fun DrawScope.musicHud(unit: Float, paused: Float, motion: MusicMotion, reach: Float = 34f) {
    val far = abs(motion.pull)
    val side = sign(motion.pull)
    // Las flechas apuntan a lo que se pide, al revés que el dedo: se tensan con él y salen disparadas.
    val way = -side
    val leave = motion.leave
    val show = ramp(0.03f, 0.5f, far)

    // El ícono cede el lugar acompañando al dedo y vuelve cuando las flechas ya se están yendo.
    val icon = maxOf(1f - show, ramp(0.42f, 0.95f, leave))
    if (icon > 0f) {
        val aside = if (leave > 0f) 0f else side * far * reach * unit
        withTransform({
            translate(left = aside)
            scale(0.7f + 0.3f * icon, 0.7f + 0.3f * icon, center)
        }) { lit(playPauseShape(unit, paused), unit, icon) }
    }

    if (motion.wave < 1f) waves(unit, motion.wave)

    val arrows = show * (1f - ramp(0.22f, 0.68f, leave))
    if (arrows > 0f) {
        // Se enciende de a poco: a plena luz ya se puede soltar.
        val power = arrows * (0.45f + 0.55f * ramp(0.6f, 1f, far))
        val flight = FastOutSlowInEasing.transform((leave / 0.7f).coerceAtMost(1f))
        val shift = way * reach * (flight * 4.2f - far) * unit
        val length = 30f + 110f * far + 60f * sin(PI.toFloat() * flight)
        trail(unit, way, shift, length, power)
        lit(arrowsShape(unit, way, shift), unit, power)
    }
}

private fun DrawScope.lit(shape: Path, unit: Float, alpha: Float) {
    for (step in 1..3) {
        drawPath(shape, Beam.copy(alpha = 0.09f * alpha), style = Stroke((4f + step * 6f) * unit, join = StrokeJoin.Round))
    }
    val ice = Brush.verticalGradient(listOf(IceTop, IceBottom), center.y - 30f * unit, center.y + 30f * unit)
    drawPath(shape, ice, alpha = alpha)
    drawPath(shape, ice, alpha = alpha, style = Stroke(3f * unit, join = StrokeJoin.Round))
}

private fun DrawScope.waves(unit: Float, progress: Float) {
    for (index in 0..1) {
        // La segunda sale un poco después que la primera.
        val own = ((progress - index * 0.18f) / (1f - index * 0.18f)).coerceIn(0f, 1f)
        if (own <= 0f) continue
        val radius = (42f + own * 46f) * unit
        val line = Stroke((4f - 2f * own) * unit, cap = StrokeCap.Round)
        val color = IceTop.copy(alpha = ramp(0f, 0.15f, own) * (1f - own) * if (index == 0) 0.95f else 0.65f)
        for (start in listOf(-36f, 144f)) {
            drawArc(color, start, 72f, false, center - Offset(radius, radius), Size(radius * 2, radius * 2), style = line)
        }
    }
}

/** Estela detrás de las flechas, más larga cuanto más rápido van. */
private fun DrawScope.trail(unit: Float, side: Float, shift: Float, length: Float, alpha: Float) {
    val near = center.x + shift - side * 48f * unit
    val end = near - side * length * unit
    val half = 27f * unit
    val left = minOf(near, end)
    val size = Size(abs(near - end), half * 2)
    fun fade(color: Color, strength: Float) =
        Brush.horizontalGradient(listOf(color.copy(alpha = strength * alpha), Color.Transparent), near, end)
    drawRect(fade(Beam, 0.5f), Offset(left, center.y - half), size)
    val edge = fade(IceTop, 0.8f)
    for (y in listOf(center.y - half, center.y + half)) drawRect(edge, Offset(left, y - unit), Size(size.width, 2f * unit))
}

/** Las dos barras de pausa se inclinan hasta formar el triángulo de reproducir, centrado como ellas. */
private fun DrawScope.playPauseShape(unit: Float, play: Float) = Path().apply {
    fun mix(pause: Float, playing: Float) = (pause + (playing - pause) * play) * unit
    fun piece(left: Float, right: Float, top: Float, bottom: Float) {
        moveTo(center.x + left, center.y - top)
        lineTo(center.x + right, center.y - bottom)
        lineTo(center.x + right, center.y + bottom)
        lineTo(center.x + left, center.y + top)
        close()
    }
    if (play >= 1f) {
        moveTo(center.x - 24f * unit, center.y - 28f * unit)
        lineTo(center.x + 24f * unit, center.y)
        lineTo(center.x - 24f * unit, center.y + 28f * unit)
        close()
    } else {
        piece(mix(-23f, -24f), mix(-7f, 0f), 28f * unit, mix(28f, 14f))
        piece(mix(7f, 0f), mix(23f, 24f), mix(28f, 14f), mix(28f, 0f))
    }
}

private fun DrawScope.arrowsShape(unit: Float, side: Float, shift: Float) = Path().apply {
    for (base in listOf(-48f, 0f)) {
        moveTo(center.x + shift + side * base * unit, center.y - 29f * unit)
        lineTo(center.x + shift + side * (base + 48f) * unit, center.y)
        lineTo(center.x + shift + side * base * unit, center.y + 29f * unit)
        close()
    }
}
