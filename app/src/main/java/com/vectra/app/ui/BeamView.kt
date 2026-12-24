package com.vectra.app.ui

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import kotlin.math.abs
import kotlin.math.exp

/** Qué está haciendo el copiloto. Cada estado se tiene que reconocer de reojo. */
enum class BrainMood { Rest, Listening, Thinking, Speaking, Error }

/** Cómo se ve cada estado. El color multiplica al del haz. */
private class MoodLook(
    /** Altura de las ondas sin voz; 0 es una línea de luz quieta. */
    val rise: Float,
    /** Cuánto las levanta la voz. */
    val voiceGain: Float,
    /** Qué tan rápido se mueven, en radianes por segundo. */
    val pace: Float,
    /** Luz que recorre el haz de punta a punta. */
    val sweep: Float,
    val brightness: Float,
    val color: FloatArray
)

private fun lookOf(mood: BrainMood) = when (mood) {
    BrainMood.Rest -> MoodLook(0f, 0f, 0.5f, 0f, 0.8f, floatArrayOf(1f, 1f, 1f))
    BrainMood.Listening -> MoodLook(0.42f, 0.58f, 1.5f, 0f, 1.05f, floatArrayOf(0.55f, 1.1f, 1.15f))
    BrainMood.Thinking -> MoodLook(0.38f, 0f, 2.6f, 1f, 1f, floatArrayOf(1.35f, 0.72f, 1.3f))
    BrainMood.Speaking -> MoodLook(0.5f, 0.5f, 2.0f, 0.35f, 1.2f, floatArrayOf(1.1f, 1.05f, 1.05f))
    BrainMood.Error -> MoodLook(0.3f, 0f, 0.8f, 0f, 1f, floatArrayOf(4.5f, 0.42f, 0.32f))
}

/** Alto que hay que reservar, en unidades del diseño. */
const val BEAM_HEIGHT = 200f

/**
 * Un horizonte de luz pegado al borde de abajo. En reposo es una línea; cuando hay algo para decir se
 * levantan ondas translúcidas con rayos que salen del borde. El fondo queda transparente.
 */
private const val BEAM_SHADER = """
uniform float2 size;
uniform float u;
uniform float phase;
uniform float rise;
uniform float sweepAt;
uniform float sweep;
uniform float voice;
uniform float brightness;
uniform float3 tint;
uniform float guest;
uniform float3 guestTone;

float3 hill(float x, float y, float c, float a, float w, float3 tone) {
    float d = (x - c) / w;
    float h = a * rise * exp(-d * d);
    // La pendiente engordaría el borde: se compensa para que la línea sea pareja.
    float slope = h * 2.0 * d / w * u / size.x;
    float dist = abs(h - y) / sqrt(1.0 + slope * slope);
    float seen = smoothstep(1.0, 10.0, h);
    float inside = smoothstep(-1.0, 1.0, h - y) * seen;
    float body = inside * (0.14 + 0.42 * exp(-(h - y) / (6.0 + 0.3 * h)));
    float edge = seen * (0.8 * exp(-dist / 1.3) + 0.22 * exp(-dist / 7.0));
    return tone * (body + edge);
}

float ray(float x, float y, float c, float lean, float spread) {
    float wide = (x - c) * size.x / u;
    float a = atan(wide, y + 14.0) - lean;
    return exp(-a * a / (spread * spread)) * exp(-y / 62.0);
}

half4 main(float2 p) {
    float x = p.x / size.x;
    float y = (size.y - p.y) / u;
    float middle = smoothstep(0.0, 0.42, x) * smoothstep(1.0, 0.58, x);

    float3 col = mix(float3(0.08, 0.42, 0.95), float3(0.55, 0.92, 1.0), middle) * exp(-y / 2.0) * (0.35 + 1.1 * middle);
    col += float3(0.05, 0.27, 0.50) * exp(-y / 14.0) * (0.10 + 0.75 * middle);

    if (rise > 0.005) {
        float s = 0.035;
        col += hill(x, y, 0.23 + s * sin(phase * 0.9), 52.0 + 8.0 * sin(phase * 1.7), 0.115, float3(0.10, 0.28, 0.95));
        col += hill(x, y, 0.60 + s * sin(phase * 0.7 + 2.0), 104.0 + 14.0 * sin(phase * 1.3 + 1.0), 0.105, float3(0.22, 0.42, 1.0));
        col += hill(x, y, 0.50 + s * sin(phase * 0.6 + 4.0), 46.0 + 9.0 * sin(phase * 2.1), 0.17, float3(0.30, 0.55, 0.95));
        col += hill(x, y, 0.35 + s * sin(phase * 0.8 + 1.0), 74.0 + 12.0 * sin(phase * 1.5 + 3.0), 0.095, float3(0.25, 0.80, 1.0));
        col += hill(x, y, 0.73 + s * sin(phase * 1.0 + 5.0), 74.0 + 11.0 * sin(phase * 1.9 + 2.0), 0.100, float3(0.52, 0.45, 1.0));
        float sway = 0.10 * sin(phase * 0.5);
        col += rise * (
            float3(0.10, 0.42, 0.62) * ray(x, y, 0.40, -0.42 + sway, 0.13)
            + float3(0.28, 0.30, 0.75) * ray(x, y, 0.55, 0.50 - sway, 0.11)
            + float3(0.10, 0.22, 0.60) * ray(x, y, 0.68, 0.95 + sway, 0.10)
            + float3(0.10, 0.22, 0.60) * ray(x, y, 0.28, -0.90 - sway, 0.10));
        // La base se funde en blanco donde se juntan las ondas.
        col += float3(0.55, 0.72, 1.0) * exp(-y / 7.0) * rise * (0.15 + 0.85 * middle);
    }

    float along = (x - sweepAt) * 8.0;
    float flash = sweep * exp(-along * along);
    col += float3(0.75, 0.88, 1.0) * flash * (exp(-y / 3.5) + 0.35 * exp(-y / 22.0)) + col * flash * 0.9;

    col *= brightness * (1.0 + 0.45 * voice) * tint;

    // Con ondas se retira: el color de cada estado se tiene que reconocer de reojo.
    float inner = guest * (1.0 - smoothstep(0.02, 0.3, rise));
    if (inner > 0.002) {
        // Lo que el haz tiene adentro: la misma luz, que en el medio crece y toma otro color. No tiene
        // bordes: se pierde hacia los costados y hacia arriba.
        float wide = (x - 0.5) * size.x / u / (130.0 + 150.0 * inner);
        float near = exp(-wide * wide);
        float light = max(col.r, max(col.g, col.b));
        col = mix(col, guestTone * light * 1.15, near * min(1.0, 1.6 * inner));
        col += guestTone * inner * near * (1.1 * exp(-y / 4.0) + 1.5 * exp(-y / (9.0 + 34.0 * inner)));
    }

    // Se apaga antes del borde de arriba, para que no se note dónde termina.
    col *= smoothstep(size.y / u, size.y / u * 0.6, y);
    col = 1.0 - exp(-col * 1.35);
    return half4(half3(col), max(col.r, max(col.g, col.b)));
}
"""

/**
 * El copiloto a la vista: siempre abajo y a todo el ancho. [level] (0 a 1) es la voz del momento,
 * propia o del piloto; se lee al dibujar. En reposo queda fijo y no gasta. [unit] son los píxeles de
 * una unidad del diseño. [guest] (0 a 1) es cuánta luz de color [guestColor] lleva adentro: la de una
 * tarjeta que está entrando, saliendo o guardada. También se leen al dibujar.
 */
@Composable
fun BeamView(
    mood: BrainMood, level: () -> Float, unit: Float, guest: () -> Float, guestColor: () -> Color,
    modifier: Modifier = Modifier
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ShaderBeam(mood, level, unit, guest, guestColor, modifier)
    } else {
        // Android 12 o anterior no tiene este tipo de shader: un resplandor fijo del color del estado.
        val c = lookOf(mood).color
        val tone = Color((0.2f * c[0]).coerceAtMost(1f), (0.6f * c[1]).coerceAtMost(1f), c[2].coerceAtMost(1f))
        Box(modifier.background(Brush.verticalGradient(0.75f to Color.Transparent, 1f to tone)).drawBehind {
            val reach = (60f + 200f * guest()) * unit
            val from = Offset(size.width / 2f, size.height)
            drawCircle(Brush.radialGradient(listOf(guestColor().copy(alpha = guest()), Color.Transparent), from, reach), reach, from)
        })
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun ShaderBeam(
    mood: BrainMood, level: () -> Float, unit: Float, guest: () -> Float, guestColor: () -> Color, modifier: Modifier
) {
    val shader = remember { RuntimeShader(BEAM_SHADER) }
    val brush = remember(shader) { ShaderBrush(shader) }
    val anim = remember { BeamAnimation() }
    var frame by remember { mutableIntStateOf(0) }
    val currentLevel by rememberUpdatedState(level)

    LaunchedEffect(mood) {
        val look = lookOf(mood)
        var last = 0L
        while (true) {
            val now = withFrameNanos { it }
            val dt = if (last == 0L) 0.016f else ((now - last) / 1e9f).coerceAtMost(0.1f)
            last = now
            val settled = anim.step(look, currentLevel(), dt)
            frame++
            // La línea quieta es un cuadro fijo: cero consumo y nada que atraiga la vista.
            if (mood == BrainMood.Rest && settled) return@LaunchedEffect
        }
    }

    Canvas(modifier) {
        frame
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("u", unit)
        shader.setFloatUniform("phase", anim.phase)
        shader.setFloatUniform("rise", anim.rise)
        shader.setFloatUniform("sweepAt", anim.sweepAt)
        shader.setFloatUniform("sweep", anim.sweep)
        shader.setFloatUniform("voice", anim.voice)
        shader.setFloatUniform("brightness", anim.brightness)
        shader.setFloatUniform("tint", anim.color[0], anim.color[1], anim.color[2])
        val inside = guestColor()
        shader.setFloatUniform("guest", guest())
        shader.setFloatUniform("guestTone", inside.red, inside.green, inside.blue)
        drawRect(brush)
    }
}

/** Valores que persiguen suavemente al estado pedido, para que un cambio nunca salte. */
private class BeamAnimation {
    var phase = 0f
    var rise = 0f
    var sweepAt = -0.3f
    var sweep = 0f
    var voice = 0f
    var brightness = 0.8f
    val color = floatArrayOf(1f, 1f, 1f)

    /** Avanza [dt] segundos; true cuando ya llegó al estado. */
    fun step(look: MoodLook, level: Float, dt: Float): Boolean {
        val k = 1f - exp(-dt * 5f)
        val target = level.coerceIn(0f, 1f)
        // Sube rápido con la voz y baja despacio.
        voice += ((if (look.voiceGain > 0f) target else 0f) - voice) * (1f - exp(-dt * if (target > voice) 16f else 6f))
        val height = look.rise + look.voiceGain * voice
        rise += (height - rise) * (1f - exp(-dt * if (height > rise) 12f else 3f))
        sweep += (look.sweep - sweep) * k
        brightness += (look.brightness - brightness) * k
        for (i in 0..2) color[i] += (look.color[i] - color[i]) * k
        phase = (phase + (look.pace + voice * 2.5f) * dt) % PHASE_WRAP
        sweepAt = (sweepAt + dt * 0.8f).let { if (it > 1.3f) -0.3f else it }
        val still = rise < 0.004f && voice < 0.01f && sweep < 0.01f && abs(look.brightness - brightness) < 0.01f
        if (still && look.rise == 0f) rise = 0f
        return still
    }
}

/** Todas las velocidades son décimas de vuelta: acá coinciden y no se nota el corte. */
private const val PHASE_WRAP = (20 * Math.PI).toFloat()
