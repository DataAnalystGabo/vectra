package com.vectra.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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

private val Sky = Color(0xFF3DB8FF)
private val Soft = Color(0xFFB4C6D6)
private val Dim = Color(0xFF8596A5)
private val Amber = Color(0xFFFFB648)
private val Glass = Color(0xFF101316)
private val GlassLine = Color(0xFF39444D)

/** Una entrada del menú que aparece al mantener apretado, con la moto detenida. */
class MenuEntry(val label: String, val onClick: () -> Unit)

/**
 * La pantalla de Vectra: el cerebro al centro y, alrededor, solo lo que hace falta en el momento.
 * Sin botones a la vista: tocar es hablar (o cortar), deslizar cambia de tema y mantener apretado
 * abre el menú.
 */
@Composable
fun MainScreen(
    mood: BrainMood,
    level: () -> Float,
    caption: String,
    ride: RideState,
    guidance: Guidance?,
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
    // Maps actualiza su aviso cada pocos segundos: si calla andando, el dato ya no es de fiar.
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
    val trackKey = track?.let { "${it.title}\n${it.artist}" }
    var trackJustChanged by remember { mutableStateOf(false) }
    var lastTrack by remember { mutableStateOf(trackKey) }
    LaunchedEffect(trackKey) {
        if (trackKey == null || trackKey == lastTrack) return@LaunchedEffect
        lastTrack = trackKey
        trackJustChanged = true
        delay(TRACK_NOTICE_MS)
        trackJustChanged = false
    }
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
    val shownCaption = if (demo) shownMood.label else caption
    val shownLevel: () -> Float = if (demo) ::fakeVoice else level

    val latch = remember { NearTurnLatch() }
    val nearTurn = latch.update(
        guidance?.instruction, guidance?.distanceMeters,
        GuidanceParser.isNearTurn(guidance?.distanceMeters, ride.speedKmh)
    ) && !stale
    val content = MainContent.of(guidance != null, stale, ride.moving, track != null, trackJustChanged, nearTurn)

    val talk by rememberUpdatedState(onTalk)
    val openMenu by rememberUpdatedState(onOpenMenu)
    val next by rememberUpdatedState(onNext)
    val previous by rememberUpdatedState(onPrevious)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) { detectTapGestures(onTap = { talk() }, onLongPress = { openMenu() }) }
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
        // Unidad de los mockups: 720 en el lado corto.
        val u = with(density) { (minOf(constraints.maxWidth, constraints.maxHeight) / 720f).toDp() }

        @Composable
        fun Label(
            text: String, size: Float, color: Color, modifier: Modifier = Modifier,
            align: TextAlign = TextAlign.Start, lines: Int = 1, weight: FontWeight = FontWeight.Normal
        ) {
            val font = with(density) { (u * size).toSp() }
            Text(
                text, color = color, fontSize = font, lineHeight = font * 1.2f, letterSpacing = font * 0f,
                fontWeight = weight, textAlign = align, maxLines = lines, softWrap = lines > 1,
                overflow = TextOverflow.Ellipsis, modifier = modifier
            )
        }

        // La maniobra manda: cerca del giro crece y el cerebro se achica y se atenúa.
        val yielding by animateFloatAsState(if (nearTurn) 1f else 0f, tween(500), label = "ceder")
        fun grow(from: Float, to: Float) = from + (to - from) * yielding

        BrainView(
            mood = shownMood, level = shownLevel, upright = landscape, still = ride.moving,
            modifier = Modifier
                .align(Alignment.Center)
                .then(if (landscape) Modifier.size(u * 729f, u * 720f) else Modifier.size(u * 720f, u * 814f))
                .graphicsLayer {
                    scaleX = 1f - 0.45f * yielding
                    scaleY = 1f - 0.45f * yielding
                    alpha = 1f - 0.55f * yielding
                }
        )

        // ---- Piezas ----

        @Composable
        fun Maneuver(guide: Guidance) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                guide.arrow?.let {
                    Image(
                        bitmap = it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Fit,
                        colorFilter = ColorFilter.tint(Sky),
                        modifier = Modifier.padding(end = u * 24f).size(u * grow(104f, if (landscape) 150f else 180f))
                    )
                }
                Column {
                    // Al salir, Maps dice "0 m": ahí solo importa hacia dónde.
                    if (guide.distanceText.isNotEmpty() && guide.distanceMeters != 0) {
                        Label(guide.distanceText, grow(84f, if (landscape) 112f else 140f), Color.White, weight = FontWeight.Medium)
                    }
                    Label(guide.instruction, grow(38f, 46f), Soft, lines = 2)
                }
            }
        }

        @Composable
        fun MusicCard(song: NowPlaying) {
            val shape = RoundedCornerShape(u * 30f)
            Row(
                modifier = Modifier.fillMaxWidth().clip(shape).background(Glass).border(u * 1.5f, GlassLine, shape)
                    .padding(u * 28f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val art = remember(song.art) { song.art?.asImageBitmap() }
                if (art != null) {
                    Image(
                        art, contentDescription = null, contentScale = ContentScale.Crop,
                        modifier = Modifier.padding(end = u * 28f).size(u * 110f).clip(RoundedCornerShape(u * 18f))
                    )
                }
                Column {
                    Label(song.title, 38f, Color.White)
                    Label(song.artist, 30f, Soft)
                }
            }
        }

        @Composable
        fun Progress(song: NowPlaying) {
            if (song.durationMs <= 0) return
            var position by remember { mutableLongStateOf(song.positionNow()) }
            LaunchedEffect(song) {
                while (true) {
                    position = song.positionNow()
                    if (!song.isPlaying) break
                    delay(1_000)
                }
            }
            Column(Modifier.fillMaxWidth()) {
                Box(Modifier.fillMaxWidth().height(u * 5f).background(Color(0xFF1E2A33))) {
                    Box(
                        Modifier.fillMaxHeight().fillMaxWidth((position.toFloat() / song.durationMs).coerceIn(0f, 1f))
                            .background(Brush.horizontalGradient(listOf(Color(0xFF2F8FE6), Color(0xFF6FE3FF))))
                    )
                }
                Row(Modifier.fillMaxWidth().padding(top = u * 14f), horizontalArrangement = Arrangement.SpaceBetween) {
                    Label(clock(position), 28f, Dim)
                    Label(clock(song.durationMs), 28f, Dim)
                }
            }
        }

        @Composable
        fun Speed() {
            Row {
                val speed = ride.speedKmh
                if (speed == null) {
                    Label("Sin GPS", 44f, Dim, Modifier.alignByBaseline())
                } else {
                    Label("${speed.roundToInt()}", 104f, Color.White, Modifier.alignByBaseline(), weight = FontWeight.Medium)
                    Label(" km/h", 38f, Soft, Modifier.alignByBaseline())
                }
            }
        }

        val arrival = guidance?.takeIf { content.maneuver }
            ?.let { listOf(it.remainingTime, it.remainingDistance).filter(String::isNotEmpty).joinToString(" · ") }.orEmpty()
        val fuelWarning = if (content.speed && ride.fuel.low) "Nafta ~${ride.fuel.remainingKm} km" else ""

        @Composable
        fun Choices() {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(u * 18f)) {
                choices.forEachIndexed { index, option ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Label("${index + 1}", 64f, Sky, Modifier.width(u * 66f), weight = FontWeight.Medium)
                        Label(option, 36f, Color.White, lines = 2)
                    }
                }
            }
        }

        val bottomText = when {
            shownCaption.isNotEmpty() -> shownCaption
            content.trackNotice && track != null -> listOf(track.title, track.artist).filter(String::isNotBlank).joinToString(" · ")
            else -> ""
        }

        @Composable
        fun Caption(align: TextAlign) = Label(
            bottomText, 40f, if (shownMood == BrainMood.Error) Color(0xFFFF9A8A) else Color(0xFFE3EAF0),
            Modifier.fillMaxWidth(), align, lines = 2
        )

        // ---- Franja de arriba ----
        val side = if (landscape) 80f else 56f
        val top = if (landscape) 56f else 112f
        Label(time, 34f, Soft, Modifier.align(Alignment.TopStart).padding(start = u * side, top = u * top))
        if (!helmetConnected) {
            // En horizontal el centro es del cerebro.
            Label(
                "Sin casco", 28f, Dim,
                if (landscape) Modifier.align(Alignment.TopEnd).padding(end = u * (side + 120f), top = u * (top + 4f))
                else Modifier.align(Alignment.TopCenter).padding(top = u * (top + 4f))
            )
        }
        if (battery >= 0) {
            Label("$battery%", 34f, if (battery <= 15) Amber else Soft, Modifier.align(Alignment.TopEnd).padding(end = u * side, top = u * top))
        }

        // ---- Alrededor del cerebro ----
        @Composable
        fun Lead() {
            when {
                content.maneuver && guidance != null -> Maneuver(guidance)
                content.guidanceLost -> Label("Sin datos de Maps", 44f, Amber)
                content.musicCard && track != null -> MusicCard(track)
            }
        }
        if (landscape) {
            Box(
                Modifier.align(Alignment.CenterStart).padding(start = u * 80f).width(u * 490f),
                contentAlignment = Alignment.CenterStart
            ) { Lead() }
            Column(
                Modifier.align(Alignment.CenterEnd).padding(end = u * 80f).width(u * 470f),
                verticalArrangement = Arrangement.spacedBy(u * 12f)
            ) {
                if (choices.isNotEmpty()) {
                    Choices()
                } else {
                    if (content.speed) Speed()
                    if (arrival.isNotEmpty()) Label(arrival, 38f, Soft)
                    if (fuelWarning.isNotEmpty()) Label(fuelWarning, 38f, Amber)
                    if (content.progress && track != null) Progress(track)
                    if (bottomText.isNotEmpty()) Caption(if (content.speed) TextAlign.Start else TextAlign.Center)
                }
            }
        } else {
            Box(Modifier.align(Alignment.TopCenter).padding(top = u * 205f).width(u * 608f)) { Lead() }
            if (choices.isNotEmpty()) {
                Box(Modifier.align(Alignment.BottomCenter).padding(bottom = u * 130f).width(u * 608f)) { Choices() }
            } else {
                Box(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = u * 290f).width(u * 608f),
                    contentAlignment = Alignment.BottomStart
                ) {
                    if (content.speed) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
                            Speed()
                            Column(Modifier.padding(bottom = u * 18f), horizontalAlignment = Alignment.End) {
                                if (fuelWarning.isNotEmpty()) Label(fuelWarning, 36f, Amber)
                                if (arrival.isNotEmpty()) Label(arrival, 36f, Soft)
                            }
                        }
                    }
                    if (content.progress && track != null) Progress(track)
                }
                Box(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = u * 130f).width(u * 608f).height(u * 110f),
                    contentAlignment = Alignment.Center
                ) { if (bottomText.isNotEmpty()) Caption(TextAlign.Center) }
            }
        }

        AnimatedVisibility(menuOpen, enter = fadeIn(tween(180)), exit = fadeOut(tween(180))) {
            MenuPanel(menu, landscape, u, readBrightness, onStepBrightness, onCloseMenu)
        }
    }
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
    fun Tile(text: String, modifier: Modifier, onClick: (() -> Unit)?) = Box(
        modifier.height(u * 118f).clip(shape).background(Glass).border(u * 1.5f, GlassLine, shape)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center
    ) { Text(text, color = Color.White, fontSize = font, maxLines = 1) }

    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.88f))
            .pointerInput(Unit) { detectTapGestures { onClose() } }
            // Un deslizamiento sobre el menú no cambia de tema.
            .pointerInput(Unit) { detectHorizontalDragGestures { _, _ -> } },
        contentAlignment = Alignment.Center
    ) {
        Column(Modifier.width(u * if (landscape) 1160f else 600f), verticalArrangement = Arrangement.spacedBy(u * 22f)) {
            entries.chunked(if (landscape) 3 else 1).forEach { line ->
                Row(horizontalArrangement = Arrangement.spacedBy(u * 22f)) {
                    line.forEach { Tile(it.label, Modifier.weight(1f), it.onClick) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(u * 22f)) {
                Tile("−", Modifier.weight(1f)) { brightness = onStepBrightness(-10) }
                Tile("Brillo $brightness%", Modifier.weight(2f), null)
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
private const val TRACK_NOTICE_MS = 6_000L
private const val CHOICES_LINGER_MS = 8_000L
private const val DEMO_STEP_MS = 5_000L
