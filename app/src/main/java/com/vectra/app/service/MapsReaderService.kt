package com.vectra.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import com.vectra.app.admin.VectraAdminReceiver
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** Un resultado de la lista de Google Maps, tal como se lee en pantalla. */
data class MapsResult(val name: String, val distance: String, val status: String?, val address: String?) {

    fun meters(): Int? = com.vectra.app.ride.GuidanceParser.meters(distance)

    /** "FARMA24 · 1,4 km", para mostrar. */
    fun short(): String {
        val meters = meters() ?: return name
        return name + if (meters < 1000) " · $meters m" else " · ${"%.1f".format(meters / 1000f).replace('.', ',')} km"
    }

    /** "FARMA24, a 1,4 kilómetros, abierto las 24 horas." */
    fun spoken(): String {
        // Maps escribe "1.4 km", pero también "450.0 metros" cuando queda a menos de un kilómetro.
        val number = distance.takeWhile { it.isDigit() || it == '.' || it == ',' }.replace(',', '.')
        val inKm = distance.contains("k", ignoreCase = true)
        val spokenDistance = if (inKm) {
            "${number.removeSuffix(".0").replace('.', ',')} kilómetros"
        } else {
            "${number.toFloatOrNull()?.toInt() ?: number} metros"
        }
        val spokenStatus = status?.substringBefore("·")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        return listOfNotNull(name, "a $spokenDistance", spokenStatus).joinToString(", ") + "."
    }
}

/**
 * EXPERIMENTO: lee la lista de resultados de Google Maps y toca en ella, para decir las opciones
 * por voz y abrir la elegida. Solo mira la ventana de Google Maps.
 *
 * Depende de cómo Maps arma hoy su pantalla (lista "search_list_layout", botones "Cómo llegar" e
 * "Iniciar", en español). Si una actualización de Maps lo cambia, [readResults] devuelve una lista
 * vacía y quien llama usa otro camino.
 */
class MapsReaderService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    private val debugReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getBooleanExtra("read", false)) {
                readResults(max = 3, timeoutMs = 12_000L) { results ->
                    results.forEachIndexed { i, result -> Log.i(TAG, "Prueba de lectura ${i + 1}: ${result.spoken()}") }
                    if (results.isEmpty() && lastReadWasMute) restartMaps { Log.i(TAG, "Prueba: Maps reiniciado.") }
                }
            } else {
                dumpTree()
            }
        }
    }

    override fun onServiceConnected() {
        instance = this
        registerReceiver(debugReceiver, IntentFilter(ACTION_DEBUG_DUMP), Context.RECEIVER_EXPORTED)
        Log.i(TAG, "Lector de Maps conectado.")
    }

    override fun onDestroy() {
        instance = null
        handler.removeCallbacksAndMessages(null)
        try {
            unregisterReceiver(debugReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    // ---- Leer la lista ----

    private class Card(
        val result: MapsResult?,
        val sponsored: Boolean,
        val directions: AccessibilityNodeInfo?
    )

    /**
     * Espera a que Maps muestre resultados y devuelve hasta [max], sin los patrocinados, en el
     * orden de Maps. Baja por la lista si hace falta. Responde en el hilo principal; lista vacía
     * si no pudo leer nada antes de [timeoutMs].
     */
    /** La última lectura falló porque Maps mostraba resultados sin describirlos. */
    var lastReadWasMute = false
        private set

    /**
     * Saca Maps de pantalla (vuelve al tablero) y cierra su proceso, para que la próxima vez
     * arranque con el lector activo y describa sus resultados.
     */
    fun restartMaps(onDone: () -> Unit) {
        Log.i(TAG, "Reiniciando Maps para que describa sus resultados.")
        performGlobalAction(GLOBAL_ACTION_HOME)
        handler.postDelayed({
            stopMaps()
            handler.postDelayed(onDone, 700L)
        }, 1000L)
    }

    /**
     * Cierra el proceso de Maps. Android no deja que una app cierre a otra que se usó recién, así
     * que, como dueña del equipo, Vectra la oculta y la vuelve a mostrar: eso la detiene sin
     * tocar sus datos. Sin ese permiso se intenta el cierre común, que puede no alcanzar.
     */
    private fun stopMaps() {
        try {
            val dpm = getSystemService(DevicePolicyManager::class.java)
            if (dpm?.isDeviceOwnerApp(packageName) == true) {
                val admin = ComponentName(this, VectraAdminReceiver::class.java)
                dpm.setApplicationHidden(admin, MAPS_PACKAGE, true)
                dpm.setApplicationHidden(admin, MAPS_PACKAGE, false)
            } else {
                getSystemService(ActivityManager::class.java)?.killBackgroundProcesses(MAPS_PACKAGE)
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo reiniciar Maps.", e)
        }
    }

    fun readResults(max: Int, timeoutMs: Long, onDone: (List<MapsResult>) -> Unit) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        val found = LinkedHashMap<String, MapsResult>()
        var idlePolls = 0
        var scrolls = 0
        var mutePolls = 0
        lateinit var poll: Runnable
        poll = Runnable {
            val cards = readCards()
            val before = found.size
            cards.filter { !it.sponsored }.mapNotNull { it.result }.forEach { found.putIfAbsent(it.name, it) }
            idlePolls = if (found.size > before) 0 else idlePolls + 1
            val timedOut = SystemClock.uptimeMillis() >= deadline
            val exhausted = found.isNotEmpty() && scrolls >= 2 && idlePolls >= 3
            // La lista está en pantalla pero Maps no la describe: no tiene sentido seguir esperando.
            mutePolls = if (cards.isEmpty() && (resultList()?.childCount ?: 0) > 1) mutePolls + 1 else 0
            val mute = mutePolls >= MUTE_POLLS
            if (mute) Log.w(TAG, "Maps muestra resultados pero no los describe (arrancó sin lector activo).")
            if (found.size >= max || timedOut || exhausted || mute) {
                lastReadWasMute = mute && found.isEmpty()
                Log.i(TAG, "Leídos ${found.size} resultados de Maps en ${SystemClock.uptimeMillis() - (deadline - timeoutMs)} ms (bajadas=$scrolls).")
                onDone(found.values.take(max))
            } else {
                // Ya hay tarjetas pero faltan opciones: se baja por la lista.
                if (cards.isNotEmpty() && scrolls < MAX_SCROLLS) {
                    if (scrollList(forward = true)) scrolls++
                }
                Log.d(TAG, "Lectura: tarjetas=${cards.size}, patrocinadas=${cards.count { it.sponsored }}, leídas=${found.size}, bajadas=$scrolls")
                handler.postDelayed(poll, POLL_MS)
            }
        }
        handler.postDelayed(poll, POLL_MS)
    }

    /**
     * Toca "Cómo llegar" en la tarjeta de [name] y después "Iniciar". [onDone] recibe false si no
     * encontró la tarjeta o los botones a tiempo.
     */
    fun startNavigation(name: String, onDone: (Boolean) -> Unit) {
        val deadline = SystemClock.uptimeMillis() + NAVIGATE_TIMEOUT_MS
        var directionsTapped = false
        var steps = 0
        lateinit var poll: Runnable
        poll = Runnable {
            var finished: Boolean? = null
            if (!directionsTapped) {
                val card = readCards().firstOrNull { it.result?.name == name && it.directions != null }
                if (card != null) {
                    directionsTapped = card.directions?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                    Log.i(TAG, "Toque en Cómo llegar de \"$name\": $directionsTapped")
                } else {
                    // La tarjeta puede haber quedado arriba (al leer se bajó) o más abajo.
                    scrollList(forward = steps >= MAX_SCROLLS)
                    steps++
                }
            } else {
                val start = findClickable(START_LABELS)
                if (start != null) {
                    finished = start.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    Log.i(TAG, "Toque en Iniciar: $finished")
                }
            }
            when {
                finished != null -> onDone(finished)
                SystemClock.uptimeMillis() >= deadline -> {
                    Log.w(TAG, "No se pudo iniciar la navegación tocando la pantalla (cómoLlegar=$directionsTapped).")
                    onDone(false)
                }
                else -> handler.postDelayed(poll, POLL_MS)
            }
        }
        handler.post(poll)
    }

    private fun mapsRoot(): AccessibilityNodeInfo? =
        rootInActiveWindow?.takeIf { it.packageName == MAPS_PACKAGE }

    /**
     * Maps apila las búsquedas: cada una deja su lista en la ventana aunque quede tapada. La que
     * está a la vista es la última visible.
     */
    private fun resultList(): AccessibilityNodeInfo? {
        val lists = mapsRoot()?.findAccessibilityNodeInfosByViewId(RESULT_LIST_ID).orEmpty()
        if (lists.size != lastListCount) {
            lastListCount = lists.size
            Log.d(TAG, "Listas de resultados en la ventana: ${lists.map { "${it.isVisibleToUser}/${it.childCount}" }}")
        }
        return lists.lastOrNull { it.isVisibleToUser } ?: lists.lastOrNull()
    }

    private var lastListCount = -1

    /**
     * Mueve la lista una pantalla. Primero con la orden de accesibilidad; si Maps no la acepta
     * (pasa según cómo haya quedado el panel), con un deslizamiento sobre la lista.
     */
    private fun scrollList(forward: Boolean): Boolean {
        val list = resultList() ?: return false
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        if (list.performAction(action)) return true
        val bounds = Rect().also { list.getBoundsInScreen(it) }
        if (bounds.height() < 120) return false
        val x = bounds.centerX().toFloat()
        val low = bounds.bottom - bounds.height() * 0.15f
        val high = bounds.top + bounds.height() * 0.15f
        val path = Path().apply {
            moveTo(x, if (forward) low else high)
            lineTo(x, if (forward) high else low)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 260L))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    private fun readCards(): List<Card> {
        val list = resultList() ?: return emptyList()
        val listBounds = Rect().also { list.getBoundsInScreen(it) }
        val nodes = ArrayList<AccessibilityNodeInfo>()
        flatten(list, nodes)

        // Cada resultado es un botón del ancho de la lista; lo que sigue hasta el próximo es suyo.
        val groups = ArrayList<MutableList<AccessibilityNodeInfo>>()
        val bounds = Rect()
        for (node in nodes) {
            node.getBoundsInScreen(bounds)
            val startsCard = node.isClickable &&
                node.className?.toString()?.endsWith("Button") == true &&
                bounds.left <= listBounds.left + 2 && bounds.width() >= listBounds.width() - 2
            if (startsCard) groups += ArrayList<AccessibilityNodeInfo>()
            groups.lastOrNull()?.add(node)
        }

        return groups.map { group ->
            val texts = group.mapNotNull { it.text?.toString()?.trim()?.takeIf(String::isNotEmpty) }
            val sponsored = group.any {
                it.text?.contains(SPONSORED_LABEL) == true || it.contentDescription?.contains(SPONSORED_LABEL) == true
            }
            val name = texts.firstOrNull { it != SPONSORED_LABEL }
            val distanceIndex = texts.indexOfFirst { DISTANCE_REGEX.matches(it) }
            val result = if (name != null && distanceIndex > 0) {
                MapsResult(
                    name = name,
                    distance = texts[distanceIndex],
                    status = texts.firstOrNull { text -> STATUS_PREFIXES.any { text.startsWith(it) } },
                    address = texts.getOrNull(distanceIndex + 1)
                )
            } else {
                null
            }
            val directions = group.firstOrNull {
                it.isClickable && it.contentDescription?.toString() == DIRECTIONS_LABEL
            }
            Card(result, sponsored, directions)
        }
    }

    private fun flatten(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        out += node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { flatten(it, out) }
        }
    }

    private fun findClickable(labels: List<String>): AccessibilityNodeInfo? {
        val root = mapsRoot() ?: return null
        for (label in labels) {
            for (match in root.findAccessibilityNodeInfosByText(label).orEmpty()) {
                val exact = match.text?.toString() == label || match.contentDescription?.toString() == label
                if (!exact) continue
                var node: AccessibilityNodeInfo? = match
                while (node != null && !node.isClickable) node = node.parent
                if (node != null) return node
            }
        }
        return null
    }

    // ---- Diagnóstico ----

    private fun dumpTree() {
        val root = rootInActiveWindow
        if (root == null) {
            Log.i(TAG, "Sin ventana activa para leer.")
            return
        }
        Log.i(TAG, "---- ventana de ${root.packageName} ----")
        dump(root, 0)
        Log.i(TAG, "---- fin ----")
    }

    private fun dump(node: AccessibilityNodeInfo, depth: Int) {
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        if (text.isNotEmpty() || desc.isNotEmpty() || node.isClickable || node.isScrollable) {
            val bounds = Rect().also { node.getBoundsInScreen(it) }
            Log.i(
                TAG,
                "${"  ".repeat(depth.coerceAtMost(16))}[${node.className?.toString()?.substringAfterLast('.')}] " +
                    "id=${node.viewIdResourceName?.substringAfterLast('/')} c=${node.isClickable} s=${node.isScrollable} " +
                    "t='${text.take(120)}' d='${desc.take(200)}' $bounds"
            )
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { dump(it, depth + 1) }
        }
    }

    companion object {
        private const val TAG = "Vectra.MapsReader"
        /** Solo para diagnóstico: vuelca al registro lo que se ve en la ventana activa. */
        const val ACTION_DEBUG_DUMP = "com.vectra.app.DEBUG_MAPS_DUMP"

        private const val MAPS_PACKAGE = "com.google.android.apps.maps"
        private const val RESULT_LIST_ID = "$MAPS_PACKAGE:id/search_list_layout"
        private const val SPONSORED_LABEL = "Patrocinado"
        private const val DIRECTIONS_LABEL = "Cómo llegar"
        private val START_LABELS = listOf("Iniciar", "Iniciar navegación")
        private val STATUS_PREFIXES = listOf("Abierto", "Cerrado", "Abre", "Cierra")
        private val DISTANCE_REGEX = Regex("^\\d+([.,]\\d+)?\\s?(km|m|metros|kilómetros)$")

        private const val POLL_MS = 450L
        private const val MAX_SCROLLS = 6
        private const val MUTE_POLLS = 8
        private const val NAVIGATE_TIMEOUT_MS = 15_000L

        @Volatile
        var instance: MapsReaderService? = null
            private set
    }
}
