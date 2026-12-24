package com.vectra.app.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.onSizeChanged
import kotlin.math.exp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Tamaño con el que termina de hundirse en el haz, respecto del suyo. */
private const val SUNK_SCALE = 0.4f

/**
 * El recorrido de una tarjeta entre su lugar y el haz. Sube al abrirse; deslizándola hacia abajo
 * acompaña al dedo, y al soltarla sigue con el envión que traía. Sirve para cualquier tarjeta.
 */
@Stable
class CardSlide(private val scope: CoroutineScope) {
    /** 0 en su lugar; en 1 ya se hundió en el haz. */
    var at by mutableFloatStateOf(1f)
        private set
    /** Cuánto enciende al haz (0 a 1) por lo cerca que está. */
    val light get() = ramp(0.08f, 0.7f, at)
    private var job: Job? = null
    /** Dónde está el dedo; [at] lo persigue cuadro a cuadro. */
    private var finger = 0f
    private var dragging = false
    private var storing = false

    fun enter() = play { animate(at, 0f, animationSpec = spring(0.82f, 170f)) { value, _ -> at = value } }

    fun drag(amount: Float) {
        if (storing) return
        // Hacia arriba apenas cede: se nota que por ahí no se va.
        finger = amount.coerceIn(-0.03f, 1f)
        if (dragging) return
        val from = at
        play {
            var last = 0L
            while (true) withFrameNanos { frame ->
                val seconds = if (last == 0L) 0.016f else (frame - last) / 1e9f
                val target = (from + finger).coerceAtMost(1f)
                at += (target - at) * (1f - exp(-seconds.coerceAtMost(0.05f) * 30f))
                last = frame
            }
        }
        dragging = true
    }

    /** Con [store] termina de entrar en el haz; si no, vuelve a su lugar. */
    fun release(store: Boolean, speed: Float, onStored: () -> Unit) {
        if (storing) return
        storing = store
        play {
            if (store) {
                // Un envión contrario no la hace volver: ya se soltó pasado el límite.
                animate(at, 1f, speed.coerceIn(0f, 6f), spring(1f, 150f, 0.01f)) { value, _ -> at = value }
                onStored()
            } else {
                animate(at, 0f, speed.coerceIn(-3f, 3f), spring(0.8f, 300f)) { value, _ -> at = value }
            }
        }
    }

    private fun play(block: suspend CoroutineScope.() -> Unit) {
        job?.cancel()
        dragging = false
        job = scope.launch(FullMotion, block = block)
    }
}

/** Se crea junto con la tarjeta, así cada vez que se abre vuelve a subir desde el haz. */
@Composable
fun rememberCardSlide(): CardSlide {
    val scope = rememberCoroutineScope()
    val slide = remember(scope) { CardSlide(scope) }
    LaunchedEffect(slide) { slide.enter() }
    return slide
}

/**
 * Deslizar en vertical. [onMove] recibe los píxeles corridos hasta el momento, positivos hacia abajo;
 * [onEnd], el total y la velocidad al soltar, o todo en 0 si el gesto se cortó.
 */
@Composable
fun Modifier.verticalSwipe(onMove: (Float) -> Unit, onEnd: (moved: Float, speed: Float) -> Unit): Modifier {
    val move by rememberUpdatedState(onMove)
    val end by rememberUpdatedState(onEnd)
    return pointerInput(Unit) {
        var moved = 0f
        val speed = VelocityTracker()
        detectVerticalDragGestures(
            onDragStart = {
                moved = 0f
                speed.resetTracking()
            },
            onDragEnd = { end(moved, speed.calculateVelocity().y) },
            onDragCancel = { end(0f, 0f) }
        ) { change, amount ->
            speed.addPointerInputChange(change)
            change.consume()
            moved += amount
            move(moved)
        }
    }
}

/**
 * Deslizarla hacia abajo guarda la tarjeta: se hunde en el haz y se deshace en su luz. [step] son los
 * píxeles que hay que deslizar: con menos, o volviendo atrás antes de soltar, regresa a su lugar.
 * [below], los que hay entre su borde de abajo y el de la pantalla.
 */
@Composable
fun Modifier.slideToBeam(slide: CardSlide, step: Float, below: Float, onStored: () -> Unit): Modifier {
    // Del centro de la tarjeta hasta quedar entera por debajo del haz.
    val travel = remember { mutableFloatStateOf(1f) }
    return onSizeChanged { travel.floatValue = below + it.height * (1f + SUNK_SCALE) / 2f }
        .verticalSwipe(
            onMove = { slide.drag(it / travel.floatValue) },
            onEnd = { moved, speed -> slide.release(moved >= step, speed / travel.floatValue, onStored) }
        )
        // Se mueve la capa ya dibujada: no se vuelve a componer ni a medir nada.
        .graphicsLayer {
            translationY = slide.at * travel.floatValue
            // Al principio casi no se achica.
            scaleX = 1f - (1f - SUNK_SCALE) * (slide.at * slide.at).coerceAtMost(1f)
            scaleY = scaleX
            alpha = 1f - ramp(0.45f, 0.95f, slide.at)
        }
}

/** Va encima de la tarjeta: la luz de color [color] la va tomando desde abajo a medida que se acerca al haz. */
@Composable
fun CardGlow(slide: CardSlide, color: () -> Color, modifier: Modifier) = Box(
    modifier.graphicsLayer {
        alpha = ramp(0.1f, 0.6f, slide.at)
        compositingStrategy = CompositingStrategy.ModulateAlpha
    }.drawBehind { drawRect(Brush.verticalGradient(0f to color().copy(alpha = 0f), 0.8f to color())) }
)
