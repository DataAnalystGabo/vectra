package com.vectra.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import com.vectra.app.ride.Guidance
import com.vectra.app.ride.RideState
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Rectángulo en unidades del diseño (720 x 1600 vertical, 1600 x 720 horizontal). */
private class Slot(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
}

private class RideSpec(
    val width: Float,
    val height: Float,
    val status: Slot,
    val statusStyle: StatusStyle,
    val label: Slot,
    val navigation: Slot,
    val arrow: Slot,
    val distance: Slot,
    val distanceFont: Float,
    val street: Slot,
    val streetFont: Float,
    val arrival: Slot,
    val speedPanel: Slot,
    val speed: Slot,
    val speedFont: Float,
    val unit: Slot,
    val range: Slot,
    val buttons: List<Slot>
)

private val PortraitRide = RideSpec(
    width = 720f, height = 1600f,
    status = Slot(380f, 122f, 662f, 166f),
    statusStyle = StatusStyle(42f, 43f, 33f, 68f, 34f, 25f, percentInside = true),
    label = Slot(59f, 122f, 370f, 166f),
    navigation = Slot(59f, 207f, 662f, 740f),
    arrow = Slot(85f, 235f, 285f, 435f),
    distance = Slot(300f, 245f, 645f, 425f), distanceFont = 100f,
    street = Slot(90f, 455f, 632f, 625f), streetFont = 66f,
    arrival = Slot(90f, 645f, 632f, 715f),
    speedPanel = Slot(59f, 772f, 662f, 1150f),
    speed = Slot(80f, 785f, 640f, 1005f), speedFont = 195f,
    unit = Slot(80f, 1015f, 640f, 1060f),
    range = Slot(80f, 1072f, 640f, 1132f),
    buttons = listOf(
        Slot(59f, 1182f, 344f, 1330f), Slot(377f, 1182f, 662f, 1330f),
        Slot(59f, 1362f, 344f, 1510f), Slot(377f, 1362f, 662f, 1510f)
    )
)

private val LandscapeRide = RideSpec(
    width = 1600f, height = 720f,
    status = Slot(1200f, 72f, 1505f, 116f),
    statusStyle = StatusStyle(38f, 35f, 27f, 47f, 24f, 38f, percentInside = false),
    label = Slot(116f, 72f, 700f, 116f),
    navigation = Slot(116f, 140f, 985f, 478f),
    arrow = Slot(140f, 160f, 325f, 345f),
    distance = Slot(345f, 158f, 960f, 268f), distanceFont = 88f,
    street = Slot(345f, 272f, 960f, 402f), streetFont = 56f,
    arrival = Slot(145f, 410f, 960f, 466f),
    speedPanel = Slot(1015f, 140f, 1505f, 478f),
    speed = Slot(1025f, 148f, 1495f, 358f), speedFont = 170f,
    unit = Slot(1025f, 365f, 1495f, 405f),
    range = Slot(1025f, 412f, 1495f, 466f),
    buttons = listOf(
        Slot(116f, 508f, 441f, 640f), Slot(471f, 508f, 795f, 640f),
        Slot(826f, 508f, 1150f, 640f), Slot(1180f, 508f, 1505f, 640f)
    )
)

private val PanelFill = Color(0xFF071012)
private val PanelLine = Color(0xFF2B5A5E)
private val SoftText = Color(0xFF8FB4B7)

/**
 * Tablero de ruta: próxima maniobra, velocidad y autonomía, para leer de un vistazo. Google Maps
 * navega detrás; "Mapa" lo trae al frente.
 */
@Composable
fun RideScreen(
    ride: RideState,
    guidance: Guidance?,
    unreadMessages: Int,
    voiceActive: Boolean,
    onVoice: () -> Unit,
    onMap: () -> Unit,
    onMusic: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
    readBattery: () -> Int = { -1 },
    readSignal: () -> Int = { -1 }
) {
    // Maps actualiza su aviso cada pocos segundos: si calla andando, el dato ya no es de fiar.
    var stale by remember { mutableStateOf(false) }
    LaunchedEffect(guidance, ride.moving) {
        stale = false
        if (guidance != null && ride.moving) {
            delay(STALE_GUIDANCE_MS)
            stale = true
        }
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize().background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        val spec = if (maxWidth > maxHeight) LandscapeRide else PortraitRide
        val density = LocalDensity.current
        val u = minOf(constraints.maxWidth / spec.width, constraints.maxHeight / spec.height)
        fun Modifier.slot(s: Slot) = with(density) {
            offset { IntOffset((s.left * u).roundToInt(), (s.top * u).roundToInt()) }
                .size((s.width * u).toDp(), (s.height * u).toDp())
        }
        val corner = CutCornerShape(with(density) { (22f * u).toDp() })
        val line = with(density) { (2.4f * u).toDp() }

        @Composable
        fun Line(
            text: String, slot: Slot, font: Float, color: Color,
            align: TextAlign = TextAlign.Center, title: Boolean = false, lines: Int = 1
        ) = Box(Modifier.slot(slot), contentAlignment = when (align) {
            TextAlign.Start -> Alignment.CenterStart
            else -> Alignment.Center
        }) {
            val style = hudTextStyle(with(density) { (font * u).toSp() })
            Text(
                text = text, color = color, textAlign = align, maxLines = lines,
                softWrap = lines > 1, overflow = if (title) TextOverflow.Visible else TextOverflow.Ellipsis,
                // La letra de los números es más alta que su renglón: con el alto justo se recorta.
                style = if (title) {
                    style.copy(fontFamily = TitleFont, fontWeight = FontWeight.SemiBold, lineHeight = style.fontSize * 1.5f)
                } else {
                    style
                },
                modifier = if (title) Modifier.wrapContentHeight(unbounded = true) else Modifier
            )
        }

        @Composable
        fun Panel(slot: Slot) =
            Box(Modifier.slot(slot).clip(corner).background(PanelFill).border(line, PanelLine, corner))

        Box(Modifier.size(with(density) { (spec.width * u).toDp() }, with(density) { (spec.height * u).toDp() })) {
            StatusCluster(spec.statusStyle, u, readBattery, readSignal, Modifier.slot(spec.status))
            Line(
                text = when (unreadMessages) {
                    0 -> if (ride.moving) "EN RUTA" else "DETENIDO"
                    1 -> "1 MENSAJE"
                    else -> "$unreadMessages MENSAJES"
                },
                slot = spec.label, font = 38f, color = if (unreadMessages > 0) VectraRed else VectraTeal,
                align = TextAlign.Start
            )

            Panel(spec.navigation)
            if (guidance == null || stale) {
                Line(
                    if (stale) "SIN DATOS DE MAPS" else "SIN NAVEGACIÓN",
                    spec.navigation, spec.streetFont, if (stale) VectraRed else SoftText
                )
            } else {
                guidance.arrow?.let {
                    Image(
                        bitmap = it.asImageBitmap(), contentDescription = null,
                        contentScale = ContentScale.Fit, colorFilter = ColorFilter.tint(VectraTeal),
                        modifier = Modifier.slot(spec.arrow)
                    )
                }
                Line(guidance.distanceText.uppercase(), spec.distance, spec.distanceFont, VectraRed, TextAlign.Start, title = true)
                Line(guidance.instruction, spec.street, spec.streetFont, Color.White, TextAlign.Start, lines = 2)
                Line(
                    listOf(guidance.arrival, guidance.remainingDistance, guidance.remainingTime)
                        .filter { it.isNotEmpty() }.joinToString("  ·  "),
                    spec.arrival, 42f, VectraTeal, TextAlign.Start
                )
            }

            Panel(spec.speedPanel)
            Line(
                ride.speedKmh?.roundToInt()?.toString() ?: "--",
                spec.speed, spec.speedFont, if (ride.speedKmh == null) SoftText else Color.White, title = true
            )
            Line(if (ride.speedKmh == null) "SIN GPS" else "KM/H", spec.unit, 38f, SoftText)
            Line(
                if (ride.fuel.configured) "NAFTA  ~${ride.fuel.remainingKm} KM" else "VIAJE  ${"%.1f".format(ride.tripKm)} KM",
                spec.range, 46f, if (ride.fuel.low) VectraRed else VectraTeal
            )

            val actions = listOf<Pair<String, () -> Unit>>(
                "MAPA" to onMap, "MÚSICA" to onMusic, (if (voiceActive) "ESCUCHANDO" else "VOZ") to onVoice, "MENÚ" to onMenu
            )
            spec.buttons.forEachIndexed { index, slot ->
                val (text, action) = actions[index]
                val lit = index == 2 && voiceActive
                Box(
                    modifier = Modifier.slot(slot).clip(corner)
                        .background(if (lit) VectraTeal.copy(alpha = 0.22f) else PanelFill)
                        .border(line, if (lit) VectraTeal else PanelLine, corner)
                        .clickable(role = Role.Button, onClick = action),
                    contentAlignment = Alignment.Center
                ) {
                    Text(text, color = VectraTeal, maxLines = 1, style = hudTextStyle(with(density) { (50f * u).toSp() }))
                }
            }
        }
    }
}

private const val STALE_GUIDANCE_MS = 45_000L
