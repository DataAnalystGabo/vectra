package com.vectra.app.ui

/** Qué ocupa la pantalla en cada momento. Sin Android, para poder probarlo. */
enum class MainContent {
    /** Nada en curso: solo la hora, la batería y el haz. */
    Idle,
    /** Andando sin ruta ni música. */
    Speed,
    /** Música sin ruta: la tarjeta grande. */
    Music,
    /** Ruta en curso: ocupa toda la pantalla y la música pasa a segundo plano. */
    Route,
    /** Hay ruta, pero dejó de actualizarse: mejor decirlo que mostrar un dato viejo. */
    RouteLost;

    companion object {
        fun of(navigating: Boolean, stale: Boolean, moving: Boolean, hasMusic: Boolean): MainContent = when {
            navigating && stale -> RouteLost
            navigating -> Route
            hasMusic -> Music
            moving -> Speed
            else -> Idle
        }
    }
}

/**
 * "Giro cerca" sin parpadeos: una vez que avisa, se mantiene hasta pasar a otra maniobra, aunque la
 * velocidad suba y baje en el tránsito.
 */
class NearTurnLatch {
    private var instruction: String? = null
    private var latched = false

    fun update(instruction: String?, meters: Int?, near: Boolean): Boolean {
        if (instruction != this.instruction) {
            this.instruction = instruction
            latched = false
        }
        if (instruction == null || meters == null || meters > RELEASE_METERS && !near) latched = false
        if (near) latched = true
        return latched
    }

    private companion object {
        const val RELEASE_METERS = 400
    }
}
