package com.vectra.app.ui

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.vectra.app.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlinx.coroutines.delay

/** Qué está haciendo el copiloto. Cada estado se tiene que reconocer de reojo. */
enum class BrainMood(val label: String) {
    Rest("Reposo"),
    Listening("Escuchando"),
    Thinking("Pensando"),
    Speaking("Hablando"),
    Error("No te entendí")
}

/** Cómo se ve cada estado. El color multiplica al del torbellino; el tamaño no cambia nunca. */
private class MoodLook(
    /** Velocidad de giro, en radianes por segundo. */
    val spin: Float,
    /** Cuánto acelera y enciende el giro la voz. */
    val voiceGain: Float,
    /** Vueltas de más: cuánto se enrosca sobre el haz. */
    val coil: Float,
    /** Destello que recorre el haz de punta a punta. */
    val sweep: Float,
    val brightness: Float,
    val color: FloatArray
)

private fun lookOf(mood: BrainMood) = when (mood) {
    BrainMood.Rest -> MoodLook(0.5f, 0f, 0f, 0f, 0.62f, floatArrayOf(1f, 1f, 1f))
    BrainMood.Listening -> MoodLook(1.6f, 1f, 0.15f, 0f, 1.05f, floatArrayOf(0.62f, 1.12f, 1.18f))
    BrainMood.Thinking -> MoodLook(3.2f, 0f, 0.7f, 1f, 0.9f, floatArrayOf(1.08f, 0.82f, 1.25f))
    BrainMood.Speaking -> MoodLook(2.0f, 1f, 0.25f, 0.35f, 1.15f, floatArrayOf(1f, 1.02f, 1.05f))
    BrainMood.Error -> MoodLook(0.6f, 0f, 0f, 0f, 0.95f, floatArrayOf(1.35f, 0.5f, 0.42f))
}

/**
 * Cintas de vidrio enroscadas alrededor de un haz de luz, que giran de verdad: cada píxel mira la
 * cara de adelante y la de atrás de un huso, y en cada una averigua si cae sobre una cinta. No hay
 * imagen ni recorrido de rayos; son cuentas fijas por píxel, livianas para este equipo.
 */
private const val BRAIN_SHADER = """
uniform float2 size;
uniform float upright;
uniform float phase;
uniform float coil;
uniform float sweepAt;
uniform float sweep;
uniform float voice;
uniform float brightness;
uniform float3 tint;

const float PI = 3.14159265;
const float TAU = 6.2831853;

// Una cara del huso. n cintas de ancho w (fracción de vuelta); side: 1 adelante, -1 atrás.
float4 ribbon(float s, float c, float r, float turns, float n, float w, float ph, float side, float px) {
    float x = c / r;
    if (abs(x) >= 0.999) return float4(0.0);
    float depth = sqrt(1.0 - x * x);
    float a = asin(x);
    if (side < 0.0) a = PI - a;
    float k = turns * TAU;
    float u = (a - k * (s - 0.5) - ph) * n / TAU;
    float id = mod(floor(u), n);
    float f = fract(u);
    // Las cintas se afinan hacia las puntas y no son todas iguales.
    float wide = w * (0.75 + 0.25 * sin(s * 7.0 + id * 2.4));
    float slope = n / TAU * sqrt(1.0 / (r * r * depth * depth) + k * k);
    float d = min(f, wide - f) / slope * px;
    float body = smoothstep(-0.8, 0.8, d);
    float rim = smoothstep(2.2, 0.0, abs(d - 0.6));
    float halo = exp(-abs(d) * 0.16);
    float t = clamp(f / wide, 0.0, 1.0);
    // Reflejos que corren a lo largo de la cinta, como en un vidrio curvo.
    float bend = sin(s * 12.0 + a * 1.5 + id * 2.1);
    float streak = pow(0.5 + 0.5 * sin(t * 8.0 + bend * 2.6), 7.0);
    float spec = pow(max(0.0, cos(a - 0.7 + 0.4 * bend)), 14.0);
    float3 iris = 0.5 + 0.5 * cos(TAU * (t * 0.55 + s * 1.3 + id * 0.21 + float3(0.62, 0.38, 0.12)));
    iris = mix(iris, float3(0.25, 0.5, 1.0), 0.45);
    float3 col = body * (iris * 0.26 + streak * float3(0.55, 0.75, 1.0) * 0.55 + spec * 0.7)
        + rim * float3(0.72, 0.86, 1.0) * (0.45 + 0.55 * depth)
        + halo * float3(0.05, 0.10, 0.22);
    float cover = clamp(body * 0.42 + rim * 0.6 + body * streak * 0.3, 0.0, 1.0);
    return float4(col, cover);
}

half4 main(float2 p) {
    float px = mix(size.x, size.y, upright);
    float s = mix(p.x, p.y, upright) / px;
    float c = (mix(p.y, p.x, upright) - 0.5 * mix(size.y, size.x, upright)) / px;
    float env = pow(max(sin(PI * s), 0.0), 1.25);
    float r = 0.225 * env + 0.0005;
    float3 col = float3(0.0);

    float dist = abs(c);
    float halo = exp(-dist * 9.0) * env;
    col += float3(0.02, 0.05, 0.12) * halo * (1.0 + voice);

    if (dist < r * 1.22) {
        float turns = 1.55 + coil;
        // Hilos finos por fuera.
        float4 h = ribbon(s, c, r * 1.2, turns * 0.8, 3.0, 0.02, -phase * 0.6, -1.0, px);
        col += h.rgb * 0.16;
        // Atrás: cinta de afuera y de adentro, más apagadas.
        float4 b = ribbon(s, c, r, turns, 2.0, 0.40, phase, -1.0, px);
        col = col * (1.0 - b.a * 0.5) + b.rgb * 0.38;
        float4 bi = ribbon(s, c, r * 0.60, turns * 1.25, 2.0, 0.34, phase * 1.4 + 1.0, -1.0, px);
        col = col * (1.0 - bi.a * 0.5) + bi.rgb * 0.42;
    }

    // El haz y el destello que lo recorre.
    float ends = smoothstep(0.0, 0.35, s) * smoothstep(1.0, 0.65, s);
    float along = (s - sweepAt) * 7.0;
    float flash = sweep * exp(-along * along);
    float core = exp(-pow(dist * px / (1.0 + 3.2 * ends), 2.0));
    float glow = exp(-dist * 34.0) * (0.25 + 0.75 * ends);
    col += float3(0.9, 0.96, 1.0) * core * (0.35 + 0.9 * ends) + float3(0.20, 0.42, 0.85) * glow * (0.55 + 0.6 * voice);

    if (dist < r * 1.22) {
        float turns = 1.55 + coil;
        float4 fi = ribbon(s, c, r * 0.60, turns * 1.25, 2.0, 0.34, phase * 1.4 + 1.0, 1.0, px);
        col = col * (1.0 - fi.a * 0.55) + fi.rgb * 0.75;
        float4 f = ribbon(s, c, r, turns, 2.0, 0.40, phase, 1.0, px);
        col = col * (1.0 - f.a * 0.6) + f.rgb;
    }

    col += float3(0.75, 0.88, 1.0) * flash * (core + glow * 1.2) + col * flash * 1.5;
    col *= brightness * (1.0 + 0.55 * voice) * tint;
    // Los brillos fuertes tienden a blanco en vez de cortarse.
    col = 1.0 - exp(-col * 1.35);
    return half4(half3(col), 1.0);
}
"""

/**
 * El torbellino. [level] (0 a 1) es la voz del momento, propia o del piloto; se lee al dibujar.
 * En reposo se mueve apenas unos segundos y se congela; con [still] (moto en marcha), en el acto.
 */
@Composable
fun BrainView(
    mood: BrainMood,
    level: () -> Float,
    upright: Boolean,
    still: Boolean,
    modifier: Modifier = Modifier
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ShaderBrain(mood, level, upright, still, modifier)
    } else {
        // Android 12 o anterior no tiene este tipo de shader: imagen fija.
        Image(
            ImageBitmap.imageResource(if (upright) R.drawable.brain_landscape else R.drawable.brain_portrait),
            contentDescription = null, contentScale = ContentScale.FillBounds,
            modifier = modifier.graphicsLayer { alpha = lookOf(mood).brightness.coerceAtMost(1f) }
        )
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun ShaderBrain(
    mood: BrainMood,
    level: () -> Float,
    upright: Boolean,
    still: Boolean,
    modifier: Modifier
) {
    val shader = remember { RuntimeShader(BRAIN_SHADER) }
    val brush = remember(shader) { ShaderBrush(shader) }
    val anim = remember { BrainAnimation() }
    var frame by remember { mutableIntStateOf(0) }
    val currentLevel by rememberUpdatedState(level)

    LaunchedEffect(mood, still) {
        val look = lookOf(mood)
        val quiet = mood == BrainMood.Rest || mood == BrainMood.Error
        var last = 0L
        var quietFor = 0f
        while (true) {
            val now = withFrameNanos { it }
            val dt = if (last == 0L) 0.016f else ((now - last) / 1e9f).coerceAtMost(0.1f)
            last = now
            // Andando se queda quieto enseguida; detenido, respira unos segundos y también se detiene.
            val freeze = quiet && (still || quietFor > BREATHE_S)
            val settled = anim.step(look, currentLevel(), dt, frozen = freeze)
            quietFor += dt
            frame++
            when {
                // Un cuadro fijo: cero consumo y nada que atraiga la vista.
                freeze && settled && anim.spin < 0.01f -> return@LaunchedEffect
            }
        }
    }

    Canvas(modifier) {
        frame
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("upright", if (upright) 1f else 0f)
        shader.setFloatUniform("phase", anim.phase)
        shader.setFloatUniform("coil", anim.coil)
        shader.setFloatUniform("sweepAt", anim.sweepAt)
        shader.setFloatUniform("sweep", anim.sweep)
        shader.setFloatUniform("voice", anim.voice)
        shader.setFloatUniform("brightness", anim.brightness)
        shader.setFloatUniform("tint", anim.color[0], anim.color[1], anim.color[2])
        drawRect(brush)
    }
}

/** Valores que persiguen suavemente al estado pedido, para que un cambio nunca salte. */
private class BrainAnimation {
    var phase = 0f
    var sweepAt = 0f
    var sweep = 0f
    var voice = 0f
    var brightness = 0.62f
    var spin = 0f
    var coil = 0f
    val color = floatArrayOf(1f, 1f, 1f)

    /** Avanza [dt] segundos; true cuando ya llegó al estado. */
    fun step(look: MoodLook, level: Float, dt: Float, frozen: Boolean): Boolean {
        val k = 1f - exp(-dt * 6f)
        val spinTarget = if (frozen) 0f else look.spin
        spin += (spinTarget - spin) * (1f - exp(-dt * if (spinTarget > spin) SPIN_UP else SPIN_DOWN))
        // Se enrosca despacio: es un cambio de tensión, no un salto.
        coil += (look.coil - coil) * (1f - exp(-dt * 1.6f))
        sweep += (look.sweep - sweep) * k
        brightness += (look.brightness - brightness) * k
        for (i in 0..2) color[i] += (look.color[i] - color[i]) * k
        val target = level.coerceIn(0f, 1f) * look.voiceGain
        // Sube rápido con la voz y baja despacio.
        voice += (target - voice) * (1f - exp(-dt * if (target > voice) 18f else 7f))
        phase = (phase + (spin + voice * VOICE_SPIN) * dt) % PHASE_WRAP
        sweepAt = (sweepAt + dt * 0.75f).let { if (it > 1.3f) -0.3f else it }
        return abs(look.brightness - brightness) < 0.01f && voice < 0.01f && sweep < 0.01f
    }
}

/**
 * Prototipo de la pantalla única. Sin botones a la vista: tocar es hablar (o cortar), deslizar
 * cambia de tema y mantener apretado vuelve al menú.
 */
@Composable
fun BrainScreen(
    mood: BrainMood,
    level: () -> Float,
    caption: String,
    moving: Boolean,
    /** Giro inminente: el cerebro se achica y se atenúa para dejar lugar a la maniobra. */
    yielding: Boolean,
    demo: Boolean,
    onTalk: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
    readBattery: () -> Int = { -1 }
) {
    var demoStep by remember { mutableIntStateOf(0) }
    var time by remember { mutableStateOf("") }
    var battery by remember { mutableIntStateOf(readBattery()) }
    LaunchedEffect(Unit) {
        val format = SimpleDateFormat("HH:mm", Locale.getDefault())
        while (true) {
            time = format.format(Date())
            battery = readBattery()
            delay(15_000)
        }
    }
    LaunchedEffect(demo) {
        while (demo) {
            delay(DEMO_STEP_MS)
            demoStep++
        }
    }
    val moods = BrainMood.entries
    val demoIndex = demoStep % (moods.size + 1)
    val shownMood = if (demo) moods.getOrElse(demoIndex) { BrainMood.Rest } else mood
    val shownYield = if (demo) demoIndex == moods.size else yielding
    val shownCaption = if (!demo) caption else if (shownYield) "Giro cerca" else shownMood.label
    // En la muestra no hay voz: se imita su ritmo.
    val shownLevel: () -> Float = if (demo) ::fakeVoice else level

    val talk by rememberUpdatedState(onTalk)
    val menu by rememberUpdatedState(onMenu)
    val next by rememberUpdatedState(onNext)
    val previous by rememberUpdatedState(onPrevious)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) { detectTapGestures(onTap = { talk() }, onLongPress = { menu() }) }
            .pointerInput(Unit) {
                var dragged = 0f
                detectHorizontalDragGestures(
                    onDragStart = { dragged = 0f },
                    onDragEnd = {
                        // Deslizamiento largo: un roce del guante no cambia de tema.
                        if (abs(dragged) > size.width * 0.25f) if (dragged < 0) next() else previous()
                    }
                ) { _, amount -> dragged += amount }
            }
    ) {
        val landscape = maxWidth > maxHeight
        val density = LocalDensity.current
        val u = with(density) { (minOf(constraints.maxWidth, constraints.maxHeight) / 720f).toDp() }
        val shrink by androidx.compose.animation.core.animateFloatAsState(
            if (shownYield) 1f else 0f, androidx.compose.animation.core.tween(500), label = "ceder"
        )
        BrainView(
            mood = shownMood, level = shownLevel, upright = landscape, still = moving,
            modifier = Modifier
                .align(Alignment.Center)
                .then(if (landscape) Modifier.size(u * 729f, u * 720f) else Modifier.size(u * 720f, u * 814f))
                .graphicsLayer {
                    scaleX = 1f - 0.45f * shrink
                    scaleY = 1f - 0.45f * shrink
                    alpha = 1f - 0.55f * shrink
                }
        )

        val side = u * 80f
        val textColor = Color(0xFFD5DEE6)
        val font = with(density) { (u * 34f).toSp() }
        Text(time, color = textColor, fontSize = font, modifier = Modifier.align(Alignment.TopStart).padding(start = side, top = u * 60f))
        if (battery >= 0) {
            Text("$battery%", color = textColor, fontSize = font, modifier = Modifier.align(Alignment.TopEnd).padding(end = side, top = u * 60f))
        }
        Box(
            modifier = if (landscape) {
                Modifier.align(Alignment.CenterEnd).padding(end = side).width(u * 400f)
            } else {
                Modifier.align(Alignment.BottomCenter).padding(bottom = u * 200f).width(u * 600f)
            },
            contentAlignment = Alignment.Center
        ) {
            Text(
                shownCaption, color = Color.White, fontSize = with(density) { (u * 44f).toSp() }, maxLines = 2,
                lineHeight = with(density) { (u * 54f).toSp() },
                textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun fakeVoice(): Float {
    val t = (System.nanoTime() / 1_000_000L % 100_000L) / 1000f
    val syllable = abs(kotlin.math.sin(t * 8.3f)) * (0.6f + 0.4f * kotlin.math.sin(t * 2.9f))
    return if (kotlin.math.sin(t * 1.3f) > -0.6f) syllable.coerceIn(0f, 1f) else 0f
}

/** Lo que acelera el giro con la voz al máximo, en radianes por segundo. */
private const val VOICE_SPIN = 4.5f
/** Diez vueltas: todas las cintas (a 1, 1,4 y 0,6 veces) cierran justo ahí y no se nota el corte. */
private const val PHASE_WRAP = (10 * 2 * Math.PI).toFloat()
/** Qué tan rápido acelera y frena el giro (por segundo): frena despacio, como con inercia. */
private const val SPIN_UP = 6f
private const val SPIN_DOWN = 1.6f
private const val BREATHE_S = 12f
private const val DEMO_STEP_MS = 5_000L
