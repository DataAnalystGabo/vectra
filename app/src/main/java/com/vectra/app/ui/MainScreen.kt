package com.vectra.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import com.vectra.app.media.NowPlaying
import com.vectra.app.ride.Guidance
import com.vectra.app.ride.GuidanceParser
import com.vectra.app.ride.RideState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private val Sky = Color(0xFF3CC8FF)
private val Soft = Color(0xFF9AA7B3)
private val Dim = Color(0xFF7C8994)
private val Amber = Color(0xFFFFB648)
private val Glass = Color(0xFF0E151D)
private val GlassLine = Color(0xFF34434F)
private val Panel = Brush.linearGradient(listOf(Color(0xFF1B252F), Color(0xFF0D141C), Color(0xFF111C25)))
private val Track = Color(0xFF1F3344)
private val Fill = Brush.horizontalGradient(listOf(Color(0xFF1E8BF0), Color(0xFF4FD8FF)))

/** Una entrada del menú que aparece al mantener apretado, con la moto detenida. */
class MenuEntry(
    val label: String,
    val onClick: () -> Unit,
    /** Ocupa toda la fila y resalta. */
    val highlighted: Boolean = false
)

/**
 * La pantalla de Vectra. Abajo, siempre, el haz de luz del copiloto; arriba, una sola cosa: la ruta
 * si se está navegando, y si no la música. Sin botones a la vista: tocar es hablar (o cortar),
 * deslizar a los costados cambia de tema y mantener apretado abre el menú. No se escribe lo que se
 * dice ni el estado: para eso están la voz y el color.
 */
@Composable
fun MainScreen(
    mood: BrainMood,
    level: () -> Float,
    ride: RideState,
    guidance: Guidance?,
    /** La ruta es propia y hay mapa para mostrar; si no, la guía viene de Google Maps. */
    hasMap: Boolean,
    nowPlaying: NowPlaying?,
    /** Opciones que Vectra acaba de leer; vacío si no hay ninguna pregunta. */
    choices: List<String>,
    helmetConnected: Boolean,
    demo: Boolean,
    menuOpen: Boolean,
    menu: List<MenuEntry>,
    onTalk: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onOpenMenu: () -> Unit,
    onCloseMenu: () -> Unit,
    onChoicesExpired: () -> Unit,
    modifier: Modifier = Modifier,
    readBattery: () -> Int = { -1 },
    readBrightness: () -> Int = { 50 },
    onStepBrightness: (Int) -> Int = { 50 }
) {
    // ---- Tiempo y vencimientos ----
    var time by remember { mutableStateOf("") }
    var battery by remember { mutableIntStateOf(readBattery()) }
    LaunchedEffect(Unit) {
        val format = SimpleDateFormat("HH:mm", Locale.getDefault())
        while (true) {
            time = format.format(Date())
            battery = readBattery()
            delay(5_000)
        }
    }
    // La guía se actualiza cada pocos segundos: si calla andando, el dato ya no es de fiar.
    var stale by remember { mutableStateOf(false) }
    LaunchedEffect(guidance, ride.moving) {
        stale = false
        if (guidance != null && ride.moving) {
            delay(STALE_GUIDANCE_MS)
            stale = true
        }
    }
    // La música se pausa mientras se habla: la tarjeta no tiene que parpadear por eso.
    val playing = nowPlaying?.isPlaying == true
    var musicVisible by remember { mutableStateOf(playing) }
    LaunchedEffect(playing, mood) {
        if (playing) {
            musicVisible = true
        } else if (mood == BrainMood.Rest) {
            delay(PAUSED_CARD_MS)
            musicVisible = false
        }
    }
    val track = nowPlaying?.takeIf { musicVisible && it.title.isNotBlank() }
    val choicesExpired by rememberUpdatedState(onChoicesExpired)
    LaunchedEffect(choices, mood) {
        if (choices.isNotEmpty() && mood == BrainMood.Rest) {
            delay(CHOICES_LINGER_MS)
            choicesExpired()
        }
    }

    // ---- Muestra de estados ----
    var demoStep by remember { mutableIntStateOf(0) }
    LaunchedEffect(demo) {
        demoStep = 0
        while (demo) {
            delay(DEMO_STEP_MS)
            demoStep = (demoStep + 1) % BrainMood.entries.size
        }
    }
    val shownMood = if (demo) BrainMood.entries[demoStep] else mood
    val shownLevel: () -> Float = if (demo) ::fakeVoice else level

    val latch = remember { NearTurnLatch() }
    val nearTurn = latch.update(
        guidance?.instruction, guidance?.distanceMeters,
        GuidanceParser.isNearTurn(guidance?.distanceMeters, ride.speedKmh)
    ) && !stale
    val content = MainContent.of(guidance != null, stale, ride.moving, track != null)

    val talk by rememberUpdatedState(onTalk)
    val openMenu by rememberUpdatedState(onOpenMenu)
    val next by rememberUpdatedState(onNext)
    val previous by rememberUpdatedState(onPrevious)

    BoxWithConstraints(modifier.fillMaxSize().background(Color.Black)) {
        val landscape = maxWidth > maxHeight
        val density = LocalDensity.current
        // Unidad de los diseños: 672 en el lado corto.
        val unitPx = minOf(constraints.maxWidth, constraints.maxHeight) / 672f
        val u = with(density) { unitPx.toDp() }
        val width = maxWidth
        val height = maxHeight

        @Composable
        fun Label(
            text: String, size: Float, color: Color, modifier: Modifier = Modifier,
            align: TextAlign = TextAlign.Start, lines: Int = 1, weight: FontWeight = FontWeight.Normal
        ) {
            val font = with(density) { (u * size).toSp() }
            Text(
                text, color = color, fontSize = font, lineHeight = font * 1.16f, letterSpacing = font * 0f,
                fontWeight = weight, textAlign = align, maxLines = lines, softWrap = lines > 1,
                overflow = TextOverflow.Ellipsis, modifier = modifier
            )
        }

        // ---- Piezas de la ruta ----

        @Composable
        fun Arrow(guide: Guidance, size: Float) {
            guide.arrow?.let {
                Image(
                    bitmap = remember(it) { it.asImageBitmap() }, contentDescription = null,
                    contentScale = ContentScale.Fit, colorFilter = ColorFilter.tint(Sky), modifier = Modifier.size(u * size)
                )
            }
        }

        /** Distancia y calle. Al salir, Google dice "0 m": ahí solo importa hacia dónde. */
        @Composable
        fun Turn(guide: Guidance, big: Float, street: Float, lines: Int) {
            if (guide.distanceText.isNotEmpty() && guide.distanceMeters != 0) {
                Label(guide.distanceText, big, if (nearTurn) Amber else Color.White, weight = FontWeight.Bold)
            }
            Label(guide.instruction.uppercase(), street, Soft, lines = lines)
        }

        @Composable
        fun LowFuel(size: Float, modifier: Modifier = Modifier) {
            if (ride.fuel.low) Label("Nafta ~${ride.fuel.remainingKm} km", size, Amber, modifier)
        }

        @Composable
        fun RouteLandscape(guide: Guidance?) {
            Row(Modifier.fillMaxSize()) {
                val panel = if (hasMap) Modifier.width(u * 385f) else Modifier.weight(1f)
                Column(
                    panel.fillMaxHeight().background(Panel).padding(start = u * 36f, end = u * 16f, top = u * 34f, bottom = u * 34f)
                ) {
                    if (guide == null) {
                        Label("Sin señal de la ruta", 40f, Amber, lines = 2)
                        return@Column
                    }
                    // Sin mapa hay lugar de sobra: todo más grande.
                    val k = if (hasMap) 1f else 1.5f
                    Arrow(guide, 100f * k)
                    Box(Modifier.height(u * 16f))
                    Turn(guide, 60f * k, 32f * k, lines = if (hasMap) 3 else 2)
                    Box(Modifier.weight(1f))
                    LowFuel(28f)
                    val left = listOf(guide.remainingTime, guide.remainingDistance).filter(String::isNotEmpty)
                    if (left.isNotEmpty()) Label(left.joinToString("  ·  "), 35f * k, Color.White)
                    if (guide.arrival.isNotEmpty()) Label("Llegada ${guide.arrival}", 29f * k, Soft)
                }
                if (hasMap) {
                    Box(Modifier.width(u * 1.5f).fillMaxHeight().background(GlassLine))
                    NavMap(Modifier.weight(1f).fillMaxHeight())
                }
            }
        }

        @Composable
        fun RoutePortrait(guide: Guidance?) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().then(if (hasMap) Modifier.height(u * 150f) else Modifier.weight(1f))
                        .background(Panel).padding(horizontal = u * 30f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (guide == null) {
                        Label("Sin señal de la ruta", 40f, Amber)
                    } else {
                        Arrow(guide, if (hasMap) 88f else 150f)
                        Column(Modifier.padding(start = u * 22f)) {
                            Turn(guide, if (hasMap) 56f else 90f, if (hasMap) 32f else 44f, lines = if (hasMap) 1 else 3)
                        }
                    }
                }
                Box(Modifier.height(u * 1.5f).fillMaxWidth().background(GlassLine))
                if (hasMap) {
                    NavMap(Modifier.weight(1f).fillMaxWidth())
                    Box(Modifier.height(u * 1.5f).fillMaxWidth().background(GlassLine))
                }
                Box(Modifier.fillMaxWidth().height(u * 72f).background(Panel), contentAlignment = Alignment.Center) {
                    val parts = listOfNotNull(guide?.remainingTime, guide?.remainingDistance, guide?.arrival).filter(String::isNotEmpty)
                    Label(parts.joinToString("  ·  "), 31f, Soft)
                }
            }
        }

        // ---- Piezas de la música ----

        @Composable
        fun Progress(song: NowPlaying, times: Float) {
            var position by remember { mutableLongStateOf(song.positionNow()) }
            LaunchedEffect(song) {
                while (true) {
                    position = song.positionNow()
                    if (!song.isPlaying) break
                    delay(1_000)
                }
            }
            val shape = RoundedCornerShape(u * 4f)
            Column(Modifier.fillMaxWidth()) {
                Box(Modifier.fillMaxWidth().height(u * 8f).clip(shape).background(Track)) {
                    Box(
                        Modifier.fillMaxHeight().fillMaxWidth((position.toFloat() / song.durationMs).coerceIn(0f, 1f))
                            .clip(shape).background(Fill)
                    )
                }
                Row(Modifier.fillMaxWidth().padding(top = u * 10f), horizontalArrangement = Arrangement.SpaceBetween) {
                    Label(clock(position), times, Dim)
                    Label(clock(song.durationMs), times, Dim)
                }
            }
        }

        @Composable
        fun Cover(song: NowPlaying, modifier: Modifier) {
            val shape = RoundedCornerShape(u * 14f)
            Box(modifier.clip(shape).background(Color(0xFF0A1017)).border(u * 1.5f, GlassLine, shape)) {
                val art = remember(song.art) { song.art?.asImageBitmap() }
                if (art != null) Image(art, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
        }

        @Composable
        fun Heart(modifier: Modifier) = Canvas(modifier.size(u * 40f, u * 36f)) {
            drawPath(heart(size), Sky)
        }

        /** Título, artista, disco, avance y lo que sigue. */
        @Composable
        fun SongDetails(song: NowPlaying, modifier: Modifier) {
            Column(modifier) {
                Row {
                    Label(song.title.uppercase(), 44f, Color.White, Modifier.weight(1f), lines = 2, weight = FontWeight.Bold)
                    if (song.liked) Heart(Modifier.padding(start = u * 16f, top = u * 0f).offset(y = u * 8f))
                }
                Label(song.artist.uppercase(), 32f, Color(0xFFA9BBCB), Modifier.padding(top = u * 6f))
                Box(Modifier.weight(1f))
                val album = listOf(song.album, song.year).filter(String::isNotEmpty).joinToString(" · ")
                if (album.isNotEmpty()) Label(album.uppercase(), 24f, Dim)
                Label(song.appName.uppercase(), 24f, Dim)
                Box(Modifier.weight(1f))
                if (song.durationMs > 0) Progress(song, 24f)
                Box(Modifier.weight(1f))
                song.upNext?.takeIf { it.isNotBlank() }?.let { Label("SIGUIENTE: ${it.uppercase()}", 24f, Dim) }
            }
        }

        @Composable
        fun MusicLandscape(song: NowPlaying) {
            Row(Modifier.fillMaxSize().background(Panel)) {
                Cover(song, Modifier.padding(u * 29f).size(u * 365f))
                SongDetails(
                    song,
                    Modifier.weight(1f).fillMaxHeight().background(Color(0x66060A10))
                        .padding(start = u * 30f, end = u * 30f, top = u * 34f, bottom = u * 26f)
                )
            }
        }

        @Composable
        fun MusicPortrait(song: NowPlaying) {
            Column(Modifier.fillMaxSize().background(Panel).padding(u * 36f)) {
                Cover(song, Modifier.size(u * 526f))
                SongDetails(song, Modifier.fillMaxWidth().weight(1f).padding(top = u * 34f))
            }
        }

        /** Navegando en vertical: tema, artista y avance, debajo del mapa. */
        @Composable
        fun MusicStrip(song: NowPlaying) {
            Column(
                Modifier.fillMaxSize().background(Panel).padding(horizontal = u * 37f),
                verticalArrangement = Arrangement.Center
            ) {
                Label(song.title.uppercase(), 40f, Color.White, Modifier.basicMarquee(MARQUEE_TIMES, repeatDelayMillis = MARQUEE_REST_MS), weight = FontWeight.Medium)
                Label(song.artist.uppercase(), 31f, Soft, Modifier.padding(bottom = u * 26f))
                if (song.durationMs > 0) Progress(song, 23f)
            }
        }

        /** Navegando en horizontal: un renglón arriba; si no entra, va corriendo. */
        @Composable
        fun MusicTicker(song: NowPlaying, modifier: Modifier) {
            Row(modifier, verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.padding(end = u * 13f).size(u * 26f, u * 28f)) { drawPath(note(size), Sky) }
                val text = remember(song.title, song.artist, song.album) {
                    buildAnnotatedString {
                        withStyle(SpanStyle(color = Color(0xFFC3E3EE))) { append(song.title.uppercase()) }
                        if (song.artist.isNotBlank()) append(" · ${song.artist.uppercase()}")
                        if (song.album.isNotBlank()) append(" — ${song.album.uppercase()}")
                    }
                }
                val font = with(density) { (u * 26f).toSp() }
                Text(
                    text, color = Soft, fontSize = font, letterSpacing = font * 0f, maxLines = 1, softWrap = false,
                    modifier = Modifier.widthIn(max = u * TICKER_WIDTH).basicMarquee(MARQUEE_TIMES, repeatDelayMillis = MARQUEE_REST_MS)
                )
            }
        }

        @Composable
        fun Choices(modifier: Modifier) {
            Column(modifier, verticalArrangement = Arrangement.spacedBy(u * 24f, Alignment.CenterVertically)) {
                choices.forEachIndexed { index, option ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Label("${index + 1}", 64f, Sky, Modifier.width(u * 70f), weight = FontWeight.Bold)
                        Label(option, 40f, Color.White, lines = 2)
                    }
                }
            }
        }

        /** Marco de vidrio en la posición del diseño. */
        @Composable
        fun Card(x: Float, y: Float, right: Float, bottom: Float, content: @Composable () -> Unit) {
            Box(Modifier.offset(u * x, u * y).size(width - u * (x + right), height - u * (y + bottom))) {
                content()
                // El mapa no se deja recortar: las esquinas se tapan con el fondo.
                Canvas(Modifier.fillMaxSize()) {
                    val round = CornerRadius(24f * unitPx)
                    val frame = RoundRect(size.toRect(), round)
                    drawPath(Path().apply {
                        fillType = PathFillType.EvenOdd
                        addRect(size.toRect())
                        addRoundRect(frame)
                    }, Color.Black)
                    drawRoundRect(GlassLine, cornerRadius = round, style = androidx.compose.ui.graphics.drawscope.Stroke(2f * unitPx))
                }
            }
        }

        // ---- Franja de arriba ----
        val side = if (landscape) 76f else 45f
        val top = if (landscape) 20f else 72f
        Label(time, 27f, Dim, Modifier.offset(u * side, u * top))
        if (battery >= 0) {
            Label("$battery%", 27f, if (battery <= 15) Amber else Dim, Modifier.align(Alignment.TopEnd).padding(end = u * side, top = u * top))
        }
        val routing = content == MainContent.Route || content == MainContent.RouteLost
        val center = Modifier.align(Alignment.TopCenter).padding(top = u * top)
        when {
            routing && landscape && track != null -> MusicTicker(track, center)
            !(routing && landscape) && ride.fuel.low -> LowFuel(27f, center)
            !helmetConnected -> Label("Sin casco", 27f, Dim, center)
        }

        // ---- Lo que ocupa la pantalla ----
        val guide = guidance.takeIf { content == MainContent.Route }
        when {
            routing && landscape -> Card(76f, 80f, 76f, 40f) { RouteLandscape(guide) }
            routing -> {
                val music = track != null
                Card(37f, 133f, 37f, if (music) 474f else 226f) { RoutePortrait(guide) }
                if (track != null) Box(Modifier.align(Alignment.BottomStart).offset(y = -u * 226f)) {
                    Box(Modifier.offset(x = u * 37f).size(width - u * 74f, u * 218f)) {
                        val shape = RoundedCornerShape(u * 24f)
                        Box(Modifier.fillMaxSize().clip(shape).border(u * 2f, GlassLine, shape)) { MusicStrip(track) }
                    }
                }
            }
            choices.isNotEmpty() -> Unit
            content == MainContent.Music && track != null ->
                if (landscape) Card(185f, 123f, 185f, 124f) { MusicLandscape(track) }
                else Card(37f, 133f, 37f, 300f) { MusicPortrait(track) }
            content == MainContent.Speed -> Row(Modifier.align(Alignment.Center)) {
                val speed = ride.speedKmh
                if (speed == null) {
                    Label("Sin GPS", 60f, Dim)
                } else {
                    Label("${speed.roundToInt()}", 200f, Color.White, Modifier.alignByBaseline(), weight = FontWeight.Medium)
                    Label(" km/h", 48f, Soft, Modifier.alignByBaseline())
                }
            }
        }
        if (choices.isNotEmpty()) {
            // Navegando, la pregunta tapa el mapa pero deja a la vista la maniobra.
            val area = when {
                !routing && landscape -> Modifier.offset(u * 185f, u * 90f).size(width - u * 370f, height - u * 200f)
                !routing -> Modifier.offset(u * 60f, u * 133f).size(width - u * 120f, height - u * 433f)
                landscape -> Modifier.offset(u * 464f, u * 84f).size(width - u * 544f, height - u * 128f)
                else -> Modifier.offset(u * 40f, u * 288f).size(width - u * 80f, height - u * 590f)
            }
            Choices(area.background(if (routing) Color(0xF2060A10) else Color.Transparent).padding(horizontal = u * 36f))
        }

        // ---- El copiloto: abajo de todo y a todo el ancho ----
        BeamView(
            mood = shownMood, level = shownLevel, unit = unitPx,
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(u * BEAM_HEIGHT)
        )

        // Encima de todo, para que el mapa no se quede con los toques.
        Box(
            Modifier.fillMaxSize()
                .pointerInput(Unit) { detectTapGestures(onTap = { talk() }, onLongPress = { openMenu() }) }
                .pointerInput(Unit) {
                    var dragged = Offset.Zero
                    detectDragGestures(
                        onDragStart = { dragged = Offset.Zero },
                        onDragEnd = {
                            // Deslizamientos largos: un roce del guante no hace nada.
                            if (abs(dragged.x) > abs(dragged.y) && abs(dragged.x) > size.width * 0.25f) {
                                if (dragged.x < 0) next() else previous()
                            }
                        }
                    ) { _, amount -> dragged += amount }
                }
        )

        AnimatedVisibility(menuOpen, enter = fadeIn(tween(180)), exit = fadeOut(tween(180))) {
            MenuPanel(menu, landscape, u, readBrightness, onStepBrightness, onCloseMenu)
        }
    }
}

private fun heart(size: Size) = Path().apply {
    val w = size.width
    val h = size.height
    moveTo(w * 0.5f, h)
    cubicTo(w * 0.2f, h * 0.76f, 0f, h * 0.58f, 0f, h * 0.30f)
    cubicTo(0f, h * 0.10f, w * 0.13f, 0f, w * 0.27f, 0f)
    cubicTo(w * 0.37f, 0f, w * 0.45f, h * 0.06f, w * 0.5f, h * 0.15f)
    cubicTo(w * 0.55f, h * 0.06f, w * 0.63f, 0f, w * 0.73f, 0f)
    cubicTo(w * 0.87f, 0f, w, h * 0.10f, w, h * 0.30f)
    cubicTo(w, h * 0.58f, w * 0.8f, h * 0.76f, w * 0.5f, h)
    close()
}

/** Dos corcheas unidas. */
private fun note(size: Size) = Path().apply {
    val w = size.width
    val h = size.height
    fun head(cx: Float, cy: Float) =
        addOval(androidx.compose.ui.geometry.Rect(cx - w * 0.19f, cy - h * 0.13f, cx + w * 0.19f, cy + h * 0.13f))
    head(w * 0.19f, h * 0.86f)
    head(w * 0.80f, h * 0.74f)
    moveTo(w * 0.28f, h * 0.14f)
    lineTo(w * 0.99f, 0f)
    lineTo(w * 0.99f, h * 0.75f)
    lineTo(w * 0.88f, h * 0.75f)
    lineTo(w * 0.88f, h * 0.24f)
    lineTo(w * 0.38f, h * 0.34f)
    lineTo(w * 0.38f, h * 0.87f)
    lineTo(w * 0.28f, h * 0.87f)
    close()
}

/** Con la moto detenida: lo que no se maneja por voz. Tocar afuera lo cierra. */
@Composable
private fun MenuPanel(
    entries: List<MenuEntry>,
    landscape: Boolean,
    u: Dp,
    readBrightness: () -> Int,
    onStepBrightness: (Int) -> Int,
    onClose: () -> Unit
) {
    var brightness by remember { mutableIntStateOf(readBrightness()) }
    val font = with(LocalDensity.current) { (u * 38f).toSp() }
    val shape = RoundedCornerShape(u * 28f)

    @Composable
    fun Tile(text: String, modifier: Modifier, color: Color = Color.White, onClick: (() -> Unit)?) = Box(
        modifier.height(u * 118f).clip(shape).background(Glass).border(u * 1.5f, GlassLine, shape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center
    ) { Text(text, color = color, fontSize = font, maxLines = 1) }

    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.88f))
            .pointerInput(Unit) { detectTapGestures { onClose() } }
            // Un deslizamiento sobre el menú no cambia de tema.
            .pointerInput(Unit) { detectDragGestures { _, _ -> } },
        contentAlignment = Alignment.Center
    ) {
        Column(Modifier.width(u * if (landscape) 1160f else 600f), verticalArrangement = Arrangement.spacedBy(u * 22f)) {
            entries.filter { it.highlighted }.forEach { Tile(it.label, Modifier.fillMaxWidth(), Amber, it.onClick) }
            entries.filter { !it.highlighted }.chunked(if (landscape) 3 else 1).forEach { line ->
                Row(horizontalArrangement = Arrangement.spacedBy(u * 22f)) {
                    line.forEach { Tile(it.label, Modifier.weight(1f), onClick = it.onClick) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(u * 22f)) {
                Tile("−", Modifier.weight(1f)) { brightness = onStepBrightness(-10) }
                Tile("Brillo $brightness%", Modifier.weight(2f), onClick = null)
                Tile("+", Modifier.weight(1f)) { brightness = onStepBrightness(10) }
            }
        }
    }
}

private fun clock(ms: Long): String {
    val seconds = ms / 1000
    return "%d:%02d".format(seconds / 60, seconds % 60)
}

/** En la muestra no hay voz: se imita su ritmo. */
private fun fakeVoice(): Float {
    val t = (System.nanoTime() / 1_000_000L % 100_000L) / 1000f
    val syllable = abs(kotlin.math.sin(t * 8.3f)) * (0.6f + 0.4f * kotlin.math.sin(t * 2.9f))
    return if (kotlin.math.sin(t * 1.3f) > -0.6f) syllable.coerceIn(0f, 1f) else 0f
}

private const val STALE_GUIDANCE_MS = 45_000L
private const val PAUSED_CARD_MS = 10_000L
private const val CHOICES_LINGER_MS = 8_000L
private const val DEMO_STEP_MS = 5_000L
private const val TICKER_WIDTH = 368f
private const val MARQUEE_TIMES = Int.MAX_VALUE
/** Descanso entre pasadas: que se pueda leer sin llamar la atención todo el tiempo. */
private const val MARQUEE_REST_MS = 4_000
