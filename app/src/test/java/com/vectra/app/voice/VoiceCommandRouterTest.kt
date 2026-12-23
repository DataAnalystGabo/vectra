package com.vectra.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCommandRouterTest {

    @Test
    fun parsesPlayMusicVariantsIncludingRioplatenseAndMildAsrNoise() {
        val phrases = listOf(
            "activar la música",
            "Activar música",
            "poné música",
            "poneme música",
            "poner música",
            "pon en música",
            "con la música",
            "reproducir música",
            "dale play",
            "play",
            "música",
            "seguí la música",
            "arrancá la música",
            "reanudar música",
            "por favor poné la música"
        )
        phrases.forEach { input ->
            assertEquals(
                "Expected PlayMusic for '$input'",
                CopilotCommand.PlayMusic,
                VoiceCommandParser.parse(input)
            )
        }
    }

    @Test
    fun parsesPauseMusicBeforePlayMusic() {
        val phrases = listOf(
            "pausa",
            "pausá",
            "pausar la música",
            "para usar la música",
            "pará la música",
            "parar",
            "detener",
            "silencio",
            "frená la música",
            "cortá la música",
            "detener música",
            "apagá la música",
            "stop",
            "estop",
            "stop música"
        )
        phrases.forEach { input ->
            assertEquals(
                "Expected PauseMusic for '$input'",
                CopilotCommand.PauseMusic,
                VoiceCommandParser.parse(input)
            )
        }
    }

    @Test
    fun parsesNextAndPreviousTrackVariantsWithFuzzyTolerance() {
        assertEquals(CopilotCommand.NextTrack, VoiceCommandParser.parse("siguiente canción"))
        assertEquals(CopilotCommand.NextTrack, VoiceCommandParser.parse("siguente tema"))
        assertEquals(CopilotCommand.NextTrack, VoiceCommandParser.parse("cambiá de tema"))
        assertEquals(CopilotCommand.NextTrack, VoiceCommandParser.parse("pasá canción"))
        assertEquals(CopilotCommand.NextTrack, VoiceCommandParser.parse("otro tema"))
        assertEquals(CopilotCommand.PreviousTrack, VoiceCommandParser.parse("tema anterior"))
        assertEquals(CopilotCommand.PreviousTrack, VoiceCommandParser.parse("canción anterior"))
        assertEquals(CopilotCommand.PreviousTrack, VoiceCommandParser.parse("volvé al tema"))
    }

    @Test
    fun parseBestSelectsValidCommandFromSecondaryNBestHypotheses() {
        val (command, winner) = VoiceCommandParser.parseBest(
            listOf("como es esto", "poné la música", "pone música")
        )
        assertEquals(CopilotCommand.PlayMusic, command)
        assertEquals("poné la música", winner)
    }

    @Test
    fun returnsUnknownForUnmappedPhrases() {
        val result = VoiceCommandParser.parse("qué temperatura hace afuera")
        assertTrue(result is CopilotCommand.Unknown)
    }

    @Test
    fun recoversCommandsWhoseStartWasClipped() {
        listOf("de tema", "te tema", "gente tema", "ente canción", "guiente", "diente").forEach {
            assertEquals("Expected NextTrack for '$it'", CopilotCommand.NextTrack, VoiceCommandParser.parse(it))
        }
        listOf("terior", "interior", "terior tema").forEach {
            assertEquals("Expected PreviousTrack for '$it'", CopilotCommand.PreviousTrack, VoiceCommandParser.parse(it))
        }
    }

    @Test
    fun clippedFragmentsDoNotOverrideOtherCommands() {
        assertEquals(CopilotCommand.PlayMusic, VoiceCommandParser.parse("reproducir música"))
        assertEquals(CopilotCommand.PauseMusic, VoiceCommandParser.parse("pausa la música"))
        assertEquals(CopilotCommand.PreviousTrack, VoiceCommandParser.parse("volver de tema"))
        assertTrue(VoiceCommandParser.parse("de") is CopilotCommand.Unknown)
        assertTrue(VoiceCommandParser.parse("la gente del barrio") is CopilotCommand.Unknown)
    }

    @Test
    fun parsesNavigationCategories() {
        assertEquals(
            CopilotCommand.Navigate("estación de servicio", "estación de servicio"),
            VoiceCommandParser.parse("estación de servicio")
        )
        assertEquals(
            CopilotCommand.Navigate("estación de servicio", "estación de servicio"),
            VoiceCommandParser.parse("necesito nafta")
        )
        assertEquals(
            CopilotCommand.Navigate("café", "café"),
            VoiceCommandParser.parse("un café")
        )
        assertEquals(
            CopilotCommand.Navigate("comida", "restaurante"),
            VoiceCommandParser.parse("quiero comida")
        )
        assertEquals(
            CopilotCommand.Navigate("cajero", "cajero automático"),
            VoiceCommandParser.parse("necesito un cajero")
        )
        // Con "buscar" delante se ofrecen opciones en vez de ir directo al más cercano.
        assertEquals(
            CopilotCommand.SearchNearby("cajero", "cajeros", "atm", "cajero automático"),
            VoiceCommandParser.parse("buscar un cajero")
        )
        assertEquals(
            CopilotCommand.Navigate("farmacia", "farmacia"),
            VoiceCommandParser.parse("farmacia")
        )
    }

    @Test
    fun parsesSavedPlaces() {
        assertEquals(
            CopilotCommand.NavigateSaved(SavedPlace.HOME),
            VoiceCommandParser.parse("llevame a casa")
        )
        assertEquals(
            CopilotCommand.NavigateSaved(SavedPlace.WORK),
            VoiceCommandParser.parse("llevame al trabajo")
        )
    }

    @Test
    fun navigationDoesNotHijackMusicCommands() {
        assertEquals(CopilotCommand.NextTrack, VoiceCommandParser.parse("siguiente tema"))
        assertEquals(CopilotCommand.PauseMusic, VoiceCommandParser.parse("pausa"))
        assertEquals(CopilotCommand.PlayMusic, VoiceCommandParser.parse("poné música"))
    }

    @Test
    fun parsesRideAndMessageCommands() {
        val expected = mapOf(
            "cuánta nafta me queda" to CopilotCommand.FuelStatus,
            "autonomía" to CopilotCommand.FuelStatus,
            "cargué nafta" to CopilotCommand.TankFilled,
            "tanque lleno" to CopilotCommand.TankFilled,
            "terminar la navegación" to CopilotCommand.EndNavigation,
            "cuánto falta" to CopilotCommand.NavigationStatus,
            "volver al tablero" to CopilotCommand.ShowDashboard,
            "leer mensajes" to CopilotCommand.ReadMessages,
            "ver el mapa" to CopilotCommand.OpenMaps
        )
        expected.forEach { (phrase, command) -> assertEquals(phrase, command, VoiceCommandParser.parse(phrase)) }
        assertTrue(VoiceCommandParser.parse("cargar nafta") is CopilotCommand.Navigate)
    }

    @Test
    fun parsesCurrentTrackCommands() {
        listOf("me gusta", "me gusta este tema", "poné me gusta", "me gusta la canción").forEach {
            assertEquals(it, CopilotCommand.LikeTrack, VoiceCommandParser.parse(it))
        }
        listOf("qué está sonando", "qué suena", "qué tema es", "cómo se llama esta canción", "quién canta", "qué estoy escuchando").forEach {
            assertEquals(it, CopilotCommand.WhatsPlaying, VoiceCommandParser.parse(it))
        }
        assertTrue(VoiceCommandParser.parse("no me gusta") is CopilotCommand.Unknown)
        assertEquals(CopilotCommand.PlayMusic, VoiceCommandParser.parse("poné música que me gusta"))
        assertEquals(CopilotCommand.NextTrack, VoiceCommandParser.parse("cambiá este tema"))
        assertEquals(CopilotCommand.PlayMusic, VoiceCommandParser.parse("quiero escuchar música"))
    }

    @Test
    fun parsesYesAndNo() {
        assertEquals(0, VoiceCommandParser.parseYesNo("sí"))
        assertEquals(0, VoiceCommandParser.parseYesNo("dale leelo"))
        assertEquals(VoiceCommandParser.CHOICE_CANCEL, VoiceCommandParser.parseYesNo("no"))
        assertEquals(null, VoiceCommandParser.parseYesNo("farmacia"))
        assertTrue(VoiceCommandParser.isStrayAnswer("no"))
    }
}
