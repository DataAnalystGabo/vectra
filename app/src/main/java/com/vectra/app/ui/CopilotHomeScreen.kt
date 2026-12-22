package com.vectra.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.vectra.app.R
import com.vectra.app.admin.DockApp
import com.vectra.app.audio.AudioHelperState
import com.vectra.app.audio.BluetoothAudioState
import com.vectra.app.ui.theme.VectraTheme
import com.vectra.app.voice.VoiceCommandState
import com.vectra.app.voice.VoiceRecognitionStatus
import com.vectra.app.voice.VoskEngineState
import com.vectra.app.voice.VoskModelState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay

private enum class CopilotWaveMode {
    Idle,
    Listening,
    Speaking
}

internal val VectraTeal = Color(0xFF5EC4CA)
internal val VectraRed = Color(0xFFD2544F)
internal val HudFont = FontFamily(Font(R.font.rajdhani_medium))

/** Rectángulo en las medidas del diseño. */
private class Zone(val left: Float, val top: Float, val right: Float, val bottom: Float)

/**
 * Dónde va cada parte viva sobre la imagen del diseño (diseno/), medido sobre esa imagen
 * llevada a 720 x 1600 (vertical) o 1600 x 720 (horizontal).
 */
private class HomeSpec(
    val width: Float,
    val height: Float,
    @DrawableRes val background: Int,
    /** Geometrías chicas de los iconos, separadas del fondo para poder moverlas. */
    @DrawableRes val fx: Int,
    val fxPieces: List<FxPiece>,
    /** Hora, señal y batería, alineadas a la derecha. */
    val status: Zone,
    val clockFont: Float,
    val barsWidth: Float,
    val barsHeight: Float,
    val batteryWidth: Float,
    val batteryHeight: Float,
    val percentFont: Float,
    /** En vertical el porcentaje va dentro de la batería; en horizontal, al lado. */
    val percentInside: Boolean,
    val settings: Zone,
    /** Panel de voz completo (zona de toque). */
    val voice: Zone,
    /** Entre los corchetes del panel de voz. */
    val wave: Zone,
    val label: Zone,
    /** Maps, Música, WhatsApp, Teléfono: el mismo orden que el tablero. */
    val tiles: List<Zone>
) {
    val statusStyle = StatusStyle(
        clockFont, barsWidth, barsHeight, batteryWidth, batteryHeight, percentFont, percentInside
    )
}

/** Medidas de la hora, la señal y la batería, en unidades del diseño. */
internal class StatusStyle(
    val clockFont: Float,
    val barsWidth: Float,
    val barsHeight: Float,
    val batteryWidth: Float,
    val batteryHeight: Float,
    val percentFont: Float,
    /** En vertical el porcentaje va dentro de la batería; en horizontal, al lado. */
    val percentInside: Boolean
)

/**
 * Una geometría de [HomeSpec.fx]: su recorte, su centro y cómo se mueve dentro del ciclo.
 * En reposo queda exactamente como en el diseño. Lista generada desde las imágenes de diseno/.
 */
private class FxPiece(
    val x: Int, val y: Int, val w: Int, val h: Int,
    val cx: Float, val cy: Float,
    /** Segundo del ciclo en que arranca y cuánto dura cada pasada. */
    val delay: Float, val span: Float, val repeat: Int,
    /** Da una vuelta completa, como los signos más de la pantalla de arranque. */
    val spin: Boolean,
    /** Cuánto se corre y cuánto se apaga en el punto medio de la pasada. */
    val dx: Float, val dy: Float, val fade: Float
)

/** Un ciclo: unos segundos de movimiento escalonado entre los cuatro iconos y un descanso. */
private const val FX_ACTIVE_S = 3.2f
private const val FX_REST_MS = 3800L

private val PortraitFx = listOf(
    FxPiece(140, 1024, 33, 33, 156.2f, 1040.1f, delay = 0.00f, span = 1.40f, repeat = 1, spin = true, dx = 0.0f, dy = 0.0f, fade = 0.00f),
    FxPiece(229, 1024, 33, 33, 245.8f, 1040.4f, delay = 0.00f, span = 1.40f, repeat = 1, spin = true, dx = 0.0f, dy = 0.0f, fade = 0.00f),
    FxPiece(184, 1063, 33, 33, 201.0f, 1079.8f, delay = 0.50f, span = 1.40f, repeat = 1, spin = true, dx = 0.0f, dy = 0.0f, fade = 0.00f),
    FxPiece(220, 1008, 13, 14, 226.5f, 1015.0f, delay = 0.20f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.80f),
    FxPiece(151, 990, 17, 18, 159.5f, 998.8f, delay = 0.30f, span = 0.80f, repeat = 1, spin = false, dx = -2.5f, dy = -2.5f, fade = 0.50f),
    FxPiece(233, 990, 18, 17, 242.0f, 998.5f, delay = 0.30f, span = 0.80f, repeat = 1, spin = false, dx = 2.5f, dy = -2.5f, fade = 0.50f),
    FxPiece(151, 1073, 17, 17, 159.5f, 1081.2f, delay = 0.30f, span = 0.80f, repeat = 1, spin = false, dx = -2.5f, dy = 2.5f, fade = 0.50f),
    FxPiece(233, 1073, 18, 17, 242.0f, 1081.5f, delay = 0.30f, span = 0.80f, repeat = 1, spin = false, dx = 2.5f, dy = 2.5f, fade = 0.50f),
    FxPiece(489, 1003, 17, 7, 497.5f, 1006.5f, delay = 0.50f, span = 0.45f, repeat = 2, spin = false, dx = 0.0f, dy = -6.0f, fade = 0.00f),
    FxPiece(508, 1027, 16, 7, 516.1f, 1030.4f, delay = 0.70f, span = 0.45f, repeat = 2, spin = false, dx = 0.0f, dy = -6.0f, fade = 0.00f),
    FxPiece(532, 987, 17, 7, 540.0f, 990.8f, delay = 0.60f, span = 0.45f, repeat = 2, spin = false, dx = 0.0f, dy = -6.0f, fade = 0.00f),
    FxPiece(532, 1082, 16, 8, 540.0f, 1086.0f, delay = 0.90f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.70f),
    FxPiece(551, 1082, 16, 8, 558.8f, 1086.0f, delay = 1.00f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.70f),
    FxPiece(151, 1299, 18, 17, 160.0f, 1307.9f, delay = 1.20f, span = 0.50f, repeat = 2, spin = false, dx = -2.5f, dy = -2.5f, fade = 0.60f),
    FxPiece(233, 1377, 18, 18, 242.0f, 1385.6f, delay = 1.20f, span = 0.50f, repeat = 2, spin = false, dx = 2.5f, dy = 2.5f, fade = 0.60f),
    FxPiece(520, 1333, 14, 15, 544.8f, 1321.5f, delay = 1.60f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.75f),
    FxPiece(522, 1320, 24, 23, 544.8f, 1321.5f, delay = 1.74f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.75f),
    FxPiece(522, 1307, 36, 36, 544.8f, 1321.5f, delay = 1.88f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.75f),
    FxPiece(522, 1295, 48, 47, 544.8f, 1321.5f, delay = 2.02f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.75f),
    FxPiece(496, 1295, 12, 12, 501.9f, 1300.9f, delay = 1.70f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.60f),
    FxPiece(557, 1356, 13, 13, 563.4f, 1362.5f, delay = 1.80f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.60f),
    FxPiece(473, 1359, 32, 32, 488.8f, 1375.2f, delay = 1.90f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.60f),
)
private val LandscapeFx = listOf(
    FxPiece(222, 258, 31, 31, 238.0f, 273.6f, delay = 0.00f, span = 1.40f, repeat = 1, spin = true, dx = 0.0f, dy = 0.0f, fade = 0.00f),
    FxPiece(301, 258, 31, 31, 316.2f, 273.7f, delay = 0.00f, span = 1.40f, repeat = 1, spin = true, dx = 0.0f, dy = 0.0f, fade = 0.00f),
    FxPiece(261, 293, 31, 31, 276.8f, 308.7f, delay = 0.50f, span = 1.40f, repeat = 1, spin = true, dx = 0.0f, dy = 0.0f, fade = 0.00f),
    FxPiece(294, 246, 12, 12, 299.1f, 252.5f, delay = 0.20f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.80f),
    FxPiece(233, 230, 16, 15, 240.4f, 238.3f, delay = 0.30f, span = 0.80f, repeat = 1, spin = false, dx = -2.2f, dy = -2.2f, fade = 0.50f),
    FxPiece(306, 230, 15, 15, 312.6f, 238.1f, delay = 0.30f, span = 0.80f, repeat = 1, spin = false, dx = 2.2f, dy = -2.2f, fade = 0.50f),
    FxPiece(233, 302, 16, 16, 240.4f, 310.5f, delay = 0.30f, span = 0.80f, repeat = 1, spin = false, dx = -2.2f, dy = 2.2f, fade = 0.50f),
    FxPiece(305, 303, 15, 14, 312.6f, 310.7f, delay = 0.30f, span = 0.80f, repeat = 1, spin = false, dx = 2.2f, dy = 2.2f, fade = 0.50f),
    FxPiece(251, 472, 15, 7, 258.9f, 475.9f, delay = 0.50f, span = 0.45f, repeat = 2, spin = false, dx = 0.0f, dy = -5.2f, fade = 0.00f),
    FxPiece(268, 493, 14, 8, 275.1f, 496.7f, delay = 0.70f, span = 0.45f, repeat = 2, spin = false, dx = 0.0f, dy = -5.2f, fade = 0.00f),
    FxPiece(288, 459, 15, 6, 295.9f, 462.2f, delay = 0.60f, span = 0.45f, repeat = 2, spin = false, dx = 0.0f, dy = -5.2f, fade = 0.00f),
    FxPiece(289, 542, 14, 7, 295.9f, 545.1f, delay = 0.90f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.70f),
    FxPiece(305, 542, 15, 7, 312.2f, 545.1f, delay = 1.00f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.70f),
    FxPiece(1301, 233, 14, 14, 1308.5f, 239.9f, delay = 1.20f, span = 0.50f, repeat = 2, spin = false, dx = -2.1f, dy = -2.1f, fade = 0.60f),
    FxPiece(1371, 300, 15, 15, 1379.0f, 306.7f, delay = 1.20f, span = 0.50f, repeat = 2, spin = false, dx = 2.1f, dy = 2.1f, fade = 0.60f),
    FxPiece(1344, 491, 13, 14, 1366.3f, 480.8f, delay = 1.60f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.75f),
    FxPiece(1346, 480, 21, 21, 1366.3f, 480.8f, delay = 1.74f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.75f),
    FxPiece(1346, 470, 32, 31, 1366.3f, 480.8f, delay = 1.88f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.75f),
    FxPiece(1346, 460, 42, 41, 1366.3f, 480.8f, delay = 2.02f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.75f),
    FxPiece(1325, 460, 9, 9, 1329.0f, 462.9f, delay = 1.70f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.60f),
    FxPiece(1377, 512, 11, 10, 1382.5f, 516.5f, delay = 1.80f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.60f),
    FxPiece(1304, 515, 27, 27, 1317.5f, 527.6f, delay = 1.90f, span = 0.50f, repeat = 2, spin = false, dx = 0.0f, dy = 0.0f, fade = 0.60f),
)

private val PortraitSpec = HomeSpec(
    width = 720f, height = 1600f, background = R.drawable.home_bg_portrait,
    fx = R.drawable.home_fx_portrait, fxPieces = PortraitFx,
    status = Zone(380f, 122f, 662f, 166f),
    clockFont = 42f, barsWidth = 43f, barsHeight = 33f,
    batteryWidth = 68f, batteryHeight = 34f, percentFont = 25f, percentInside = true,
    settings = Zone(531f, 200f, 662f, 303f),
    voice = Zone(59f, 411f, 662f, 799f),
    wave = Zone(95f, 507f, 625f, 716f),
    label = Zone(95f, 728f, 625f, 774f),
    tiles = listOf(
        Zone(59f, 928f, 344f, 1202f), Zone(377f, 928f, 662f, 1202f),
        Zone(59f, 1235f, 344f, 1510f), Zone(377f, 1235f, 662f, 1510f)
    )
)

private val LandscapeSpec = HomeSpec(
    width = 1600f, height = 720f, background = R.drawable.home_bg_landscape,
    fx = R.drawable.home_fx_landscape, fxPieces = LandscapeFx,
    status = Zone(1080f, 89f, 1395f, 133f),
    clockFont = 38f, barsWidth = 35f, barsHeight = 27f,
    batteryWidth = 47f, batteryHeight = 24f, percentFont = 38f, percentInside = false,
    settings = Zone(1404f, 62f, 1520f, 160f),
    voice = Zone(472f, 198f, 1148f, 623f),
    wave = Zone(519f, 297f, 1101f, 526f),
    label = Zone(519f, 549f, 1101f, 595f),
    tiles = listOf(
        Zone(116f, 198f, 438f, 393f), Zone(116f, 429f, 438f, 623f),
        Zone(1183f, 198f, 1504f, 393f), Zone(1183f, 429f, 1504f, 623f)
    )
)

/** Ubica un elemento en su [Zone]; [u] son los píxeles que mide una unidad del diseño. */
private fun Modifier.zone(z: Zone, u: Float, density: Density): Modifier = with(density) {
    offset { IntOffset((z.left * u).roundToInt(), (z.top * u).roundToInt()) }
        .size(((z.right - z.left) * u).toDp(), ((z.bottom - z.top) * u).toDp())
}

internal fun hudTextStyle(size: TextUnit) = TextStyle(
    fontFamily = HudFont,
    fontSize = size,
    lineHeight = size,
    platformStyle = PlatformTextStyle(includeFontPadding = false),
    lineHeightStyle = LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Center,
        trim = LineHeightStyle.Trim.Both
    )
)

// Tablas trigonométricas y de envolvente precalculadas una sola vez (0 pow() por frame en Helio P35)
private const val WAVE_STEPS = 84
private val WAVE_T_TABLE = FloatArray(WAVE_STEPS + 1) { i ->
    i / WAVE_STEPS.toFloat()
}
private val WAVE_ENVELOPE_TABLE = FloatArray(WAVE_STEPS + 1) { i ->
    val t = i / WAVE_STEPS.toFloat()
    sin(PI * t).pow(1.7).toFloat()
}

@Composable
fun CopilotHomeScreen(
    voiceState: VoiceCommandState,
    audioState: AudioHelperState,
    bluetoothState: BluetoothAudioState,
    voskModelState: VoskModelState,
    voskEngineState: VoskEngineState,
    isMusicPlaying: Boolean,
    onWaveClick: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    dockApps: List<DockApp> = emptyList(),
    onLaunchApp: (DockApp) -> Unit = {},
    readBattery: () -> Int = { -1 },
    readSignal: () -> Int = { -1 },
    readBrightness: () -> Int = { 50 },
    onStepBrightness: (Int) -> Int = { 50 },
    onOpenRide: () -> Unit = {}
) {
    val waveMode = when {
        audioState.isSpeaking -> CopilotWaveMode.Speaking
        voiceState.isListening || bluetoothState.isScoConnecting -> CopilotWaveMode.Listening
        else -> CopilotWaveMode.Idle
    }

    val liveSignalLevel = when (waveMode) {
        CopilotWaveMode.Idle -> 0f
        CopilotWaveMode.Listening -> {
            if (bluetoothState.isScoConnecting ||
                voiceState.status is VoiceRecognitionStatus.Preparing ||
                voiceState.status is VoiceRecognitionStatus.Processing
            ) {
                0.20f
            } else {
                (0.28f + (voiceState.audioLevel * 0.72f)).coerceIn(0.28f, 1f)
            }
        }
        CopilotWaveMode.Speaking -> {
            (0.14f + (audioState.speechAmplitude * 0.86f)).coerceIn(0.14f, 1f)
        }
    }

    val isActionInProgress = audioState.isSpeaking ||
        bluetoothState.isScoConnecting ||
        voiceState.isListening ||
        voskModelState is VoskModelState.Downloading ||
        voskModelState is VoskModelState.Extracting ||
        voskEngineState is VoskEngineState.LoadingModel

    val voiceStatus = voiceState.status
    val singleLineStatus: String
    val statusCategoryKey: Int
    when {
        audioState.isSpeaking -> {
            statusCategoryKey = 1
            singleLineStatus = "Hablando..."
        }
        bluetoothState.isScoConnecting -> {
            statusCategoryKey = 2
            singleLineStatus = "Abriendo micrófono del casco..."
        }
        voiceStatus is VoiceRecognitionStatus.Preparing -> {
            statusCategoryKey = 3
            singleLineStatus = "Preparando micrófono..."
        }
        voiceStatus is VoiceRecognitionStatus.Processing -> {
            statusCategoryKey = 4
            singleLineStatus = "Procesando..."
        }
        voiceStatus is VoiceRecognitionStatus.Listening -> {
            statusCategoryKey = 5
            singleLineStatus = when {
                voiceState.partialText.isNotBlank() -> voiceState.partialText
                bluetoothState.isScoActive -> "Escuchando desde el casco..."
                else -> "Escuchando..."
            }
        }
        voskModelState is VoskModelState.Downloading -> {
            statusCategoryKey = 6
            singleLineStatus = "Descargando motor offline (${voskModelState.progressPercent}%)..."
        }
        voskModelState is VoskModelState.Extracting -> {
            statusCategoryKey = 7
            singleLineStatus = "Preparando motor offline..."
        }
        voskEngineState is VoskEngineState.LoadingModel -> {
            statusCategoryKey = 8
            singleLineStatus = "Cargando motor offline..."
        }
        voiceStatus is VoiceRecognitionStatus.Error -> {
            statusCategoryKey = 9
            singleLineStatus = voiceStatus.message
        }
        bluetoothState.isIntercomConnected -> {
            statusCategoryKey = 10
            singleLineStatus = "VOZ"
        }
        else -> {
            statusCategoryKey = 12
            singleLineStatus = "SIN CASCO"
        }
    }
    val isRestLabel = statusCategoryKey >= 10

    val isErrorCaption = (waveMode == CopilotWaveMode.Idle) &&
        (voiceStatus is VoiceRecognitionStatus.Error)

    val statusBaseColor by animateColorAsState(
        targetValue = when {
            isErrorCaption -> Color(0xFFEC6A64)
            waveMode != CopilotWaveMode.Idle -> VectraTeal
            isActionInProgress -> Color(0xFF4A979C)
            else -> Color(0xFF5BB8BE)
        },
        animationSpec = tween(durationMillis = 280),
        label = "statusBaseColor"
    )

    // La pantalla es la imagen del diseño con las partes vivas dibujadas encima. Todo se ubica
    // en las medidas del diseño y se escala entero, así nada se mueve entre estados.
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        val spec = if (maxWidth > maxHeight) LandscapeSpec else PortraitSpec
        val density = LocalDensity.current
        val u = minOf(constraints.maxWidth / spec.width, constraints.maxHeight / spec.height)
        val corner = with(density) { (22f * u).toDp() }

        Box(
            modifier = Modifier.size(
                with(density) { (spec.width * u).toDp() },
                with(density) { (spec.height * u).toDp() }
            )
        ) {
            Image(
                painter = painterResource(spec.background),
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize()
            )

            IconFxLayer(spec = spec, u = u, modifier = Modifier.fillMaxSize())

            StatusCluster(
                spec = spec.statusStyle,
                u = u,
                readBattery = readBattery,
                readSignal = readSignal,
                modifier = Modifier
                    .zone(spec.status, u, density)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClickLabel = "Abrir el tablero de ruta",
                        onClick = onOpenRide
                    )
            )

            // Corchetes del panel de voz.
            Spacer(
                modifier = Modifier
                    .zone(spec.wave, u, density)
                    .drawBehind {
                        val d = 16f * u
                        val stroke = Stroke(width = 2.4f * u, cap = StrokeCap.Square)
                        val left = Path().apply {
                            moveTo(d, 0f); lineTo(0f, d * 1.1f)
                            lineTo(0f, size.height - d * 1.1f); lineTo(d, size.height)
                        }
                        val right = Path().apply {
                            moveTo(size.width - d, 0f); lineTo(size.width, d * 1.1f)
                            lineTo(size.width, size.height - d * 1.1f); lineTo(size.width - d, size.height)
                        }
                        drawPath(left, VectraTeal, style = stroke)
                        drawPath(right, VectraTeal, style = stroke)
                    }
            )

            SoundWaveVisualizer(
                mode = waveMode,
                audioLevel = liveSignalLevel,
                modifier = Modifier.zone(spec.wave, u, density)
            )

            AiShimmerStatusLine(
                text = singleLineStatus,
                statusCategoryKey = statusCategoryKey,
                baseColor = statusBaseColor,
                isContinuousShimmer = isActionInProgress,
                textStyle = hudTextStyle(with(density) { ((if (isRestLabel) 38f else 27f) * u).toSp() }),
                modifier = Modifier.zone(spec.label, u, density)
            )

            // Todo el panel de voz es el botón, para acertarle con guantes.
            Box(
                modifier = Modifier
                    .zone(spec.voice, u, density)
                    .clip(CutCornerShape(corner))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Button,
                        onClickLabel = if (waveMode == CopilotWaveMode.Listening) {
                            "Detener escucha"
                        } else {
                            "Activar copiloto de voz"
                        },
                        onClick = onWaveClick
                    )
            )

            spec.tiles.forEachIndexed { index, tile ->
                val app = dockApps.getOrNull(index)
                val enabled = app?.installed == true
                Box(
                    modifier = Modifier
                        .zone(tile, u, density)
                        .clip(CutCornerShape(corner))
                        // Una app sin instalar queda apagada.
                        .background(if (app != null && !enabled) Color.Black.copy(alpha = 0.62f) else Color.Transparent)
                        .clickable(enabled = enabled, role = Role.Button) { app?.let(onLaunchApp) }
                        .semantics { contentDescription = app?.label ?: "" }
                )
            }

            Box(
                modifier = Modifier
                    .zone(spec.settings, u, density)
                    .clip(CutCornerShape(corner / 2))
                    .clickable(role = Role.Button, onClick = onOpenSettings)
                    .semantics { contentDescription = "Configuración" }
            )
        }
    }
}

/**
 * Línea única de estado en caja de alto fijo con reflejo estilo chat de IA ejecutado 100% en
 * la fase de Draw (GPU / BlendMode.SrcAtop):
 * - Cero recomposiciones por frame y cero re-mediciones de texto durante el barrido.
 * - Sin `AnimatedContent` ni `SizeTransform`, evitando reajustes de caja o saltos al hablar.
 * - Un único `Brush` preasignado en memoria trasladado por `Canvas.translate`.
 */
@Composable
private fun AiShimmerStatusLine(
    text: String,
    statusCategoryKey: Int,
    baseColor: Color,
    isContinuousShimmer: Boolean,
    textStyle: TextStyle,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val bandWidthPx = with(density) { 128.dp.toPx() }

    val shimmerBrush = remember(bandWidthPx) {
        Brush.linearGradient(
            colorStops = arrayOf(
                0.00f to Color.White.copy(alpha = 0f),
                0.24f to Color.White.copy(alpha = 0.14f),
                0.50f to Color.White.copy(alpha = 0.94f),
                0.76f to Color.White.copy(alpha = 0.14f),
                1.00f to Color.White.copy(alpha = 0f)
            ),
            start = Offset.Zero,
            end = Offset(bandWidthPx, 0f),
            tileMode = TileMode.Clamp
        )
    }

    val transitionToken = if (isContinuousShimmer) {
        statusCategoryKey
    } else {
        (statusCategoryKey * 31) + text.hashCode()
    }

    // Estados leídos EXCLUSIVAMENTE en fase Draw (graphicsLayer y drawWithContent)
    var shimmerProgress by remember { mutableFloatStateOf(-1f) }
    var revealAlpha by remember { mutableFloatStateOf(1f) }
    var lastTransitionToken by remember { mutableIntStateOf(transitionToken) }
    var oneShotTrigger by remember { mutableIntStateOf(0) }

    // Detecta cambios discretos de estado (sin dispararse en cada palabra parcial de voz)
    LaunchedEffect(transitionToken) {
        if (transitionToken != lastTransitionToken) {
            lastTransitionToken = transitionToken
            if (!isContinuousShimmer) {
                oneShotTrigger++
            }
            // Fade rápido en Draw (sin desplazar layout ni re-medir cajas)
            var startNanos = 0L
            val fadeDurationNanos = 170_000_000L
            revealAlpha = 0.42f
            while (revealAlpha < 1f) {
                withFrameNanos { frameNanos ->
                    if (startNanos == 0L) startNanos = frameNanos
                    val fraction = ((frameNanos - startNanos).toFloat() / fadeDurationNanos)
                        .coerceIn(0f, 1f)
                    revealAlpha = 0.42f + (0.58f * fraction)
                }
            }
        }
    }

    // Bucle VSYNC continuo durante acciones en curso (no se reinicia cuando cambia partialText)
    LaunchedEffect(isContinuousShimmer) {
        if (!isContinuousShimmer) return@LaunchedEffect
        val sweepNanos = 1_120_000_000L
        val pauseNanos = 180_000_000L
        val cycleNanos = sweepNanos + pauseNanos
        var startNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                if (startNanos == 0L) startNanos = frameNanos
                val elapsedInCycle = (frameNanos - startNanos) % cycleNanos
                shimmerProgress = if (elapsedInCycle <= sweepNanos) {
                    elapsedInCycle.toFloat() / sweepNanos.toFloat()
                } else {
                    -1f
                }
            }
        }
    }

    // Destello único de izquierda a derecha cuando el texto cambia hacia un estado de reposo
    LaunchedEffect(isContinuousShimmer, oneShotTrigger) {
        if (isContinuousShimmer) return@LaunchedEffect
        if (oneShotTrigger == 0) {
            shimmerProgress = -1f
            return@LaunchedEffect
        }
        val sweepNanos = 680_000_000L
        var startNanos = 0L
        var finished = false
        while (!finished) {
            withFrameNanos { frameNanos ->
                if (startNanos == 0L) startNanos = frameNanos
                val t = ((frameNanos - startNanos).toFloat() / sweepNanos)
                    .coerceIn(0f, 1f)
                // Ease-out cúbico suave
                val inv = 1f - t
                shimmerProgress = 1f - (inv * inv * inv)
                if (t >= 1f) {
                    finished = true
                }
            }
        }
        shimmerProgress = -1f
    }

    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = textStyle,
            color = baseColor,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .graphicsLayer {
                    compositingStrategy = CompositingStrategy.Offscreen
                    alpha = revealAlpha
                }
                .drawWithContent {
                    drawContent()
                    val progress = shimmerProgress
                    if (progress in 0f..1f && size.width > 0f) {
                        val xOffset = -bandWidthPx + (progress * (size.width + bandWidthPx))
                        translate(left = xOffset) {
                            drawRect(
                                brush = shimmerBrush,
                                size = Size(bandWidthPx, size.height),
                                blendMode = BlendMode.SrcAtop
                            )
                        }
                    }
                }
        )
    }
}

private class CachedWaveResources {
    val path1 = Path()
    val path2 = Path()
    val path3 = Path()
    val path4 = Path()

    var cachedWidth = -1f
    var cachedHeight = -1f
    var cachedPrimary = Color.Unspecified
    var cachedSecondary = Color.Unspecified
    var cachedIsActive = false

    var glowBrush: Brush? = null
    var brushMain: Brush? = null
    var brushGlow: Brush? = null
    var brushSecondary: Brush? = null
    var brushBack: Brush? = null
}

/**
 * Visualizador de ondas de sonido sobre fondo negro en caja rígida de alto fijo.
 * - Reutiliza `Path` con `rewind()`, trazos `Stroke` y `Brush` en `drawWithCache`
 *   (0 asignaciones por frame en estado estacionario).
 * - En [CopilotWaveMode.Idle] permanece completamente quieto (0 consumo de CPU/GPU).
 */
@Composable
private fun SoundWaveVisualizer(
    mode: CopilotWaveMode,
    audioLevel: Float,
    modifier: Modifier = Modifier
) {
    val isActive = mode != CopilotWaveMode.Idle

    val targetAmplitude = if (isActive) {
        audioLevel.coerceIn(0.14f, 1f)
    } else {
        0.10f
    }

    val animatedAmplitude by animateFloatAsState(
        targetValue = targetAmplitude,
        animationSpec = if (isActive) {
            spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMedium
            )
        } else {
            tween(durationMillis = 420)
        },
        label = "waveAmplitude"
    )

    val primaryColor by animateColorAsState(
        targetValue = when (mode) {
            CopilotWaveMode.Idle -> VectraTeal
            CopilotWaveMode.Listening -> VectraTeal
            CopilotWaveMode.Speaking -> Color(0xFF8DE6EB)
        },
        animationSpec = tween(durationMillis = 320),
        label = "wavePrimaryColor"
    )

    val secondaryColor by animateColorAsState(
        targetValue = when (mode) {
            CopilotWaveMode.Idle -> VectraRed
            CopilotWaveMode.Listening -> VectraRed
            CopilotWaveMode.Speaking -> VectraRed
        },
        animationSpec = tween(durationMillis = 320),
        label = "waveSecondaryColor"
    )

    var phase by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(isActive, mode) {
        if (!isActive) return@LaunchedEffect
        var lastNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastNanos != 0L) {
                    val deltaSec = ((frameNanos - lastNanos) / 1_000_000_000f).coerceAtMost(0.05f)
                    val baseSpeed = when (mode) {
                        CopilotWaveMode.Speaking -> 5.6f
                        CopilotWaveMode.Listening -> 4.2f
                        CopilotWaveMode.Idle -> 0f
                    }
                    val speed = baseSpeed + (animatedAmplitude * 3.4f)
                    phase = (phase + (deltaSec * speed)) % (2f * PI.toFloat() * 100f)
                }
                lastNanos = frameNanos
            }
        }
    }

    val resources = remember { CachedWaveResources() }

    Box(
        modifier = modifier.drawWithCache {
            val strokeBack = Stroke(
                width = 6.dp.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
            val strokeSecondary = Stroke(
                width = 2.6.dp.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
            val strokeGlow = Stroke(
                width = 9.dp.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
            val strokeMain = Stroke(
                width = 2.6.dp.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )

            onDrawBehind {
                val width = size.width
                val height = size.height
                if (width <= 0f || height <= 0f) return@onDrawBehind

                val centerY = height * 0.5f
                val currentPrimary = primaryColor
                val currentSecondary = secondaryColor
                val glowRadius = minOf(width * 0.42f, height * 0.48f)

                // Solo reconstruye los Brush si cambió el tamaño o durante los 320 ms de cambio de color
                if (resources.cachedWidth != width ||
                    resources.cachedHeight != height ||
                    resources.cachedPrimary != currentPrimary ||
                    resources.cachedSecondary != currentSecondary ||
                    resources.cachedIsActive != isActive
                ) {
                    resources.cachedWidth = width
                    resources.cachedHeight = height
                    resources.cachedPrimary = currentPrimary
                    resources.cachedSecondary = currentSecondary
                    resources.cachedIsActive = isActive

                    val margin = width * 0.02f
                    val endX = width - margin
                    resources.glowBrush = Brush.radialGradient(
                        colors = listOf(
                            currentPrimary.copy(alpha = 0.28f),
                            currentSecondary.copy(alpha = 0.10f),
                            Color.Transparent
                        ),
                        center = Offset(width * 0.5f, centerY),
                        radius = glowRadius.coerceAtLeast(1f)
                    )
                    resources.brushBack = buildHorizontalWaveBrush(
                        color = currentSecondary.copy(alpha = if (isActive) 0.26f else 0.16f),
                        startX = margin,
                        endX = endX
                    )
                    resources.brushSecondary = buildHorizontalWaveBrush(
                        color = currentSecondary.copy(alpha = if (isActive) 0.52f else 0.24f),
                        startX = margin,
                        endX = endX
                    )
                    resources.brushGlow = buildHorizontalWaveBrush(
                        color = currentPrimary.copy(alpha = if (isActive) 0.30f else 0.14f),
                        startX = margin,
                        endX = endX
                    )
                    resources.brushMain = buildHorizontalWaveBrush(
                        color = currentPrimary.copy(alpha = if (isActive) 0.96f else 0.55f),
                        startX = margin,
                        endX = endX
                    )
                }

                val amp = animatedAmplitude
                val maxDisplacement = height * 0.34f * amp
                val currentPhase = phase

                if (amp > 0.14f) {
                    val glowScale = ((amp - 0.10f) / 0.90f).coerceIn(0f, 1f)
                    val glow = resources.glowBrush
                    if (glow != null && glowScale > 0f) {
                        drawCircle(
                            brush = glow,
                            radius = glowRadius,
                            center = Offset(width * 0.5f, centerY),
                            alpha = glowScale
                        )
                    }
                }

                resources.brushSecondary?.let { brush ->
                    drawSoundWavePath(
                        path = resources.path3,
                        width = width,
                        centerY = centerY,
                        amplitude = maxDisplacement * 0.78f,
                        frequency = 2.3f,
                        phase = -currentPhase * 0.85f + 1.1f,
                        harmonicMix = 0.30f,
                        brush = brush,
                        stroke = strokeSecondary
                    )
                }

                resources.brushGlow?.let { brush ->
                    drawSoundWavePath(
                        path = resources.path2,
                        width = width,
                        centerY = centerY,
                        amplitude = maxDisplacement,
                        frequency = 2.9f,
                        phase = currentPhase,
                        harmonicMix = 0.35f,
                        brush = brush,
                        stroke = strokeGlow
                    )
                }

                resources.brushMain?.let { brush ->
                    drawSoundWavePath(
                        path = resources.path1,
                        width = width,
                        centerY = centerY,
                        amplitude = maxDisplacement,
                        frequency = 2.9f,
                        phase = currentPhase,
                        harmonicMix = 0.35f,
                        brush = brush,
                        stroke = strokeMain
                    )
                }
            }
        }
    )
}

/** La línea llega entera hasta los corchetes, como en el diseño. */
@Suppress("UNUSED_PARAMETER")
private fun buildHorizontalWaveBrush(
    color: Color,
    startX: Float,
    endX: Float
): Brush = SolidColor(color)

private fun DrawScope.drawSoundWavePath(
    path: Path,
    width: Float,
    centerY: Float,
    amplitude: Float,
    frequency: Float,
    phase: Float,
    harmonicMix: Float,
    brush: Brush,
    stroke: Stroke
) {
    // rewind() conserva el buffer nativo de Skia sin reasignar memoria en cada frame
    path.rewind()
    val horizontalMargin = 0f
    val drawableWidth = width - (horizontalMargin * 2f)
    val twoPiFreq = (2.0 * PI * frequency).toFloat()
    val primaryWeight = 1f - harmonicMix

    for (i in 0..WAVE_STEPS) {
        val t = WAVE_T_TABLE[i]
        val x = horizontalMargin + (t * drawableWidth)
        val envelope = WAVE_ENVELOPE_TABLE[i]
        val baseAngle = (twoPiFreq * t) + phase
        val primaryWave = sin(baseAngle)
        val secondaryWave = sin((baseAngle * 2.15f) - (phase * 1.65f))
        val y = centerY + (amplitude * envelope * ((primaryWave * primaryWeight) + (secondaryWave * harmonicMix)))

        if (i == 0) {
            path.moveTo(x, y)
        } else {
            path.lineTo(x, y)
        }
    }

    drawPath(
        path = path,
        brush = brush,
        style = stroke
    )
}

/**
 * Movimiento escaso de las geometrías que acompañan a los iconos. Solo redibuja esta capa, y
 * entre ciclo y ciclo no pide cuadros.
 */
@Composable
private fun IconFxLayer(spec: HomeSpec, u: Float, modifier: Modifier = Modifier) {
    val sheet = ImageBitmap.imageResource(spec.fx)
    var time by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(FX_REST_MS)
            var startNanos = 0L
            do {
                withFrameNanos { frameNanos ->
                    if (startNanos == 0L) startNanos = frameNanos
                    time = (frameNanos - startNanos) / 1_000_000_000f
                }
            } while (time < FX_ACTIVE_S)
            time = 0f
        }
    }
    Canvas(modifier = modifier) {
        val t = time
        scale(scale = u, pivot = Offset.Zero) {
            for (piece in spec.fxPieces) {
                val progress = (t - piece.delay) / piece.span
                val running = t > 0f && progress > 0f && progress < piece.repeat
                var angle = 0f
                var bump = 0f
                if (running) {
                    if (piece.spin) {
                        angle = 360f * progress * progress * (3f - 2f * progress)
                    } else {
                        val wave = sin(PI.toFloat() * (progress - progress.toInt()))
                        bump = wave * wave
                    }
                }
                withTransform({
                    translate(piece.dx * bump, piece.dy * bump)
                    if (angle != 0f) rotate(angle, Offset(piece.cx, piece.cy))
                }) {
                    drawImage(
                        image = sheet,
                        srcOffset = IntOffset(piece.x, piece.y),
                        srcSize = IntSize(piece.w, piece.h),
                        dstOffset = IntOffset(piece.x, piece.y),
                        dstSize = IntSize(piece.w, piece.h),
                        alpha = 1f - piece.fade * bump
                    )
                }
            }
        }
    }
}

/** Hora, señal del celular y batería: lo que mostraba la barra de Android. */
@Composable
internal fun StatusCluster(
    spec: StatusStyle,
    u: Float,
    readBattery: () -> Int,
    readSignal: () -> Int,
    modifier: Modifier = Modifier
) {
    var time by remember { mutableStateOf("") }
    var battery by remember { mutableIntStateOf(readBattery()) }
    var signal by remember { mutableIntStateOf(readSignal()) }
    LaunchedEffect(Unit) {
        val format = SimpleDateFormat("HH:mm", Locale.getDefault())
        while (true) {
            time = format.format(Date())
            battery = readBattery()
            signal = readSignal()
            delay(15_000)
        }
    }
    val density = LocalDensity.current
    fun units(value: Float) = with(density) { (value * u).toDp() }
    fun font(value: Float) = hudTextStyle(with(density) { (value * u).toSp() })
    val batteryColor = if (battery in 0..15) VectraRed else VectraTeal

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.End
    ) {
        Text(text = time, color = VectraTeal, style = font(spec.clockFont), maxLines = 1)
        Spacer(modifier = Modifier.width(units(24f)))
        Spacer(
            modifier = Modifier
                .size(units(spec.barsWidth), units(spec.barsHeight))
                .drawBehind {
                    val barWidth = size.width / 5.2f
                    val gap = (size.width - barWidth * 4f) / 3f
                    for (i in 0 until 4) {
                        val barHeight = size.height * (0.40f + 0.20f * i)
                        drawRoundRect(
                            color = if (i < signal) VectraTeal else VectraTeal.copy(alpha = 0.28f),
                            topLeft = Offset(i * (barWidth + gap), size.height - barHeight),
                            size = Size(barWidth, barHeight),
                            cornerRadius = CornerRadius(barWidth * 0.22f)
                        )
                    }
                }
        )
        Spacer(modifier = Modifier.width(units(16f)))
        Box(
            modifier = Modifier
                .size(units(spec.batteryWidth), units(spec.batteryHeight))
                .drawBehind {
                    val nub = size.width * 0.07f
                    val line = size.height * 0.085f
                    val bodyWidth = size.width - nub - line
                    drawRoundRect(
                        color = batteryColor.copy(alpha = 0.75f),
                        topLeft = Offset(line / 2f, line / 2f),
                        size = Size(bodyWidth - line, size.height - line),
                        cornerRadius = CornerRadius(size.height * 0.20f),
                        style = Stroke(width = line)
                    )
                    drawRoundRect(
                        color = batteryColor.copy(alpha = 0.75f),
                        topLeft = Offset(bodyWidth + line * 0.6f, size.height * 0.32f),
                        size = Size(nub, size.height * 0.36f),
                        cornerRadius = CornerRadius(nub * 0.4f)
                    )
                    if (battery >= 0) {
                        val inset = line * 2.4f
                        drawRoundRect(
                            color = batteryColor.copy(alpha = if (spec.percentInside) 0.30f else 1f),
                            topLeft = Offset(inset, inset),
                            size = Size((bodyWidth - inset * 2f) * (battery / 100f), size.height - inset * 2f),
                            cornerRadius = CornerRadius(size.height * 0.08f)
                        )
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            if (spec.percentInside && battery >= 0) {
                Text(
                    text = "$battery%",
                    color = batteryColor,
                    style = font(spec.percentFont),
                    maxLines = 1,
                    modifier = Modifier.padding(end = units(spec.batteryWidth * 0.08f))
                )
            }
        }
        if (!spec.percentInside && battery >= 0) {
            Spacer(modifier = Modifier.width(units(11f)))
            Text(text = "$battery%", color = batteryColor, style = font(spec.percentFont), maxLines = 1)
        }
    }
}

@Preview(name = "Vectra Reposo + Música", showSystemUi = true)
@Composable
private fun CopilotHomeIdlePreview() {
    VectraTheme {
        CopilotHomeScreen(
            voiceState = VoiceCommandState(),
            audioState = AudioHelperState(isReady = true),
            bluetoothState = BluetoothAudioState(
                isIntercomConnected = true,
                deviceName = "EJEAS V6 Pro"
            ),
            voskModelState = VoskModelState.Ready("/mock"),
            voskEngineState = VoskEngineState.Listening,
            isMusicPlaying = true,
            onWaveClick = {},
            onOpenSettings = {}
        )
    }
}

@Preview(name = "Vectra Escuchando", showSystemUi = true)
@Composable
private fun CopilotHomeListeningPreview() {
    VectraTheme {
        CopilotHomeScreen(
            voiceState = VoiceCommandState(
                status = VoiceRecognitionStatus.Listening,
                partialText = "Reproducir música en YouTube Music",
                audioLevel = 0.72f
            ),
            audioState = AudioHelperState(isReady = true),
            bluetoothState = BluetoothAudioState(
                isIntercomConnected = true,
                deviceName = "EJEAS V6 Pro",
                isScoActive = true
            ),
            voskModelState = VoskModelState.Ready("/mock"),
            voskEngineState = VoskEngineState.Idle,
            isMusicPlaying = false,
            onWaveClick = {},
            onOpenSettings = {}
        )
    }
}

@Preview(name = "Vectra Hablando", showSystemUi = true)
@Composable
private fun CopilotHomeSpeakingPreview() {
    VectraTheme {
        CopilotHomeScreen(
            voiceState = VoiceCommandState(),
            audioState = AudioHelperState(
                isReady = true,
                isSpeaking = true,
                speechAmplitude = 0.85f
            ),
            bluetoothState = BluetoothAudioState(),
            voskModelState = VoskModelState.Ready("/mock"),
            voskEngineState = VoskEngineState.Idle,
            isMusicPlaying = true,
            onWaveClick = {},
            onOpenSettings = {}
        )
    }
}
