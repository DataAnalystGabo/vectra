package com.vectra.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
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
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.vectra.app.engine.CardShelf
import com.vectra.app.engine.RideCard
import com.vectra.app.media.NowPlaying
import com.vectra.app.ride.Guidance
import com.vectra.app.ride.GuidanceParser
import com.vectra.app.ride.RideState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

private val Sky = Color(0xFF3CC8FF)
private val Soft = Color(0xFF9AA7B3)
private val Dim = Color(0xFF7C8994)
private val Amber = Color(0xFFFFB648)
private val Glass = Color(0xFF0E151D)
private val GlassLine = Color(0xFF34434F)
private val Panel = Brush.linearGradient(listOf(Color(0xFF1B252F), Color(0xFF0D141C), Color(0xFF111C25)))
private val Track = Color(0xFF1F3344)
private val Connected = Color(0xFF35D07F)
private val Disconnected = Color(0xFFFF5A52)

/** Vidrio de la tarjeta de música: luz en dos esquinas opuestas y casi negro en el medio. */
private val CardStops = listOf(
    0f to Color(0xFF1C252F),
    0.20f to Color(0xFF151D28),
    0.38f to Color(0xFF0C1118),
    0.62f to Color(0xFF0C1016),
    0.77f to Color(0xFF101922),
    1f to Color(0xFF17232F)
)

/** Cuánto toma cada punto del color de la tapa: se nota en las esquinas y casi nada en el medio. */
private val TintAmount = listOf(0.70f, 0.60f, 0.35f, 0.35f, 0.55f, 0.70f)

/**
 * A 45° en cualquier proporción: el degradado común sigue la diagonal y se aplasta en la tarjeta alta.
 * [strength] (0 a 1) es cuánto del color de la tapa se mezcla.
 */
private fun Modifier.cardGlass(tint: () -> Color, strength: () -> Float) = graphicsLayer {}.drawBehind {
    val reach = (size.width + size.height) / 2f
    val stops = CardStops.mapIndexed { i, (at, color) -> at to color.tinted(tint(), TintAmount[i] * strength()) }
    drawRect(Brush.linearGradient(*stops.toTypedArray(), start = Offset.Zero, end = Offset(reach, reach)))
}

/** Una entrada del menú que aparece al mantener apretado, con la moto detenida. */
class MenuEntry(
    val label: String,
    val onClick: () -> Unit,
    /** Ocupa toda la fila y resalta. */
    val highlighted: Boolean = false
)

/**
 * La pantalla de Vectra. Abajo, siempre, el haz de luz del copiloto; arriba, una sola cosa: la ruta
 * si se está navegando, y si no la música, que se abre con una orden y queda fija aunque esté en
 * pausa. La tarjeta de música es un solo botón: tocarla pausa o reanuda y deslizarla a los costados
 * cambia de tema. Hacia abajo se funde con el haz, sin cortar la música, y le deja su color; deslizar
 * hacia arriba en cualquier lado la trae de vuelta. Afuera de la tarjeta, tocar es hablar.
 * Durante un turno de voz tocar en cualquier lado lo corta. Mantener apretado abre el menú. No se
 * escribe lo que se dice ni el estado: para eso están la voz y el color.
 */
@Composable
fun MainScreen(
    mood: BrainMood,
    level: () -> Float,
    ride: RideState,
    guidance: Guidance?,
    /** La ruta es propia y hay mapa para mostrar; si no, la guía viene de Google Maps. */
    hasMap: Boolean,
    /** Se lee solo en las piezas que lo dibujan. */
    nowPlaying: State<NowPlaying?>,
    /** Tarjetas que se pidieron: a la vista o guardadas en el haz. */
    cards: CardShelf,
    /** Opciones que Vectra acaba de leer; vacío si no hay ninguna pregunta. */
    choices: List<String>,
    helmetConnected: Boolean,
    helmetName: String,
    /** Hay un turno de voz en curso: la música está en pausa por eso y tocar lo corta. */
    inTurn: Boolean,
    demo: Boolean,
    menuOpen: Boolean,
    menu: List<MenuEntry>,
    onTalk: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onLike: () -> Unit,
    onShowCard: (RideCard) -> Unit,
    onStoreCard: (RideCard) -> Unit,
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
    val hasTrack by remember(nowPlaying) { derivedStateOf { nowPlaying.value?.title?.isNotBlank() == true } }
    // La música se pausa mientras se habla y tarda en volver: la tarjeta no tiene que parpadear por
    // eso. Solo un toque se refleja en el acto.
    var shownPlaying by remember { mutableStateOf(nowPlaying.value?.isPlaying == true) }
    var touched by remember { mutableStateOf(false) }
    val turnOpen by rememberUpdatedState(inTurn)
    LaunchedEffect(nowPlaying) {
        snapshotFlow { (nowPlaying.value?.isPlaying == true) to turnOpen }.collectLatest { (playing, talking) ->
            if (playing) {
                shownPlaying = true
            } else if (!talking) {
                if (!touched) delay(PAUSE_SETTLE_MS)
                shownPlaying = false
            }
            touched = false
        }
    }
    // Todo lo que sigue se lee al dibujar: mientras se anima no se vuelve a componer nada.
    val motion = rememberMusicMotion()
    val dim = rememberSmooth(tween(900, easing = FastOutSlowInEasing)) { if (shownPlaying) 0f else 1f }
    val iconPaused = rememberSmooth(tween(420, easing = FastOutSlowInEasing)) { if (shownPlaying) 0f else 1f }
    val songText = rememberSongSwap(nowPlaying, motion)
    val cover = rememberCoverSwap(nowPlaying, motion)
    val coverTint = rememberCoverTint(nowPlaying)
    // Sin color propio se apaga el tinte, no se funde a negro.
    val lastTint = remember { mutableStateOf(Color.Black) }
    LaunchedEffect(coverTint) { snapshotFlow { coverTint.value }.collectLatest { if (it != null) lastTint.value = it } }
    val tint = rememberSmoothColor(tween(1_100, easing = FastOutSlowInEasing)) { lastTint.value }
    val tinted = rememberSmooth(tween(1_100, easing = FastOutSlowInEasing)) { if (coverTint.value == null) 0f else 1f }
    val likedFill = rememberSmooth(tween(420, easing = FastOutSlowInEasing)) { if (nowPlaying.value?.liked == true) 1f else 0f }
    // Entre un tema y otro la app retira un instante el "Me gusta": el corazón no parpadea por eso.
    var canLike by remember { mutableStateOf(nowPlaying.value?.canLike == true) }
    LaunchedEffect(nowPlaying) {
        snapshotFlow { nowPlaying.value?.canLike == true }.collectLatest {
            if (!it) delay(LIKE_SETTLE_MS)
            canLike = it
        }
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
    val shownLevel: () -> Float = if (demo) ::fakeVoice else level

    val latch = remember { NearTurnLatch() }
    val nearTurn = latch.update(
        guidance?.instruction, guidance?.distanceMeters,
        GuidanceParser.isNearTurn(guidance?.distanceMeters, ride.speedKmh)
    ) && !stale
    // Una tarjeta existe mientras siga su actividad: sin tema cargado no hay reproductor ni luz suya en el haz.
    val hasMusic = hasTrack && RideCard.Music in cards.shown
    val stored = cards.lastStored(if (hasTrack) setOf(RideCard.Music) else emptySet())
    val content = MainContent.of(guidance != null, stale, hasMusic)

    val talk by rememberUpdatedState(onTalk)
    val openMenu by rememberUpdatedState(onOpenMenu)
    val next by rememberUpdatedState(onNext)
    val previous by rememberUpdatedState(onPrevious)

    val playPause by rememberUpdatedState(onPlayPause)
    val cutsTurn by rememberUpdatedState(inTurn || demo)
    val tapMusic = {
        if (cutsTurn) {
            talk()
        } else {
            touched = true
            motion.tap()
            playPause()
        }
    }

    // Cuánto se está levantando con el dedo lo guardado, de 0 a 1.
    var lifted by remember { mutableFloatStateOf(0f) }
    val sliding = remember { mutableStateOf<CardSlide?>(null) }
    val hasStored by rememberUpdatedState(stored != null)
    // La luz que el haz tiene de una tarjeta: crece mientras entra o sale, y guardada queda tenue.
    val guest = rememberSmooth(spring(1f, 200f)) {
        maxOf(sliding.value?.light ?: 0f, if (hasStored) STORED_LIGHT + (1f - STORED_LIGHT) * lifted else 0f)
    }
    val guestColor = { lerp(Sky, lerp(tint.value, Color.White, 0.2f), tinted.value) }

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

        val musicTouch = Modifier.musicGestures(
            motion, SWIPE_UNITS * unitPx, onTap = tapMusic, onLongPress = { openMenu() }, onNext = { next() }, onPrevious = { previous() }
        )

        /** Hacia arriba trae la última tarjeta guardada. [onDown] es para cuando no hay una que agarrar. */
        @Composable
        fun Modifier.cardSwipe(onDown: () -> Unit = {}): Modifier {
            val step = STORE_UNITS * unitPx
            return verticalSwipe(
                onMove = { lifted = (-it / step).coerceIn(0f, 1f) },
                onEnd = { moved, _ ->
                    lifted = 0f
                    if (moved <= -step) stored?.let(onShowCard) else if (moved >= step) onDown()
                }
            )
        }

        /** Donde no hay ninguna tarjeta: tocar es hablar. Deslizar no cuenta como toque. */
        @Composable
        fun Background() = Box(
            Modifier.fillMaxSize()
                .pointerInput(Unit) { detectTapGestures(onTap = { talk() }, onLongPress = { openMenu() }) }
                .pointerInput(Unit) { detectHorizontalDragGestures { change, _ -> change.consume() } }
                .cardSwipe()
        )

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
        fun Progress(times: Float) {
            val song = nowPlaying.value?.takeIf { it.durationMs > 0 } ?: return
            var position by remember { mutableLongStateOf(song.positionNow()) }
            LaunchedEffect(song) {
                // Al cambiar de tema llega por un instante la posición del anterior: un salto se
                // muestra recién cuando se sostiene.
                if (abs(song.positionNow() - position) > 1_500) delay(JUMP_SETTLE_MS)
                while (true) {
                    position = song.positionNow()
                    if (!song.isPlaying) break
                    delay(1_000)
                }
            }
            // El segundero avanza de a pasos invisibles; al cambiar de tema, la barra se desliza.
            val target = (position.toFloat() / song.durationMs).coerceIn(0f, 1f)
            val fraction = remember { Animatable(target) }
            LaunchedEffect(target) {
                if (abs(target - fraction.value) < 0.03f) fraction.snapTo(target)
                else withContext(FullMotion) { fraction.animateTo(target, tween(650, easing = FastOutSlowInEasing)) }
            }
            Column(Modifier.fillMaxWidth()) {
                Canvas(Modifier.fillMaxWidth().height(u * 8f).ownLayer(u * 14f)) {
                    progressBar(14f * unitPx, unitPx, fraction.value, dim.value)
                }
                Row(Modifier.fillMaxWidth().padding(top = u * 10f), horizontalArrangement = Arrangement.SpaceBetween) {
                    Label(clock(position), times, Dim)
                    Label(clock(song.durationMs), times, Dim)
                }
            }
        }

        @Composable
        fun Cover(modifier: Modifier) {
            val shape = RoundedCornerShape(u * 14f)
            Canvas(modifier.graphicsLayer { this.shape = shape; clip = true }.border(u * 1.5f, GlassLine, shape)) {
                drawRect(Color(0xFF0A1017))
                val shown = cover.progress
                cover.previous?.let { cropped(it, 0f, 1f) }
                cover.current?.let { cropped(it, -cover.side * (1f - shown) * 0.08f * size.width, shown) }
                drawRect(Color.Black, alpha = 0.55f * dim.value)
            }
        }

        /** Sale y entra al cambiar de tema, corriéndose apenas hacia el lado del gesto. */
        fun Modifier.songText(fades: Boolean = false) = graphicsLayer {
            alpha = songText.alpha * if (fades) 1f - 0.4f * dim.value else 1f
            translationX = songText.shift * 26f * unitPx
            compositingStrategy = CompositingStrategy.ModulateAlpha
        }

        /**
         * Ocupa solo lo que mide el corazón, para que quede al ras de la tapa por arriba y de la barra por
         * la derecha. La zona de toque lo desborda parejo hacia todos lados.
         */
        @Composable
        fun LikeButton() = Box(Modifier.size(u * 40f, u * 35f), contentAlignment = Alignment.Center) {
            val liked by remember { derivedStateOf { nowPlaying.value?.liked == true } }
            Box(
                Modifier.requiredSize(u * 116f).clip(CircleShape).clickable(role = Role.Button, onClick = onLike)
                    .semantics { contentDescription = if (liked) "Quitar me gusta" else "Me gusta" }.graphicsLayer {
                        // Un latido al marcarlo.
                        val beat = 1f + 0.22f * sin(PI.toFloat() * likedFill.value)
                        scaleX = beat
                        scaleY = beat
                    }.drawBehind {

                val line = 3.5f * unitPx
                val shape = Size(40f * unitPx - line, 35f * unitPx - line)
                translate((size.width - shape.width) / 2f, (size.height - shape.height) / 2f) {
                    val path = heart(shape)
                    for (glow in 1..3) drawPath(path, Sky.copy(alpha = 0.06f), style = Stroke(line + glow * 3f * unitPx))
                    if (likedFill.value > 0f) drawPath(path, Sky, alpha = likedFill.value)
                    drawPath(path, Sky, style = Stroke(line))
                }
            })
        }

        /** El único botón: muestra el estado y acompaña al gesto. El toque lo recibe toda la tarjeta. */
        @Composable
        fun Hud(modifier: Modifier, scale: Float = 1f, reach: Float = 34f) =
            Canvas(modifier.graphicsLayer {}) { musicHud(unitPx * scale, iconPaused.value, motion, reach) }

        // Cada texto es una pieza aparte: al cambiar de tema se rehace solo ese renglón.
        /** Siempre un renglón: si no entra, se corta y va corriendo hacia la izquierda. */
        @Composable
        fun SongTitle(weight: FontWeight) = key(songText.title) {
            Label(
                songText.title.uppercase(), 40f, Color.White,
                Modifier.basicMarquee(MARQUEE_TIMES, repeatDelayMillis = MARQUEE_REST_MS), weight = weight
            )
        }

        @Composable
        fun SongArtist(size: Float, color: Color, modifier: Modifier = Modifier) =
            Label(songText.artist.capitalizeWords(), size, color, modifier)

        @Composable
        fun SongAlbum() = Label(songText.album.capitalizeWords(), 24f, Dim, Modifier.songText())

        /**
         * Título, artista, me gusta, disco, avance y el botón. Las mayúsculas del título y el corazón
         * empiezan justo en el borde de arriba, sin el aire del renglón, para alinearse con la tapa.
         */
        @Composable
        fun SongDetails(modifier: Modifier) {
            Column(modifier) {
                Row(Modifier.height(u * 38f), verticalAlignment = Alignment.Top) {
                    Box(Modifier.weight(1f).songText(fades = true).capsAtTop(u * (40f * CAP_HEIGHT))) { SongTitle(FontWeight.Bold) }
                    if (canLike) {
                        Box(Modifier.width(u * 24f))
                        LikeButton()
                    }
                }
                SongArtist(29f, Color(0xFF9FB1C3), Modifier.padding(top = u * 4f).songText())
                Box(Modifier.weight(1f))
                // Un renglón fijo: si el tema no trae disco, lo demás no se mueve.
                SongAlbum()
                Box(Modifier.weight(1f))
                Progress(24f)
                Hud(Modifier.fillMaxWidth().height(u * 110f))
            }
        }

        @Composable
        fun MusicLandscape() {
            Row(Modifier.fillMaxSize().cardGlass({ tint.value }, { tinted.value * (1f - 0.5f * dim.value) })) {
                Cover(Modifier.padding(u * 29f).fillMaxHeight().aspectRatio(1f))
                // Mismo margen que la tapa arriba y a los costados. Abajo se descuenta el lugar para las
                // ondas, así el botón termina donde termina la tapa.
                SongDetails(
                    Modifier.weight(1f).fillMaxHeight().padding(end = u * 29f, top = u * 29f, bottom = u * 3f)
                )
            }
        }

        @Composable
        fun MusicPortrait() {
            Column(
                Modifier.fillMaxSize().cardGlass({ tint.value }, { tinted.value * (1f - 0.5f * dim.value) })
                    .padding(start = u * 37f, end = u * 37f, top = u * 37f, bottom = u * 11.5f)
            ) {
                Cover(Modifier.fillMaxWidth().aspectRatio(1f))
                SongDetails(Modifier.fillMaxWidth().weight(1f).padding(top = u * 37f))
            }
        }

        /** Navegando en vertical: tema, artista, botón y avance, debajo del mapa. */
        @Composable
        fun MusicStrip() {
            Column(
                Modifier.fillMaxSize().background(Panel).padding(horizontal = u * 37f),
                verticalArrangement = Arrangement.Center
            ) {
                Row(Modifier.padding(bottom = u * 22f), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).songText(fades = true)) {
                        SongTitle(FontWeight.Medium)
                        SongArtist(31f, Soft)
                    }
                    // Del ancho del ícono, al ras de la barra; las flechas se corren menos para no salirse.
                    Box(Modifier.padding(start = u * 60f).size(u * 38f, u * 80f), contentAlignment = Alignment.Center) {
                        Hud(Modifier.requiredSize(u * 400f, u * 84f), scale = 0.75f, reach = 8f)
                    }
                }
                Progress(23f)
            }
        }

        /** Navegando en horizontal: un renglón arriba; si no entra, va corriendo. */
        @Composable
        fun MusicTicker(modifier: Modifier) {
            val song = nowPlaying.value ?: return
            Row(modifier, verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.padding(end = u * 13f).size(u * 26f, u * 28f)) { drawPath(note(size), Sky) }
                val text = remember(song.title, song.artist, song.album) {
                    buildAnnotatedString {
                        withStyle(SpanStyle(color = Color(0xFFC3E3EE))) { append(song.title.uppercase()) }
                        if (song.artist.isNotBlank()) append(" · ${song.artist.capitalizeWords()}")
                        if (song.album.isNotBlank()) append(" — ${song.album.capitalizeWords()}")
                    }
                }
                val font = with(density) { (u * 26f).toSp() }
                Text(
                    text, color = Soft, fontSize = font, lineHeight = font * 1.16f, letterSpacing = font * 0f, maxLines = 1, softWrap = false,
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

        /** Modelo del intercomunicador y si está conectado: se distingue por el color y por la forma. */
        @Composable
        fun Helmet(modifier: Modifier) {
            Row(
                modifier.semantics { contentDescription = "$helmetName ${if (helmetConnected) "conectado" else "desconectado"}" },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Label(helmetName, 27f, Dim, Modifier.widthIn(max = u * 270f))
                Canvas(Modifier.padding(start = u * 12f).size(u * 16f)) {
                    if (helmetConnected) drawCircle(Connected)
                    else drawCircle(Disconnected, radius = size.minDimension / 2 - 1.5f * unitPx, style = Stroke(3f * unitPx))
                }
            }
        }

        @Composable
        fun Battery(modifier: Modifier) {
            val color = if (battery <= LOW_BATTERY) Amber else Dim
            Row(modifier, verticalAlignment = Alignment.CenterVertically) {
                Label("$battery%", 27f, color)
                Canvas(Modifier.padding(start = u * 12f).size(u * 42f, u * 21f)) { batteryIcon(unitPx, battery / 100f, color) }
            }
        }

        /** Marco de vidrio en la posición del diseño, para lo que lleva mapa. */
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

        /**
         * Una tarjeta que se guarda en el haz, con su borde de abajo a [bottom] unidades del de la
         * pantalla. [touch] son sus otros gestos.
         */
        @Composable
        fun BeamCard(card: RideCard, x: Float, bottom: Float, tall: Float, touch: Modifier, content: @Composable () -> Unit) {
            val shape = RoundedCornerShape(u * 24f)
            val slide = rememberCardSlide()
            DisposableEffect(slide) {
                sliding.value = slide
                onDispose { if (sliding.value === slide) sliding.value = null }
            }
            // Los gestos van por fuera de la capa que se mueve: si no, la tarjeta correría al dedo.
            Box(
                Modifier.align(Alignment.BottomStart).offset(u * x, -u * bottom).size(width - u * (x * 2), u * tall)
                    .then(touch)
                    .slideToBeam(slide, STORE_UNITS * unitPx, bottom * unitPx) { onStoreCard(card) }
                    .clip(shape).border(u * 2f, GlassLine, shape)
            ) {
                content()
                CardGlow(slide, guestColor, Modifier.fillMaxSize())
            }
        }

        // Va primero: lo que toman las tarjetas o el corazón no llega hasta acá.
        Background()

        // ---- Franja de arriba ----
        val side = if (landscape) 76f else 45f
        val top = if (landscape) 20f else 72f
        val routing = content == MainContent.Route || content == MainContent.RouteLost
        val center = Modifier.align(Alignment.TopCenter).padding(top = u * top)
        // Navegando en horizontal, el tema va en el medio y el casco se corre al lado de la hora.
        val ticker = routing && landscape && hasMusic && shownPlaying
        Row(Modifier.offset(u * side, u * top)) {
            Label(time, 27f, Dim)
            if (ticker) Helmet(Modifier.padding(start = u * 32f))
        }
        if (ticker) MusicTicker(center) else Helmet(center)
        if (battery >= 0) Battery(Modifier.align(Alignment.TopEnd).padding(end = u * side, top = u * top))
        // Navegando en horizontal ya está en el panel de la ruta.
        if (!(routing && landscape)) LowFuel(26f, Modifier.align(Alignment.TopCenter).padding(top = u * (top + 31f)))

        // ---- Lo que ocupa la pantalla ----
        val guide = guidance.takeIf { content == MainContent.Route }
        // En vertical: la música lo más cerca posible del haz, y la ruta con todo el resto.
        val routeBottom = if (hasMusic) STRIP_BOTTOM + STRIP_HEIGHT + 30f else ROUTE_BOTTOM
        when {
            routing && landscape -> {
                Card(76f, 80f, 76f, 40f) { RouteLandscape(guide) }
                // Encima del mapa, para que no se quede con los toques. Acá no hay tarjeta de música:
                // deslizar en cualquier lado cambia de tema, la guarda o la trae.
                Box(
                    Modifier.fillMaxSize().musicGestures(
                        motion, SWIPE_UNITS * 2 * unitPx, onTap = { talk() }, onLongPress = { openMenu() },
                        onNext = { next() }, onPrevious = { previous() }
                    ).cardSwipe(onDown = { onStoreCard(RideCard.Music) })
                )
            }
            routing -> {
                Card(37f, 133f, 37f, routeBottom) { RoutePortrait(guide) }
                // Otra vez, encima del mapa: si no, se quedaría con los toques.
                Background()
                if (hasMusic) BeamCard(RideCard.Music, 37f, STRIP_BOTTOM, STRIP_HEIGHT, musicTouch) { MusicStrip() }
            }
            choices.isNotEmpty() -> Unit
            content == MainContent.Music -> {
                // Centrada en el lugar libre: entre la franja de arriba y la luz de abajo.
                val cardHeight = if (landscape) 425f else 954f
                val barBottom = top + 26f
                val room = height / u - barBottom - BEAM_REST_HEIGHT
                val y = barBottom + (room - cardHeight) / 2f
                // En horizontal queda lugar a los costados para tocar y hablarle al copiloto.
                val margin = if (landscape) ((width / u - 1000f) / 2f).coerceAtLeast(76f) else 37f
                BeamCard(RideCard.Music, margin, height / u - y - cardHeight, cardHeight, musicTouch) {
                    if (landscape) MusicLandscape() else MusicPortrait()
                }
            }
        }
        if (choices.isNotEmpty()) {
            // Navegando, la pregunta tapa el mapa pero deja a la vista la maniobra.
            val area = when {
                !routing && landscape -> Modifier.offset(u * 185f, u * 90f).size(width - u * 370f, height - u * 200f)
                !routing -> Modifier.offset(u * 60f, u * 133f).size(width - u * 120f, height - u * 433f)
                landscape -> Modifier.offset(u * 464f, u * 84f).size(width - u * 544f, height - u * 128f)
                else -> Modifier.offset(u * 40f, u * 288f).size(width - u * 80f, height - u * (288f + routeBottom + 76f))
            }
            Choices(area.background(if (routing) Color(0xF2060A10) else Color.Transparent).padding(horizontal = u * 36f))
        }

        // ---- El copiloto: abajo de todo y a todo el ancho ----
        BeamView(
            mood = shownMood, level = shownLevel, unit = unitPx, guest = { guest.value }, guestColor = guestColor,
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(u * BEAM_HEIGHT)
        )

        AnimatedVisibility(menuOpen, enter = fadeIn(tween(180)), exit = fadeOut(tween(180))) {
            MenuPanel(menu, landscape, u, readBrightness, onStepBrightness, onCloseMenu)
        }
    }
}

/** Barra de avance con su resplandor; en pausa ([dim] en 1) queda gris y sin brillo. */
private fun DrawScope.progressBar(bleed: Float, unit: Float, fraction: Float, dim: Float) {
    val full = Size(size.width - bleed * 2, size.height - bleed * 2)
    val round = CornerRadius(full.height / 2)
    val at = Offset(bleed, bleed)
    drawRoundRect(Track, at, full, round)
    val done = Size((full.width * fraction).coerceAtLeast(full.height), full.height)
    for (step in 1..4) {
        val grow = step * 2.5f * unit
        drawRoundRect(
            Color(0xFF35C4FF).copy(alpha = 0.07f * (1f - dim)), at - Offset(grow, grow),
            Size(done.width + grow * 2, done.height + grow * 2), CornerRadius(full.height / 2 + grow)
        )
    }
    drawRoundRect(
        Brush.horizontalGradient(listOf(Color(0xFF20A0F9), Color(0xFF57F6FC)), bleed, bleed + done.width), at, done, round, alpha = 1f - dim
    )
    drawRoundRect(
        Brush.horizontalGradient(listOf(Color(0xFF46606F), Color(0xFF6B8796)), bleed, bleed + done.width), at, done, round, alpha = dim
    )
}

/** La imagen llena el lienzo sin deformarse, corrida [shift] píxeles y agrandada lo justo para no dejar borde. */
private fun DrawScope.cropped(image: androidx.compose.ui.graphics.ImageBitmap, shift: Float, alpha: Float) {
    val side = minOf(image.width / size.width, image.height / size.height)
    val part = IntSize((size.width * side).toInt(), (size.height * side).toInt())
    val zoom = 1f + 2f * abs(shift) / size.width
    withTransform({
        translate(left = shift)
        scale(zoom, zoom, center)
    }) {
        drawImage(
            image, IntOffset((image.width - part.width) / 2, (image.height - part.height) / 2), part,
            IntOffset.Zero, IntSize(size.width.roundToInt(), size.height.roundToInt()), alpha
        )
    }
}

private fun DrawScope.batteryIcon(unit: Float, level: Float, color: Color) {
    val body = Size(size.width - 5f * unit, size.height)
    val line = 2.5f * unit
    drawRoundRect(
        color, Offset(line / 2, line / 2), Size(body.width - line, body.height - line), CornerRadius(5f * unit), Stroke(line)
    )
    drawRoundRect(color, Offset(body.width + unit, size.height * 0.3f), Size(4f * unit, size.height * 0.4f), CornerRadius(1.5f * unit))
    val gap = 5f * unit
    drawRoundRect(
        color, Offset(gap, gap), Size((body.width - gap * 2) * level.coerceIn(0.06f, 1f), body.height - gap * 2), CornerRadius(1.5f * unit)
    )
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
/** Lo que se espera a que la música vuelva sola antes de mostrarla en pausa. */
private const val PAUSE_SETTLE_MS = 1_500L
private const val JUMP_SETTLE_MS = 250L
private const val LIKE_SETTLE_MS = 900L
private const val LOW_BATTERY = 20
/** Recorrido para cambiar de tema, en unidades del diseño: más que un roce del guante. */
private const val SWIPE_UNITS = 150f
/** Recorrido para guardar una tarjeta en el haz o traerla. */
private const val STORE_UNITS = 120f
/** Luz que le queda al haz mientras tiene una tarjeta guardada. */
private const val STORED_LIGHT = 0.3f
/**
 * En vertical, hasta dónde baja cada tarjeta. Las ondas del haz llegan a 118: pueden pasar por el
 * borde de abajo, pero no por lo que se lee.
 */
private const val STRIP_BOTTOM = 84f
private const val ROUTE_BOTTOM = 100f
/** La música debajo de la ruta, en vertical. */
private const val STRIP_HEIGHT = 218f
private const val CHOICES_LINGER_MS = 8_000L
private const val DEMO_STEP_MS = 5_000L
private const val TICKER_WIDTH = 368f
/** Alto de una mayúscula en la letra del sistema, respecto de su tamaño. */
private const val CAP_HEIGHT = 0.711f
/** Lo que se ve del haz en reposo. */
private const val BEAM_REST_HEIGHT = 30f
private const val MARQUEE_TIMES = Int.MAX_VALUE
/** Descanso entre pasadas: que se pueda leer sin llamar la atención todo el tiempo. */
private const val MARQUEE_REST_MS = 4_000
