package com.vectra.app.ui

/** Qué acompaña al cerebro en cada momento. Sin Android, para poder probarlo. */
data class MainContent(
    val maneuver: Boolean,
    /** Hay navegación, pero Maps dejó de actualizarla: mejor decirlo que mostrar un dato viejo. */
    val guidanceLost: Boolean,
    val speed: Boolean,
    val musicCard: Boolean,
    val progress: Boolean,
    /** Navegando, el tema solo se muestra unos segundos al cambiar. */
    val trackNotice: Boolean
) {
    companion object {
        fun of(
            navigating: Boolean,
            stale: Boolean,
            moving: Boolean,
            hasMusic: Boolean,
            trackJustChanged: Boolean,
            nearTurn: Boolean
        ): MainContent {
            val speed = moving || navigating
            val card = hasMusic && !navigating
            return MainContent(
                maneuver = navigating && !stale,
                guidanceLost = navigating && stale,
                speed = speed,
                musicCard = card,
                progress = card && !speed,
                trackNotice = hasMusic && navigating && trackJustChanged && !nearTurn
            )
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
