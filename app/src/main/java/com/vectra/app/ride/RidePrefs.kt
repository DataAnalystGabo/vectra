package com.vectra.app.ride

import android.content.Context

enum class AnnounceMode { ALL, PRIORITY, OFF }

/** Preferencias de ruta y mensajes. */
class RidePrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("vectra_ride", Context.MODE_PRIVATE)

    /** Kilómetros que rinde el tanque lleno; 0 si no se configuró. */
    var tankRangeKm: Int
        get() = prefs.getInt("tank_range_km", 0)
        set(value) = prefs.edit().putInt("tank_range_km", value.coerceIn(0, 2000)).apply()

    var totalMeters: Float
        get() = prefs.getFloat("since_refuel_m", 0f)
        set(value) = prefs.edit().putFloat("since_refuel_m", value).apply()

    /** Al empezar una navegación, pasar solo de Maps al tablero. */
    var autoDashboard: Boolean
        get() = prefs.getBoolean("auto_dashboard", true)
        set(value) = prefs.edit().putBoolean("auto_dashboard", value).apply()

    /** Navegar dentro de Vectra, con el mapa de Google; si no, en la app Google Maps. */
    var ownNavigation: Boolean
        get() = prefs.getBoolean("own_navigation", true)
        set(value) = prefs.edit().putBoolean("own_navigation", value).apply()

    var announceMode: AnnounceMode
        get() = AnnounceMode.entries.getOrElse(prefs.getInt("announce_mode", 1)) { AnnounceMode.PRIORITY }
        set(value) = prefs.edit().putInt("announce_mode", value.ordinal).apply()

    var priorityContacts: List<String>
        get() = prefs.getString("priority_contacts", null)?.let(::splitNames) ?: DEFAULT_CONTACTS
        set(value) = prefs.edit().putString("priority_contacts", value.joinToString(",")).apply()

    var quickReplies: List<String>
        get() = DEFAULT_REPLIES.mapIndexed { i, default ->
            prefs.getString("quick_reply_$i", null)?.takeIf { it.isNotBlank() } ?: default
        }
        set(value) = prefs.edit().apply {
            value.take(3).forEachIndexed { i, text -> putString("quick_reply_$i", text.trim()) }
        }.apply()

    companion object {
        val DEFAULT_CONTACTS = listOf("Mamá", "Papá", "Casa", "Amor", "Emergencia", "Trabajo")
        val DEFAULT_REPLIES = listOf("Estoy manejando, te escribo después.", "Ya estoy llegando.", "Dale.")
        fun splitNames(text: String) = text.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }
}
