package com.vectra.copilot.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.Surface
import android.view.View
import com.vectra.copilot.R
import kotlin.math.PI
import kotlin.math.sin

/**
 * Pantalla de arranque: la imagen del diseño con su barra de carga animada.
 *
 * La barra no corre por tiempo fijo: cada etapa real del arranque fija un piso (lo ya cumplido)
 * y un techo (hasta dónde puede avanzar mientras espera la etapa siguiente). Hacia el piso sube
 * rápido; hacia el techo se acerca cada vez más lento, así nunca queda quieta ni se adelanta.
 *
 * La imagen se dibuja siempre en la posición natural (vertical) del teléfono, gire o no la
 * interfaz, y ocupando toda la pantalla: así coincide con el logo fijo que deja el encendido.
 *
 * Entra con un fundido desde negro: el color, las geometrías y la barra aparecen juntos.
 *
 * Movimiento del fondo, a propósito escaso: los cuatro signos más giran una vuelta y descansan,
 * el cartel respira apenas y un brillo recorre la parte llena de la barra.
 *
 * Es una vista simple, sin Compose ni almacenamiento, para poder usarla antes de que Android
 * habilite los datos del usuario.
 */
class BootSplashView(context: Context) : View(context) {

    private val background: Bitmap? = decode(R.drawable.boot_bg)
    private val barFull: Bitmap? = decode(R.drawable.boot_bar)
    private val plusSprites: List<Bitmap>
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val glowPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
    }
    // Bajada del logo: "COPILOT", chica y espaciada, debajo de la barra.
    private val taglinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF5EC4CA.toInt()
        textSize = 40f
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.62f
        typeface = try {
            androidx.core.content.res.ResourcesCompat.getFont(context, R.font.rajdhani_medium)
        } catch (e: Exception) {
            null
        }
    }
    private val taglineMarkPaint = Paint().apply { color = 0xFFD2544F.toInt() }
    private val shinePaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD) }
    private val dst = RectF()
    private val src = Rect()
    private var animStartAt = 0L

    init {
        // Los signos más se recortan del fondo para poder girarlos por separado.
        val bg = background
        plusSprites = if (bg == null) emptyList() else PLUS_CENTERS.map { (cx, cy) ->
            val x = (cx - PLUS_HALF).toInt()
            val y = (cy - PLUS_HALF).toInt()
            val size = (PLUS_HALF * 2).toInt()
            val sprite = Bitmap.createBitmap(bg, x, y, size, size)
            Canvas(bg).drawRect(
                x.toFloat(), y.toFloat(), (x + size).toFloat(), (y + size).toFloat(),
                Paint().apply { color = Color.BLACK }
            )
            sprite
        }
    }

    private var floor = 0f
    private var ceiling = 0f
    private var tauMs = 1f
    private var lastFrameAt = 0L
    private var onFull: (() -> Unit)? = null

    /** Avance dibujado, de 0 a 1. */
    var shown = 0f
        private set

    init {
        setBackgroundColor(Color.BLACK)
    }

    private fun decode(id: Int): Bitmap? = try {
        BitmapFactory.decodeResource(resources, id, BitmapFactory.Options().apply {
            inScaled = false
            inMutable = true
        })
    } catch (_: Throwable) {
        null
    }

    /** Arranca dibujando en [value], sin animar hasta ahí. */
    fun startAt(value: Float) {
        shown = value.coerceIn(0f, 1f)
        floor = shown
        ceiling = shown
        invalidate()
    }

    /**
     * Etapa cumplida: sube enseguida hasta [reached] y sigue acercándose a [limit] mientras
     * dura la etapa siguiente, que se espera tarde unos [expectedMs].
     */
    fun stage(reached: Float, limit: Float, expectedMs: Long) {
        floor = maxOf(floor, reached).coerceIn(0f, 1f)
        ceiling = maxOf(limit, floor).coerceIn(0f, 1f)
        tauMs = (expectedMs / 2.5f).coerceAtLeast(1f)
        postInvalidateOnAnimation()
    }

    /** Todo listo: completa la barra y avisa cuando llegó al final. */
    fun complete(whenFull: () -> Unit) {
        onFull = whenFull
        stage(1f, 1f, 1)
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameAt == 0L) 0f else (now - lastFrameAt).coerceAtMost(100L).toFloat()
        lastFrameAt = now
        if (shown < floor) {
            shown = minOf(floor, shown + (floor - shown) * (dt / CATCH_UP_MS) + dt * MIN_SPEED)
        } else if (shown < ceiling) {
            shown += (ceiling - shown) * (dt / tauMs).coerceAtMost(1f)
        }

        if (animStartAt == 0L) animStartAt = now
        val t = (now - animStartAt) / 1000f

        val bg = background
        if (bg != null) {
            canvas.save()
            // Lienzo en la posición natural del teléfono, aunque la interfaz esté girada.
            var natW = width.toFloat()
            var natH = height.toFloat()
            when (display?.rotation) {
                Surface.ROTATION_90 -> {
                    canvas.translate(0f, height.toFloat()); canvas.rotate(-90f)
                    natW = height.toFloat(); natH = width.toFloat()
                }
                Surface.ROTATION_270 -> {
                    canvas.translate(width.toFloat(), 0f); canvas.rotate(90f)
                    natW = height.toFloat(); natH = width.toFloat()
                }
                Surface.ROTATION_180 -> {
                    canvas.translate(width.toFloat(), height.toFloat()); canvas.rotate(180f)
                }
                else -> Unit
            }
            val scale = minOf(natW / DESIGN_W, natH / DESIGN_H)
            canvas.translate((natW - DESIGN_W * scale) / 2f, (natH - DESIGN_H * scale) / 2f)
            canvas.scale(scale, scale)
            // Desde acá todo se dibuja en las medidas del diseño (720 x 1600).
            // Un instante en negro antes de aparecer: en ese margen vuelve la luz de la pantalla.
            val intro = ((t - INTRO_HOLD_S) / INTRO_S).coerceIn(0f, 1f)
            val reveal = intro * intro * (3f - 2f * intro)
            dst.set(0f, 0f, DESIGN_W, DESIGN_H)
            if (reveal < 1f) {
                // Entrada: al tomar Android la pantalla hay un corte a negro que no se puede
                // evitar. En vez de volver al gris, la pantalla completa emerge desde ese negro.
                canvas.saveLayerAlpha(0f, 0f, DESIGN_W, DESIGN_H, (255 * reveal).toInt())
            } else {
                canvas.save()
            }
            canvas.drawBitmap(bg, null, dst, paint)

            // El espaciado también se suma tras la última letra: se compensa para centrar.
            val taglineShift = taglinePaint.textSize * taglinePaint.letterSpacing / 2f
            canvas.drawText(TAGLINE, DESIGN_W / 2f + taglineShift, TAGLINE_BASELINE, taglinePaint)
            val half = taglinePaint.measureText(TAGLINE) / 2f
            canvas.drawRect(DESIGN_W / 2f - half - 26f, TAGLINE_BASELINE - 27f, DESIGN_W / 2f - half - 20f, TAGLINE_BASELINE, taglineMarkPaint)
            canvas.drawRect(DESIGN_W / 2f + half + 20f, TAGLINE_BASELINE - 27f, DESIGN_W / 2f + half + 26f, TAGLINE_BASELINE, taglineMarkPaint)

            // El cartel respira: un leve aumento de brillo, lento.
            glowPaint.alpha = (GLOW_MAX_ALPHA * (0.5f - 0.5f * kotlin.math.cos(2f * PI.toFloat() * t / GLOW_PERIOD_S))).toInt()
            src.set(LOGO_LEFT, LOGO_TOP, LOGO_RIGHT, LOGO_BOTTOM)
            dst.set(LOGO_LEFT.toFloat(), LOGO_TOP.toFloat(), LOGO_RIGHT.toFloat(), LOGO_BOTTOM.toFloat())
            canvas.drawBitmap(bg, src, dst, glowPaint)

            // Signos más: una vuelta completa y un descanso, de a pares alternados.
            plusSprites.forEachIndexed { i, sprite ->
                val (cx, cy) = PLUS_CENTERS[i]
                val phase = (t + if (i == 0 || i == 3) 0f else PLUS_CYCLE_S / 2f) % PLUS_CYCLE_S
                val k = (phase / PLUS_SPIN_S).coerceIn(0f, 1f)
                val eased = k * k * (3f - 2f * k)
                canvas.save()
                canvas.rotate(360f * eased, cx, cy)
                canvas.drawBitmap(sprite, cx - PLUS_HALF, cy - PLUS_HALF, paint)
                canvas.restore()
            }

            barFull?.let { bar ->
                val barLeft = DESIGN_W * BAR_X0
                val fillRight = DESIGN_W * (BAR_X0 + (BAR_X1 - BAR_X0) * shown)
                canvas.save()
                canvas.clipRect(barLeft, BAR_Y0, fillRight, BAR_Y0 + bar.height)
                dst.set(0f, BAR_Y0, DESIGN_W, BAR_Y0 + bar.height)
                canvas.drawBitmap(bar, null, dst, paint)
                // Un brillo recorre lo ya cargado y descansa.
                val sweep = (t % SHINE_CYCLE_S) / SHINE_RUN_S
                if (sweep <= 1f && fillRight - barLeft > SHINE_WIDTH) {
                    val x = barLeft - SHINE_WIDTH + (fillRight - barLeft + SHINE_WIDTH) * sweep
                    shinePaint.shader = LinearGradient(
                        x, 0f, x + SHINE_WIDTH, 0f,
                        intArrayOf(0x00FFFFFF, 0x38FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP
                    )
                    canvas.drawRect(x, BAR_Y0 + BAR_INNER_TOP, x + SHINE_WIDTH, BAR_Y0 + BAR_INNER_BOTTOM, shinePaint)
                }
                canvas.restore()
            }
            canvas.restore()
            canvas.restore()
        }

        if (shown >= 0.999f && onFull != null) {
            val done = onFull
            onFull = null
            post { done?.invoke() }
        } else {
            // El fondo siempre tiene algo de movimiento, así que se redibuja mientras esté a la vista.
            postInvalidateOnAnimation()
        }
    }

    companion object {
        /** Las imágenes fijas del encendido no tienen barra: la carga empieza de cero. */
        const val AFTER_BOOTLOADER = 0f
        /** Android ya cargó y está esperando habilitar el almacenamiento. */
        const val WAITING_STORAGE = 0.50f
        /** Almacenamiento habilitado: se abre la app. */
        const val APP_STARTING = 0.62f
        /** La app ya creó sus ayudantes y está dibujando. */
        const val APP_DRAWING = 0.92f

        /** Canal que la pantalla de inicio le pasa a la app cuando viene del encendido. */
        const val EXTRA_SPLASH_LINK = "com.vectra.copilot.BOOT_SPLASH_LINK"
        /** Dentro del aviso de la app: por dónde contestarle cuando la barra llegó al final. */
        const val KEY_REPLY = "reply"

        private const val INTRO_HOLD_S = 0.35f
        private const val INTRO_S = 1.0f
        private const val TAGLINE = "COPILOT"
        private const val TAGLINE_BASELINE = 978f
        private const val DESIGN_W = 720f
        private const val DESIGN_H = 1600f
        private const val BAR_X0 = 0.15625f
        private const val BAR_X1 = 0.87649f
        private const val BAR_Y0 = 868f
        private const val BAR_INNER_TOP = 18f
        private const val BAR_INNER_BOTTOM = 38f
        private const val SHINE_WIDTH = 110f
        private const val SHINE_RUN_S = 1.3f
        private const val SHINE_CYCLE_S = 3.2f

        private const val LOGO_LEFT = 70
        private const val LOGO_TOP = 606
        private const val LOGO_RIGHT = 650
        private const val LOGO_BOTTOM = 866
        private const val GLOW_MAX_ALPHA = 60
        private const val GLOW_PERIOD_S = 3.6f

        private val PLUS_CENTERS = listOf(155.5f to 212.7f, 563.6f to 212.6f, 155.6f to 1433.2f, 564.2f to 1432.6f)
        private const val PLUS_HALF = 16f
        private const val PLUS_SPIN_S = 1.4f
        private const val PLUS_CYCLE_S = 5.0f
        private const val CATCH_UP_MS = 140f
        private const val MIN_SPEED = 0.0004f
    }
}
