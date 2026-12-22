package com.vectra.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import com.vectra.app.R
import com.vectra.app.media.NowPlaying
import com.vectra.app.media.PlayerExtra
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Rectángulo en las medidas del diseño (720 x 1600 vertical, 1600 x 720 horizontal). */
private class Area(val left: Float, val top: Float, val right: Float, val bottom: Float)

/** Recorte de la hoja de piezas; se dibuja en el mismo lugar del que se recortó. */
private class Piece(val x: Int, val y: Int, val w: Int, val h: Int)

/**
 * Dónde va cada parte viva sobre la imagen del diseño (diseno/), medido sobre esa imagen
 * llevada a 720 x 1600 (vertical) o 1600 x 720 (horizontal). El fondo trae todo lo fijo:
 * marco, paneles, iconos y rótulos.
 */
private class PlayerSpec(
    val width: Float,
    val height: Float,
    @DrawableRes val background: Int,
    /** Hoja con el icono de pausa y el corazón encendido. */
    @DrawableRes val fx: Int,
    val status: Area,
    val statusStyle: StatusStyle,
    val menu: Area,
    val search: Area,
    /** Interior del marco de la tapa y el corte de sus esquinas. */
    val art: Area,
    val artCut: Float,
    /** Renglones de texto: márgenes y línea de base de cada uno. */
    val textLeft: Float,
    val textRight: Float,
    val textCentered: Boolean,
    val titleBaseline: Float,
    val titleFont: Float,
    val artistBaseline: Float,
    val artistFont: Float,
    val bar: Area,
    val timeBaseline: Float,
    val timeFont: Float,
    val previous: Area,
    val play: Area,
    val next: Area,
    val like: Area,
    val openApp: Area,
    val pausePiece: Piece,
    val heartPiece: Piece
)

private val PortraitPlayer = PlayerSpec(
    width = 720f, height = 1600f,
    background = R.drawable.player_bg_portrait, fx = R.drawable.player_fx_portrait,
    status = Area(380f, 122f, 662f, 166f),
    statusStyle = StatusStyle(
        clockFont = 42f, barsWidth = 43f, barsHeight = 33f,
        batteryWidth = 68f, batteryHeight = 34f, percentFont = 25f, percentInside = true
    ),
    menu = Area(57f, 207f, 344f, 404f),
    search = Area(376f, 207f, 662f, 404f),
    art = Area(200f, 482f, 520f, 802f), artCut = 21f,
    textLeft = 110f, textRight = 640f, textCentered = true,
    titleBaseline = 890f, titleFont = 64.5f,
    artistBaseline = 932f, artistFont = 36.5f,
    bar = Area(122f, 965f, 612f, 988f),
    timeBaseline = 1020f, timeFont = 30f,
    previous = Area(58f, 1098f, 235f, 1275f),
    play = Area(266f, 1097f, 454f, 1276f),
    next = Area(485f, 1098f, 662f, 1275f),
    like = Area(57f, 1312f, 344f, 1509f),
    openApp = Area(376f, 1312f, 662f, 1509f),
    pausePiece = Piece(310, 1128, 98, 116),
    heartPiece = Piece(150, 1338, 102, 98)
)

private val LandscapePlayer = PlayerSpec(
    width = 1600f, height = 720f,
    background = R.drawable.player_bg_landscape, fx = R.drawable.player_fx_landscape,
    status = Area(1200f, 89f, 1505f, 133f),
    statusStyle = StatusStyle(
        clockFont = 38f, barsWidth = 35f, barsHeight = 27f,
        batteryWidth = 47f, batteryHeight = 24f, percentFont = 38f, percentInside = false
    ),
    menu = Area(116f, 198f, 438f, 393f),
    search = Area(116f, 429f, 438f, 623f),
    art = Area(525f, 233f, 697f, 405f), artCut = 11.5f,
    textLeft = 731f, textRight = 1110f, textCentered = false,
    titleBaseline = 283.5f, titleFont = 57f,
    artistBaseline = 322f, artistFont = 35f,
    bar = Area(729f, 352f, 1108f, 373f),
    timeBaseline = 403f, timeFont = 28f,
    previous = Area(472f, 470f, 676f, 622f),
    play = Area(706f, 470f, 912f, 622f),
    next = Area(942f, 470f, 1148f, 622f),
    like = Area(1183f, 198f, 1504f, 393f),
    openApp = Area(1183f, 429f, 1504f, 623f),
    pausePiece = Piece(766, 494, 88, 106),
    heartPiece = Piece(1292, 230, 102, 90)
)

// Colores tomados del diseño.
private val TitleRed = Color(0xFFC04B4A)
private val ArtistTeal = Color(0xFF58A0A6)
private val TimeTeal = Color(0xFF566F74)
private val BarBright = Color(0xFF529CA3)
private val BarDim = Color(0xFF203539)
private val TextBright = Color(0xFFDCEFF0)
private val TealDim = Color(0xFF3E8287)

/** La condensada gruesa del título del diseño. */
@OptIn(ExperimentalTextApi::class)
internal val TitleFont = FontFamily(
    Font(
        R.font.oswald,
        weight = FontWeight.SemiBold,
        variationSettings = FontVariation.Settings(FontVariation.weight(550))
    )
)

private val ArtistFont = FontFamily(Font(R.font.rajdhani_semibold, weight = FontWeight.SemiBold))

private fun Modifier.area(a: Area, u: Float, density: Density): Modifier = with(density) {
    offset { IntOffset((a.left * u).roundToInt(), (a.top * u).roundToInt()) }
        .size(((a.right - a.left) * u).toDp(), ((a.bottom - a.top) * u).toDp())
}

/**
 * Reproductor con el diseño de Vectra. La música sale de la app real (YouTube Music u otra),
 * que queda detrás: acá se muestra lo que suena y se le mandan las órdenes.
 */
@Composable
fun MusicPlayerScreen(
    nowPlaying: NowPlaying?,
    onBack: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeek: (Long) -> Unit,
    onExtra: (PlayerExtra) -> Unit,
    onSearch: (String) -> Unit,
    onOpenApp: () -> Unit,
    modifier: Modifier = Modifier,
    readBattery: () -> Int = { -1 },
    readSignal: () -> Int = { -1 },
    /** Con la moto andando no se abre el teclado. */
    canType: Boolean = true,
    onTypingBlocked: () -> Unit = {}
) {
    var position by remember { mutableStateOf(0L) }
    LaunchedEffect(nowPlaying) {
        while (true) {
            position = nowPlaying?.positionNow() ?: 0L
            delay(500L)
        }
    }
    var searching by remember { mutableStateOf(false) }
    LaunchedEffect(canType) { if (!canType) searching = false }

    val like = nowPlaying?.extras.orEmpty().firstOrNull {
        (it.label.contains("me gusta", true) && !it.label.contains("no me gusta", true)) ||
            it.label.equals("like", true)
    }
    val playing = nowPlaying?.isPlaying == true
    val liked = nowPlaying?.liked == true

    // La pantalla es la imagen del diseño con las partes vivas dibujadas encima, igual que el
    // inicio: todo se ubica en las medidas del diseño y se escala entero.
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        val spec = if (maxWidth > maxHeight) LandscapePlayer else PortraitPlayer
        val density = LocalDensity.current
        val u = minOf(constraints.maxWidth / spec.width, constraints.maxHeight / spec.height)
        fun sp(units: Float): TextUnit = with(density) { (units * u).toSp() }
        val sheet = ImageBitmap.imageResource(spec.fx)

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

            StatusCluster(
                spec = spec.statusStyle,
                u = u,
                readBattery = readBattery,
                readSignal = readSignal,
                modifier = Modifier.area(spec.status, u, density)
            )

            // Tapa del tema, dentro del marco del diseño.
            val art = nowPlaying?.art
            if (art != null) {
                Image(
                    bitmap = art.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .area(spec.art, u, density)
                        .clip(CutCornerShape(with(density) { (spec.artCut * u).toDp() }))
                )
            } else {
                Canvas(modifier = Modifier.area(spec.art, u, density)) { drawIdleBars() }
            }

            HudLine(
                text = (nowPlaying?.title ?: "Sin música").uppercase(),
                color = TitleRed,
                style = hudTextStyle(sp(spec.titleFont)).copy(
                    fontFamily = TitleFont,
                    fontWeight = FontWeight.SemiBold
                ),
                spec = spec, baseline = spec.titleBaseline, u = u,
                align = if (spec.textCentered) 0 else -1
            )
            HudLine(
                text = (
                    nowPlaying?.artist?.takeIf { it.isNotBlank() }
                        ?: if (nowPlaying == null) "Tocá reproducir para retomar" else ""
                    ).uppercase(),
                color = ArtistTeal,
                style = hudTextStyle(sp(spec.artistFont)).copy(fontFamily = ArtistFont, fontWeight = FontWeight.SemiBold),
                spec = spec, baseline = spec.artistBaseline, u = u,
                align = if (spec.textCentered) 0 else -1
            )

            var dragFraction by remember { mutableStateOf<Float?>(null) }
            val durationMs = nowPlaying?.durationMs ?: 0L
            val fraction = dragFraction
                ?: if (durationMs > 0) (position.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
            ProgressBar(
                fraction = fraction,
                durationMs = durationMs,
                enabled = nowPlaying?.canSeek == true,
                bar = spec.bar,
                u = u,
                onDrag = { dragFraction = it },
                onSeek = { target ->
                    dragFraction = null
                    position = target
                    onSeek(target)
                },
                modifier = Modifier.area(
                    // Zona de toque más alta que la barra, para acertarle con guantes.
                    Area(spec.bar.left, spec.bar.top - TOUCH_ABOVE, spec.bar.right, spec.bar.bottom + TOUCH_BELOW),
                    u, density
                )
            )
            val timeStyle = hudTextStyle(sp(spec.timeFont))
            HudLine(
                text = formatTime(if (dragFraction != null) (fraction * durationMs).toLong() else position),
                color = TimeTeal, style = timeStyle,
                spec = spec, baseline = spec.timeBaseline, u = u, align = -1,
                left = spec.bar.left, right = spec.bar.right
            )
            HudLine(
                text = if (durationMs > 0) formatTime(durationMs) else "--:--",
                color = TimeTeal, style = timeStyle,
                spec = spec, baseline = spec.timeBaseline, u = u, align = 1,
                left = spec.bar.left, right = spec.bar.right
            )

            // Piezas que cambian con el estado: pausa (suena) o reproducir, y el corazón encendido.
            Canvas(modifier = Modifier.fillMaxSize()) {
                scale(scale = u, pivot = Offset.Zero) {
                    if (playing) drawPiece(sheet, spec.pausePiece) else drawPlayGlyph(spec.pausePiece)
                    if (liked) drawPiece(sheet, spec.heartPiece)
                }
            }

            val corner = 22f
            HudButton(spec.menu, corner, u, density, "Menú", onBack)
            HudButton(spec.search, corner, u, density, "Buscar") {
                if (canType) searching = true else onTypingBlocked()
            }
            HudButton(spec.previous, corner, u, density, "Anterior", onPrevious)
            HudButton(spec.play, corner, u, density, if (playing) "Pausar" else "Reproducir", onPlayPause)
            HudButton(spec.next, corner, u, density, "Siguiente", onNext)
            HudButton(spec.like, corner, u, density, "Me gusta") { like?.let(onExtra) }
            HudButton(spec.openApp, corner, u, density, "Abrir ${nowPlaying?.appName ?: "app"}", onOpenApp)
        }

        if (searching && canType) {
            SearchOverlay(
                u = u,
                textSize = sp(40f),
                hintSize = sp(28f),
                onSearch = { query ->
                    searching = false
                    if (query.isNotBlank()) onSearch(query.trim())
                },
                onDismiss = { searching = false }
            )
        }
    }
}

private const val TOUCH_ABOVE = 26f
private const val TOUCH_BELOW = 40f

/** Renglón de texto apoyado exactamente en la línea de base medida en el diseño. */
@Composable
private fun HudLine(
    text: String,
    color: Color,
    style: TextStyle,
    spec: PlayerSpec,
    baseline: Float,
    u: Float,
    /** -1 a la izquierda, 0 centrado, 1 a la derecha. */
    align: Int,
    left: Float = spec.textLeft,
    right: Float = spec.textRight
) {
    Text(
        text = text,
        color = color,
        style = style,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.layout { measurable, _ ->
            val maxWidth = ((right - left) * u).roundToInt().coerceAtLeast(0)
            val placeable = measurable.measure(Constraints(maxWidth = maxWidth))
            val firstBaseline = placeable[FirstBaseline]
                .takeIf { it != AlignmentLine.Unspecified } ?: placeable.height
            val x = left * u + when (align) {
                0 -> (maxWidth - placeable.width) / 2f
                1 -> (maxWidth - placeable.width).toFloat()
                else -> 0f
            }
            layout(0, 0) {
                placeable.place(x.roundToInt(), (baseline * u).roundToInt() - firstBaseline)
            }
        }
    )
}

/** Zona de toque sobre un panel del fondo; se aclara apenas mientras está apretado. */
@Composable
private fun HudButton(
    area: Area,
    corner: Float,
    u: Float,
    density: Density,
    label: String,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier = Modifier
            .area(area, u, density)
            .clip(CutCornerShape(with(density) { (corner * u).toDp() }))
            .background(if (pressed) Color.White.copy(alpha = 0.07f) else Color.Transparent)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick
            )
            .semantics { contentDescription = label }
    )
}

/**
 * Barra del diseño: dos corchetes y tres líneas (fina, gruesa, fina) que se encienden hasta
 * donde va el tema. Las medidas internas salen de la barra vertical, de 23 unidades de alto.
 */
@Composable
private fun ProgressBar(
    fraction: Float,
    durationMs: Long,
    enabled: Boolean,
    bar: Area,
    u: Float,
    onDrag: (Float?) -> Unit,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val k = (bar.bottom - bar.top) / 23f * u
    var dragging by remember { mutableStateOf<Float?>(null) }
    Canvas(
        modifier = modifier
            .pointerInput(enabled, durationMs) {
                if (!enabled || durationMs <= 0) return@pointerInput
                detectTapGestures { tap ->
                    onSeek((trackFraction(tap.x, size.width.toFloat(), k) * durationMs).toLong())
                }
            }
            .pointerInput(enabled, durationMs) {
                if (!enabled || durationMs <= 0) return@pointerInput
                detectHorizontalDragGestures(
                    onDragEnd = {
                        dragging?.let { onSeek((it * durationMs).toLong()) }
                        dragging = null
                    },
                    onDragCancel = {
                        dragging = null
                        onDrag(null)
                    }
                ) { change, _ ->
                    val f = trackFraction(change.position.x, size.width.toFloat(), k)
                    dragging = f
                    onDrag(f)
                }
            }
    ) {
        val w = size.width
        val top = TOUCH_ABOVE * u
        val x0 = 10f * k
        val x1 = w - 11f * k
        val px = x0 + (x1 - x0) * fraction

        fun line(from: Float, to: Float, y: Float, height: Float) {
            drawRect(BarDim, Offset(from, top + y), Size(to - from, height))
            val lit = minOf(px, to)
            if (lit > from) drawRect(BarBright, Offset(from, top + y), Size(lit - from, height))
        }
        // Resplandor suave bajo la parte encendida.
        if (px > x0) {
            drawRect(
                Brush.verticalGradient(
                    listOf(Color.Transparent, BarBright.copy(alpha = 0.16f), Color.Transparent),
                    startY = top - 9f * k,
                    endY = top + 32f * k
                ),
                Offset(0f, top - 9f * k),
                Size(px, 41f * k)
            )
        }
        line(31f * k, x1, 0.3f * k, 2.4f * k)
        line(x0, x1, 6f * k, 11.5f * k)
        line(9f * k, w - 32f * k, 20.8f * k, 2.2f * k)

        val stroke = Stroke(width = 5f * k, cap = StrokeCap.Butt, join = StrokeJoin.Miter)
        drawPath(
            Path().apply {
                moveTo(2.5f * k, top + 23f * k)
                lineTo(2.5f * k, top + 8f * k)
                lineTo(8.5f * k, top + 2f * k)
                lineTo(26f * k, top + 2f * k)
            },
            BarBright, style = stroke
        )
        drawPath(
            Path().apply {
                moveTo(w - 2.5f * k, top)
                lineTo(w - 2.5f * k, top + 15f * k)
                lineTo(w - 8.5f * k, top + 21f * k)
                lineTo(w - 26f * k, top + 21f * k)
            },
            BarBright, style = stroke
        )
    }
}

private fun trackFraction(x: Float, width: Float, k: Float): Float {
    val x0 = 10f * k
    val x1 = width - 11f * k
    return ((x - x0) / (x1 - x0)).coerceIn(0f, 1f)
}

@Composable
private fun SearchOverlay(
    u: Float,
    textSize: TextUnit,
    hintSize: TextUnit,
    onSearch: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val density = LocalDensity.current
    LaunchedEffect(Unit) { focus.requestFocus() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.94f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = with(density) { (150f * u).toDp() })
                .fillMaxWidth(0.86f)
                .drawBehind {
                    val y = size.height
                    drawLine(VectraTeal, Offset(0f, y), Offset(size.width, y), strokeWidth = 3f * u)
                    drawRect(VectraRed, topLeft = Offset(0f, y - 26f * u), size = Size(7f * u, 26f * u))
                }
                .padding(
                    start = with(density) { (22f * u).toDp() },
                    bottom = with(density) { (16f * u).toDp() },
                    top = with(density) { (10f * u).toDp() }
                )
        ) {
            if (query.isEmpty()) {
                Text("ARTISTA, TEMA O PLAYLIST", color = TealDim, style = hudTextStyle(hintSize))
            }
            BasicTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                textStyle = hudTextStyle(textSize).copy(color = TextBright),
                cursorBrush = SolidColor(VectraRed),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearch(query) }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focus)
            )
        }
    }
}

private fun formatTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%d:%02d".format(minutes, seconds)
}

private fun DrawScope.drawPiece(sheet: ImageBitmap, piece: Piece) {
    drawImage(
        image = sheet,
        srcOffset = IntOffset(piece.x, piece.y),
        srcSize = IntSize(piece.w, piece.h),
        dstOffset = IntOffset(piece.x, piece.y),
        dstSize = IntSize(piece.w, piece.h)
    )
}

/**
 * "Reproducir", con el lenguaje del icono de pausa del diseño: cuerpo rojo con filo claro y
 * una barra turquesa rayada. Ocupa el lugar de la pieza de pausa (unidades del diseño).
 */
private fun DrawScope.drawPlayGlyph(piece: Piece) {
    val cx = piece.x + piece.w / 2f
    val cy = piece.y + piece.h / 2f
    val h = piece.h * 0.80f
    val left = cx - h * 0.26f
    val triangle = Path().apply {
        moveTo(left, cy - h / 2f)
        lineTo(left + h * 0.72f, cy)
        lineTo(left, cy + h / 2f)
        close()
    }
    drawPath(triangle, Color(0xFFB54645))
    drawPath(triangle, Color(0xFFD4625E), style = Stroke(width = 2.4f, join = StrokeJoin.Miter))
    // Barra rayada, como los tramos turquesa de la pausa.
    val barX = left - h * 0.20f
    val barW = h * 0.10f
    val segments = 5
    val gap = h * 0.035f
    val segH = (h - gap * (segments - 1)) / segments
    for (i in 0 until segments) {
        val y = cy - h / 2f + i * (segH + gap)
        drawPath(
            Path().apply {
                moveTo(barX, y + barW * 0.6f)
                lineTo(barX + barW, y)
                lineTo(barX + barW, y + segH - barW * 0.6f)
                lineTo(barX, y + segH)
                close()
            },
            BarBright
        )
    }
}

/** Sin tapa: las barras del icono de música, apagadas. */
private fun DrawScope.drawIdleBars() {
    val heights = floatArrayOf(0.32f, 0.5f, 0.4f, 0.72f, 0.56f, 0.9f, 0.62f)
    val barWidth = size.width * 0.055f
    val gap = barWidth * 0.55f
    val total = heights.size * barWidth + (heights.size - 1) * gap
    val base = size.height * 0.68f
    val maxHeight = size.height * 0.36f
    val step = maxHeight / 9f
    var x = (size.width - total) / 2f
    for (h in heights) {
        val segments = (h * 9).toInt().coerceAtLeast(1)
        for (s in 0 until segments) {
            drawRect(TealDim, topLeft = Offset(x, base - (s + 1) * step), size = Size(barWidth, step * 0.72f))
        }
        x += barWidth + gap
    }
    drawLine(
        VectraRed,
        Offset((size.width - total) / 2f, base + step * 0.6f),
        Offset((size.width + total) / 2f, base + step * 0.6f),
        strokeWidth = step * 0.22f
    )
}
