package com.vectra.copilot.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import com.vectra.copilot.media.NowPlaying
import com.vectra.copilot.media.PlayerExtra
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Rectángulo en las medidas del diseño (720 x 1600 vertical, 1600 x 720 horizontal). */
private class Area(val left: Float, val top: Float, val right: Float, val bottom: Float)

private class PlayerSpec(
    val width: Float,
    val height: Float,
    val heading: Area,
    val home: Area,
    val art: Area,
    val title: Area,
    val artist: Area,
    val progress: Area,
    val previous: Area,
    val play: Area,
    val next: Area,
    val shuffle: Area,
    val repeat: Area,
    val like: Area,
    val search: Area,
    val openApp: Area,
    val upNext: Area
)

private val PortraitPlayer = PlayerSpec(
    width = 720f, height = 1600f,
    heading = Area(58f, 112f, 420f, 180f),
    home = Area(470f, 108f, 662f, 188f),
    art = Area(58f, 226f, 662f, 830f),
    title = Area(72f, 852f, 662f, 912f),
    artist = Area(72f, 916f, 662f, 960f),
    progress = Area(72f, 978f, 662f, 1058f),
    previous = Area(58f, 1080f, 244f, 1250f),
    play = Area(260f, 1080f, 460f, 1250f),
    next = Area(476f, 1080f, 662f, 1250f),
    shuffle = Area(58f, 1270f, 244f, 1352f),
    repeat = Area(260f, 1270f, 460f, 1352f),
    like = Area(476f, 1270f, 662f, 1352f),
    search = Area(58f, 1372f, 352f, 1462f),
    openApp = Area(368f, 1372f, 662f, 1462f),
    upNext = Area(72f, 1480f, 662f, 1530f)
)

private val LandscapePlayer = PlayerSpec(
    width = 1600f, height = 720f,
    heading = Area(70f, 36f, 400f, 100f),
    home = Area(1340f, 30f, 1540f, 104f),
    art = Area(70f, 124f, 610f, 664f),
    title = Area(650f, 124f, 1540f, 184f),
    artist = Area(650f, 188f, 1540f, 230f),
    progress = Area(650f, 246f, 1540f, 322f),
    previous = Area(636f, 342f, 920f, 492f),
    play = Area(940f, 342f, 1236f, 492f),
    next = Area(1256f, 342f, 1540f, 492f),
    shuffle = Area(636f, 510f, 920f, 582f),
    repeat = Area(940f, 510f, 1236f, 582f),
    like = Area(1256f, 510f, 1540f, 582f),
    search = Area(636f, 598f, 1078f, 672f),
    openApp = Area(1098f, 598f, 1540f, 672f),
    upNext = Area(650f, 44f, 1320f, 92f)
)

private val PanelFill = Color(0xFF130D0D)
private val PanelEdge = Color(0xFF6A4545)
private val FrameLine = Color(0xFF6E2C2B)
private val TextBright = Color(0xFFDCEFF0)
private val TealDim = Color(0xFF3E8287)

private fun Modifier.area(a: Area, u: Float, density: Density): Modifier = with(density) {
    offset { IntOffset((a.left * u).roundToInt(), (a.top * u).roundToInt()) }
        .size(((a.right - a.left) * u).toDp(), ((a.bottom - a.top) * u).toDp())
}

private enum class Glyph { Previous, Play, Pause, Next }

/**
 * Reproductor con el diseño de Vectra Copilot. La música sale de la app real (YouTube Music u otra),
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
    modifier: Modifier = Modifier
) {
    var position by remember { mutableStateOf(0L) }
    LaunchedEffect(nowPlaying) {
        while (true) {
            position = nowPlaying?.positionNow() ?: 0L
            delay(500L)
        }
    }
    var searching by remember { mutableStateOf(false) }

    val extras = nowPlaying?.extras.orEmpty()
    val shuffle = extras.firstOrNull { it.label.contains("aleatori", true) || it.label.contains("shuffle", true) }
    val repeat = extras.firstOrNull { it.label.contains("repet", true) || it.label.contains("repeat", true) }
    val like = extras.firstOrNull {
        (it.label.contains("me gusta", true) && !it.label.contains("no me gusta", true)) ||
            it.label.equals("like", true)
    }
    fun PlayerExtra.isOn() = !label.contains("desactivad", true) && !label.contains(" off", true)
    val repeatOne = repeat?.label?.let { it.contains("una", true) || it.contains("one", true) } == true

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

        Box(
            modifier = Modifier.size(
                with(density) { (spec.width * u).toDp() },
                with(density) { (spec.height * u).toDp() }
            )
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) { drawFrame(spec, u) }

            Text(
                text = "MÚSICA",
                color = VectraRed,
                style = hudTextStyle(sp(58f)),
                maxLines = 1,
                modifier = Modifier.area(spec.heading, u, density)
            )

            HudPanel(spec.home, u, density, onClick = onBack) {
                PanelLabel("INICIO", sp(32f), VectraTeal)
            }

            // Tapa del tema.
            HudPanel(spec.art, u, density, onClick = null) {
                val art = nowPlaying?.art
                val inset = with(density) { (30f * u).toDp() }
                if (art != null) {
                    Image(
                        bitmap = art.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(start = inset, top = inset * 0.6f, end = inset * 0.6f, bottom = inset * 0.6f)
                            .clip(CutCornerShape(with(density) { (20f * u).toDp() }))
                    )
                } else {
                    Canvas(modifier = Modifier.fillMaxSize()) { drawIdleBars(u) }
                }
            }

            Text(
                text = nowPlaying?.title ?: "SIN MÚSICA",
                color = TextBright,
                style = hudTextStyle(sp(46f)),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.area(spec.title, u, density)
            )
            Text(
                text = nowPlaying?.artist?.takeIf { it.isNotBlank() } ?: if (nowPlaying == null) "Tocá reproducir para retomar" else "",
                color = VectraTeal,
                style = hudTextStyle(sp(32f)),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.area(spec.artist, u, density)
            )

            ProgressBar(
                positionMs = position,
                durationMs = nowPlaying?.durationMs ?: 0L,
                enabled = nowPlaying?.canSeek == true,
                u = u,
                timeSize = sp(27f),
                onSeek = { target ->
                    position = target
                    onSeek(target)
                },
                modifier = Modifier.area(spec.progress, u, density)
            )

            HudPanel(spec.previous, u, density, onClick = onPrevious, label = "Anterior") {
                Canvas(modifier = Modifier.fillMaxSize()) { drawGlyph(Glyph.Previous, VectraTeal, u) }
            }
            HudPanel(spec.play, u, density, onClick = onPlayPause, label = "Reproducir o pausar", active = true) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawGlyph(if (nowPlaying?.isPlaying == true) Glyph.Pause else Glyph.Play, VectraTeal, u)
                }
            }
            HudPanel(spec.next, u, density, onClick = onNext, label = "Siguiente") {
                Canvas(modifier = Modifier.fillMaxSize()) { drawGlyph(Glyph.Next, VectraTeal, u) }
            }

            val shuffleOn = shuffle?.isOn() == true
            HudPanel(spec.shuffle, u, density, onClick = shuffle?.let { { onExtra(it) } }, active = shuffleOn) {
                PanelLabel("ALEATORIO", sp(27f), if (shuffleOn) VectraTeal else TealDim)
            }
            val repeatOn = repeat?.isOn() == true
            HudPanel(spec.repeat, u, density, onClick = repeat?.let { { onExtra(it) } }, active = repeatOn) {
                PanelLabel(if (repeatOne) "REPETIR 1" else "REPETIR", sp(27f), if (repeatOn) VectraTeal else TealDim)
            }
            val liked = nowPlaying?.liked == true
            HudPanel(spec.like, u, density, onClick = like?.let { { onExtra(it) } }, active = liked) {
                PanelLabel("ME GUSTA", sp(27f), if (liked) VectraRed else TealDim)
            }

            HudPanel(spec.search, u, density, onClick = { searching = true }) {
                PanelLabel("BUSCAR", sp(30f), VectraTeal)
            }
            HudPanel(spec.openApp, u, density, onClick = onOpenApp) {
                PanelLabel("ABRIR ${(nowPlaying?.appName ?: "APP").uppercase()}", sp(27f), TealDim)
            }

            nowPlaying?.upNext?.let { next ->
                Text(
                    text = "SIGUE · $next",
                    color = TealDim,
                    style = hudTextStyle(sp(26f)),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.area(spec.upNext, u, density)
                )
            }
        }

        if (searching) {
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

@Composable
private fun BoxScope.PanelLabel(text: String, size: TextUnit, color: Color) {
    Text(
        text = text,
        color = color,
        style = hudTextStyle(size),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
        modifier = Modifier.align(Alignment.Center)
    )
}

/** Panel del diseño: esquinas cortadas, borde fino y la barra roja a la izquierda. */
@Composable
private fun HudPanel(
    area: Area,
    u: Float,
    density: Density,
    onClick: (() -> Unit)?,
    label: String? = null,
    active: Boolean = false,
    content: @Composable BoxScope.() -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .area(area, u, density)
            .drawBehind {
                val bar = 9f * u
                val gap = 14f * u
                val cut = minOf(22f * u, size.height * 0.22f)
                val body = Path().apply {
                    moveTo(gap + cut, 0f)
                    lineTo(size.width - cut, 0f)
                    lineTo(size.width, cut)
                    lineTo(size.width, size.height - cut)
                    lineTo(size.width - cut, size.height)
                    lineTo(gap + cut, size.height)
                    lineTo(gap, size.height - cut)
                    lineTo(gap, cut)
                    close()
                }
                drawPath(body, PanelFill)
                drawPath(body, if (active) VectraTeal.copy(alpha = 0.75f) else PanelEdge, style = Stroke(width = 1.8f * u))
                val redBar = Path().apply {
                    moveTo(bar, cut * 0.9f)
                    lineTo(bar, size.height - cut * 0.9f)
                    lineTo(0f, size.height - cut * 0.9f - bar)
                    lineTo(0f, cut * 0.9f + bar)
                    close()
                }
                drawPath(redBar, VectraRed.copy(alpha = if (onClick == null && label == null && !active) 0.9f else 1f))
            }
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interaction,
                        indication = null,
                        role = Role.Button,
                        onClickLabel = label,
                        onClick = onClick
                    )
                } else {
                    Modifier
                }
            ),
        content = content
    )
}

@Composable
private fun ProgressBar(
    positionMs: Long,
    durationMs: Long,
    enabled: Boolean,
    u: Float,
    timeSize: TextUnit,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val fraction = dragFraction
        ?: if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    Box(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(enabled, durationMs) {
                    if (!enabled || durationMs <= 0) return@pointerInput
                    detectTapGestures { tap ->
                        onSeek(((tap.x / size.width).coerceIn(0f, 1f) * durationMs).toLong())
                    }
                }
                .pointerInput(enabled, durationMs) {
                    if (!enabled || durationMs <= 0) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            dragFraction?.let { onSeek((it * durationMs).toLong()) }
                            dragFraction = null
                        },
                        onDragCancel = { dragFraction = null }
                    ) { change, _ ->
                        dragFraction = (change.position.x / size.width).coerceIn(0f, 1f)
                    }
                }
        ) {
            val y = size.height * 0.30f
            val x = size.width * fraction
            drawLine(PanelEdge, Offset(0f, y), Offset(size.width, y), strokeWidth = 3f * u)
            // Marcas de escala, como las reglas del marco.
            for (i in 0..20) {
                val tx = size.width * i / 20f
                drawLine(PanelEdge, Offset(tx, y + 7f * u), Offset(tx, y + (if (i % 5 == 0) 17f else 12f) * u), strokeWidth = 1.5f * u)
            }
            drawLine(VectraTeal, Offset(0f, y), Offset(x, y), strokeWidth = 5f * u, cap = StrokeCap.Square)
            drawRect(VectraRed, topLeft = Offset(x - 4f * u, y - 14f * u), size = Size(8f * u, 28f * u))
        }
        Text(
            text = formatTime(if (dragFraction != null) (fraction * durationMs).toLong() else positionMs),
            color = VectraTeal,
            style = hudTextStyle(timeSize),
            modifier = Modifier.align(Alignment.BottomStart)
        )
        Text(
            text = if (durationMs > 0) formatTime(durationMs) else "--:--",
            color = TealDim,
            style = hudTextStyle(timeSize),
            modifier = Modifier.align(Alignment.BottomEnd)
        )
    }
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

/** Marco fino rojo con esquinas cortadas y reglas, como el de la pantalla principal. */
private fun DrawScope.drawFrame(spec: PlayerSpec, u: Float) {
    val portrait = spec.height > spec.width
    val left = (if (portrait) 24f else 46f) * u
    val right = size.width - (if (portrait) 24f else 34f) * u
    val top = (if (portrait) 90f else 16f) * u
    val bottom = size.height - (if (portrait) 40f else 16f) * u
    val cut = 26f * u
    val frame = Path().apply {
        moveTo(left + cut, top); lineTo(right - cut, top); lineTo(right, top + cut)
        lineTo(right, bottom - cut); lineTo(right - cut, bottom); lineTo(left + cut, bottom)
        lineTo(left, bottom - cut); lineTo(left, top + cut); close()
    }
    drawPath(frame, FrameLine, style = Stroke(width = 1.6f * u))
    // Rayitas diagonales en dos esquinas.
    for (i in 0 until 7) {
        val dx = i * 8f * u
        drawLine(FrameLine, Offset(right - 150f * u + dx, top + 10f * u), Offset(right - 160f * u + dx, top + 20f * u), strokeWidth = 1.5f * u)
        drawLine(FrameLine, Offset(left + 110f * u + dx, bottom - 10f * u), Offset(left + 100f * u + dx, bottom - 20f * u), strokeWidth = 1.5f * u)
    }
    // Reglas en el centro de los bordes largos.
    for (i in -2..2) {
        if (portrait) {
            val x = size.width / 2f + i * 46f * u
            drawLine(FrameLine, Offset(x, bottom - 8f * u), Offset(x, bottom + 8f * u), strokeWidth = 1.5f * u)
        } else {
            val y = size.height / 2f + i * 46f * u
            drawLine(FrameLine, Offset(right - 8f * u, y), Offset(right + 8f * u, y), strokeWidth = 1.5f * u)
        }
    }
}

/** Sin tapa: las barras del icono de música, apagadas. */
private fun DrawScope.drawIdleBars(u: Float) {
    val heights = floatArrayOf(0.32f, 0.5f, 0.4f, 0.72f, 0.56f, 0.9f, 0.62f)
    val barWidth = size.width * 0.055f
    val gap = barWidth * 0.55f
    val total = heights.size * barWidth + (heights.size - 1) * gap
    val base = size.height * 0.68f
    val maxHeight = size.height * 0.36f
    var x = (size.width - total) / 2f + 7f * u
    for (h in heights) {
        val segments = (h * 9).toInt().coerceAtLeast(1)
        for (s in 0 until segments) {
            val y = base - (s + 1) * (maxHeight / 9f)
            drawRect(TealDim, topLeft = Offset(x, y), size = Size(barWidth, maxHeight / 9f - 3f * u))
        }
        x += barWidth + gap
    }
    drawLine(VectraRed, Offset((size.width - total) / 2f, base + 12f * u), Offset((size.width + total) / 2f + 14f * u, base + 12f * u), strokeWidth = 2.4f * u)
}

private fun DrawScope.drawGlyph(glyph: Glyph, color: Color, u: Float) {
    val cx = size.width / 2f + 7f * u
    val cy = size.height / 2f
    val h = size.height * 0.34f
    fun triangle(tipX: Float, baseX: Float) = Path().apply {
        moveTo(baseX, cy - h / 2f); lineTo(tipX, cy); lineTo(baseX, cy + h / 2f); close()
    }
    val stroke = Stroke(width = 3.2f * u)
    when (glyph) {
        Glyph.Play -> {
            drawPath(triangle(cx + h * 0.55f, cx - h * 0.40f), color)
            drawLine(VectraRed, Offset(cx - h * 0.62f, cy - h / 2f), Offset(cx - h * 0.62f, cy + h / 2f), strokeWidth = 3f * u)
        }
        Glyph.Pause -> {
            val w = h * 0.26f
            drawRect(color, topLeft = Offset(cx - h * 0.36f, cy - h / 2f), size = Size(w, h))
            drawRect(color, topLeft = Offset(cx + h * 0.36f - w, cy - h / 2f), size = Size(w, h))
        }
        Glyph.Next -> {
            val hh = h * 0.8f
            val path = Path().apply {
                moveTo(cx - hh * 0.75f, cy - hh / 2f); lineTo(cx - hh * 0.05f, cy); lineTo(cx - hh * 0.75f, cy + hh / 2f); close()
                moveTo(cx - hh * 0.05f, cy - hh / 2f); lineTo(cx + hh * 0.65f, cy); lineTo(cx - hh * 0.05f, cy + hh / 2f); close()
            }
            drawPath(path, color, style = stroke)
            drawLine(VectraRed, Offset(cx + hh * 0.82f, cy - hh / 2f), Offset(cx + hh * 0.82f, cy + hh / 2f), strokeWidth = 3.2f * u)
        }
        Glyph.Previous -> {
            val hh = h * 0.8f
            val path = Path().apply {
                moveTo(cx + hh * 0.75f, cy - hh / 2f); lineTo(cx + hh * 0.05f, cy); lineTo(cx + hh * 0.75f, cy + hh / 2f); close()
                moveTo(cx + hh * 0.05f, cy - hh / 2f); lineTo(cx - hh * 0.65f, cy); lineTo(cx + hh * 0.05f, cy + hh / 2f); close()
            }
            drawPath(path, color, style = stroke)
            drawLine(VectraRed, Offset(cx - hh * 0.82f, cy - hh / 2f), Offset(cx - hh * 0.82f, cy + hh / 2f), strokeWidth = 3.2f * u)
        }
    }
}
