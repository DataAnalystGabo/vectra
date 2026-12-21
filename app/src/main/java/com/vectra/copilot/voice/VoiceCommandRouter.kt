package com.vectra.copilot.voice

import android.util.Log
import com.vectra.copilot.audio.AudioDuckingController
import com.vectra.copilot.audio.MusicReturn
import com.vectra.copilot.audio.AudioHelper
import com.vectra.copilot.media.MapsNavigationHelper
import com.vectra.copilot.media.MusicControllerHelper
import com.vectra.copilot.media.NearbyPlacesFinder
import com.vectra.copilot.service.MapsReaderService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.Normalizer
import kotlin.math.min

sealed interface CopilotCommand {
    data object PlayMusic : CopilotCommand
    data object PauseMusic : CopilotCommand
    data object NextTrack : CopilotCommand
    data object PreviousTrack : CopilotCommand
    data class Navigate(val label: String, val query: String) : CopilotCommand
    data class NavigateSaved(val place: SavedPlace) : CopilotCommand
    /** Buscar lugares cercanos, leer los primeros y dejar elegir uno por voz. */
    data class SearchNearby(val label: String, val plural: String, val amenity: String, val query: String) : CopilotCommand
    data object OpenMaps : CopilotCommand
    data class Unknown(val rawText: String) : CopilotCommand
}

enum class SavedPlace { HOME, WORK }

data class CommandExecutionFeedback(
    val commandLabel: String,
    val detail: String,
    val timestampMillis: Long = System.currentTimeMillis()
)

/**
 * Parser inteligente de comandos en español / rioplatense con soporte para:
 * - Múltiples hipótesis N-best ([parseBest]).
 * - Coincidencia por raíces/intenciones (verbos + sustantivos de audio).
 * - Tolerancia fuzzy (distancia de Levenshtein <= 1) para compensar audio 8 kHz (SCO) o ruido.
 */
object VoiceCommandParser {

    /**
     * Frases de comandos candidatas para restringir la gramática de Vosk (se filtran
     * contra graph/words.txt al cargar el modelo, incluyendo variantes con y sin tilde).
     */
    val VOSK_COMMAND_GRAMMAR_CANDIDATES: List<String> = listOf(
        // Activar / Reproducir música
        "música",
        "musica",
        "poner música",
        "poner la música",
        "poné música",
        "poné la música",
        "pone música",
        "pone la música",
        "pon música",
        "pon la música",
        "activar música",
        "activar la música",
        "activa música",
        "activa la música",
        "reproducir",
        "reproducir música",
        "reproducir la música",
        "seguir música",
        "seguir la música",
        "seguí la música",
        "reanudar música",
        "reanudar la música",
        "escuchar música",
        "iniciar música",
        "iniciar la música",
        "prender música",
        "prender la música",
        "encender música",
        "encender la música",
        "arrancar la música",
        "play",
        "dale play",
        // Pausar / Detener música
        "pausa",
        "pausar",
        "pausar música",
        "pausar la música",
        "pausa la música",
        "parar",
        "pará",
        "parar música",
        "parar la música",
        "pará la música",
        "para la música",
        "detener",
        "detener música",
        "detener la música",
        "apagar música",
        "apagar la música",
        "silencio",
        "silenciar",
        "silenciar música",
        "frenar",
        "frenar la música",
        "cortar la música",
        "basta",
        "stop",
        // Siguiente tema
        "siguiente",
        "siguiente tema",
        "siguiente canción",
        "próxima",
        "proxima",
        "próximo",
        "proximo",
        "próxima canción",
        "próximo tema",
        "cambiar tema",
        "cambiar de tema",
        "cambia de tema",
        "cambiar canción",
        "cambiar de canción",
        "pasar tema",
        "pasar de tema",
        "pasar canción",
        "otro tema",
        "otra canción",
        "adelantar tema",
        "adelantar canción",
        // Tema anterior
        "anterior",
        "tema anterior",
        "canción anterior",
        "volver tema",
        "volver canción",
        "atrás",
        "atras",
        // Navegación (Google Maps)
        "casa",
        "llevame a casa",
        "a casa",
        "hogar",
        "trabajo",
        "llevame al trabajo",
        "al trabajo",
        "oficina",
        "estación de servicio",
        "estacion de servicio",
        "nafta",
        "combustible",
        "gasolinera",
        "surtidor",
        "café",
        "cafe",
        "cafetería",
        "cafeteria",
        "comida",
        "comer",
        "restaurante",
        "cajero",
        "cajero automático",
        "cajero automatico",
        "farmacia",
        "llevame",
        "buscar",
        "necesito",
        // Búsqueda con opciones y elección por voz
        "farmacias",
        "buscar farmacia",
        "buscar farmacias",
        "busca farmacias",
        "buscame farmacias",
        "buscar cajeros",
        "buscar nafta",
        "buscar estación de servicio",
        "buscar café",
        "buscar restaurantes",
        "uno",
        "dos",
        "tres",
        "la uno",
        "la dos",
        "la tres",
        "primera",
        "segunda",
        "tercera",
        "la primera",
        "la segunda",
        "la tercera",
        "primero",
        "segundo",
        "tercero",
        "cancelar",
        "ninguna",
        "mapa",
        "mapas",
        "abrir mapa",
        "abrir mapas",
        "abrir el mapa"
    )

    private val DIACRITICS_REGEX = "\\p{InCombiningDiacriticalMarks}+".toRegex()
    private val NON_ALPHANUMERIC_REGEX = "[^a-z0-9\\s]".toRegex()
    private val MULTI_SPACE_REGEX = "\\s+".toRegex()

    private val AUDIO_NOUN_STEMS = listOf("music", "tema", "cancio", "pista", "sonid", "audio")

    private val PAUSE_STANDALONE_TOKENS = setOf(
        "stop", "estop", "stope", "parar", "para", "detener", "detene",
        "frenar", "frena", "silencio", "silenciar", "basta"
    )

    private val PAUSE_VERB_STEMS = listOf(
        "paus", "stop", "parar", "para", "deten", "apag", "silenci", "calla", "fren", "cort"
    )

    private val NEXT_EXACT_TOKENS = setOf(
        "siguiente", "siguientes", "proxima", "proximo", "skip", "adelanta", "adelantar"
    )

    private val NEXT_VERB_STEMS = listOf("cambi", "pasa", "otro", "otra", "adelant")

    private val PREVIOUS_EXACT_TOKENS = setOf("anterior", "anteriores")

    // Restos de "siguiente" cuando el micrófono pierde el comienzo ("siguiente tema" -> "de tema").
    private val NEXT_CLIPPED_LEADS = setOf("guiente", "iente", "ente", "gente", "diente", "siente")
    private val NEXT_CLIPPED_LEADS_BEFORE_NOUN = NEXT_CLIPPED_LEADS + setOf("de", "te")

    // Restos de "anterior" ("anterior" -> "terior", "interior").
    private val PREVIOUS_CLIPPED_TOKENS = setOf("terior", "interior", "exterior", "rior")

    private val PREVIOUS_VERB_STEMS = listOf("volv", "regres", "atras", "retroced")

    private val PLAY_STANDALONE_TOKENS = setOf("musica", "music", "play", "reproducir", "reproduci")

    private val PLAY_VERB_STEMS = listOf(
        "pon", "activ", "reproduc", "inici", "arranc", "prend",
        "encend", "reanud", "segui", "seguir", "escuch", "play", "dale"
    )

    // Navegación: categorías de lugar cercano. Marcas puntuales (YPF/Shell) rara vez entran en el
    // modelo offline, así que combustible se resuelve siempre como búsqueda genérica.
    private val GAS_TOKENS = setOf(
        "nafta", "combustible", "gasolinera", "surtidor", "gnc", "gasoil",
        "ypf", "shell", "axion", "puma"
    )
    private val FOOD_TOKENS = setOf(
        "comida", "comer", "restaurante", "restaurant", "restoran", "restaurantes"
    )

    /**
     * Evalúa una lista ordenada de hipótesis N-best (de SpeechRecognizer) y devuelve el primer
     * comando válido reconocido junto con el texto de la hipótesis ganadora.
     */
    fun parseBest(candidates: List<String>): Pair<CopilotCommand, String> {
        val cleaned = candidates.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) {
            return CopilotCommand.Unknown("") to ""
        }
        for (candidate in cleaned) {
            val parsed = parse(candidate)
            if (parsed !is CopilotCommand.Unknown) {
                return parsed to candidate
            }
        }
        return CopilotCommand.Unknown(cleaned.first()) to cleaned.first()
    }

    fun parse(rawText: String): CopilotCommand {
        val normalized = normalize(rawText)
        if (normalized.isBlank()) return CopilotCommand.Unknown(rawText)

        val tokens = normalized.split(" ").filter { it.isNotEmpty() }
        val hasAudioNoun = tokens.any { token ->
            AUDIO_NOUN_STEMS.any { stem -> token.startsWith(stem) } ||
                isFuzzyMatch(token, "musica")
        }

        // 0. Navegación (Google Maps): se evalúa primero; su vocabulario no colisiona con música.
        matchesNavigation(normalized, tokens)?.let { return it }

        // 1. Pausar / Detener (siempre evaluar ANTES que Play para que "pausar música" no caiga en Play)
        if (matchesPause(normalized, tokens, hasAudioNoun)) {
            return CopilotCommand.PauseMusic
        }

        // 2. Siguiente tema
        if (matchesNext(tokens, hasAudioNoun)) {
            return CopilotCommand.NextTrack
        }

        // 3. Tema anterior
        if (matchesPrevious(tokens, hasAudioNoun)) {
            return CopilotCommand.PreviousTrack
        }

        // 4. Reproducir / Activar música
        if (matchesPlay(tokens, hasAudioNoun)) {
            return CopilotCommand.PlayMusic
        }

        return CopilotCommand.Unknown(rawText)
    }

    /** Respuesta a "¿cuál elegís?": 0, 1 o 2; [CHOICE_CANCEL] para cancelar; null si no es una elección. */
    fun parseChoice(rawText: String): Int? {
        val tokens = normalize(rawText).split(" ").filter { it.isNotEmpty() }
        for (token in tokens) {
            when (token) {
                "uno", "una", "1", "primera", "primero", "primer" -> return 0
                "dos", "2", "segunda", "segundo" -> return 1
                "tres", "3", "tercera", "tercero", "tercer" -> return 2
                "cancelar", "cancela", "ninguna", "ninguno", "nada" -> return CHOICE_CANCEL
            }
        }
        return null
    }

    const val CHOICE_CANCEL = -1

    private fun matchesNavigation(normalized: String, tokens: List<String>): CopilotCommand? {
        if (tokens.any { it == "mapa" || it == "mapas" || it == "maps" || it == "map" }) {
            return CopilotCommand.OpenMaps
        }
        // Con "buscar" delante de una categoría se leen opciones en vez de ir directo a la más cercana.
        if (tokens.any { it.startsWith("busc") }) {
            if (normalized.contains("estacion de servicio") || tokens.any { it in GAS_TOKENS }) {
                return CopilotCommand.SearchNearby("estación de servicio", "estaciones de servicio", "fuel", "estación de servicio")
            }
            if (tokens.any { it == "cafe" || it == "cafeteria" }) {
                return CopilotCommand.SearchNearby("café", "cafés", "cafe", "café")
            }
            if (tokens.any { it in FOOD_TOKENS }) {
                return CopilotCommand.SearchNearby("restaurante", "restaurantes", "restaurant", "restaurante")
            }
            if (normalized.contains("cajero")) {
                return CopilotCommand.SearchNearby("cajero", "cajeros", "atm", "cajero automático")
            }
            if (tokens.any { it == "farmacia" || it == "farmacias" }) {
                return CopilotCommand.SearchNearby("farmacia", "farmacias", "pharmacy", "farmacia")
            }
        }
        // Lugares guardados: la dirección la resuelve el router desde Ajustes.
        if (tokens.any { it == "casa" || it == "hogar" }) {
            return CopilotCommand.NavigateSaved(SavedPlace.HOME)
        }
        if (tokens.any { it == "trabajo" || it == "oficina" || it == "laburo" }) {
            return CopilotCommand.NavigateSaved(SavedPlace.WORK)
        }
        if (normalized.contains("estacion de servicio") || tokens.any { it in GAS_TOKENS }) {
            return CopilotCommand.Navigate("estación de servicio", "estación de servicio")
        }
        if (tokens.any { it == "cafe" || it == "cafeteria" }) {
            return CopilotCommand.Navigate("café", "café")
        }
        if (tokens.any { it in FOOD_TOKENS }) {
            return CopilotCommand.Navigate("comida", "restaurante")
        }
        if (normalized.contains("cajero")) {
            return CopilotCommand.Navigate("cajero", "cajero automático")
        }
        if (tokens.any { it == "farmacia" || it == "farmacias" }) {
            return CopilotCommand.Navigate("farmacia", "farmacia")
        }
        return null
    }

    private fun matchesPause(
        normalized: String,
        tokens: List<String>,
        hasAudioNoun: Boolean
    ): Boolean {
        // Error fonético común en español de "pausar música" -> "para usar la música"
        if (normalized.contains("para usar") && hasAudioNoun) return true

        val hasDirectPauseWord = tokens.any { token ->
            token.startsWith("paus") ||
                token == "stop" ||
                token == "estop" ||
                token == "stope" ||
                (token.length >= 4 && token.startsWith("st") && isFuzzyMatch(token, "stop")) ||
                (token.length >= 5 && !token.startsWith("pas") && isFuzzyMatch(token, "pausar"))
        }
        if (hasDirectPauseWord) return true

        // Comandos cortos de detención sin sustantivo ("parar", "detener", "silencio", "basta")
        if (tokens.size <= 2 && tokens.any { it in PAUSE_STANDALONE_TOKENS }) {
            return true
        }

        // Evitamos confundir "para poner música" con "pará la música"
        val hasExplicitPlayVerb = tokens.any { token ->
            token.startsWith("pon") || token.startsWith("reproduc") || token.startsWith("activ")
        }
        if (hasExplicitPlayVerb) return false

        val hasStopVerb = tokens.any { token ->
            PAUSE_VERB_STEMS.any { stem -> token.startsWith(stem) }
        }
        return hasStopVerb && hasAudioNoun
    }

    private fun matchesNext(tokens: List<String>, hasAudioNoun: Boolean): Boolean {
        val hasDirectNext = tokens.any { token ->
            token in NEXT_EXACT_TOKENS ||
                isFuzzyMatch(token, "siguiente") ||
                isFuzzyMatch(token, "proxima") ||
                isFuzzyMatch(token, "proximo")
        }
        if (hasDirectNext) return true

        val hasNextVerb = tokens.any { token ->
            NEXT_VERB_STEMS.any { stem -> token.startsWith(stem) }
        }
        if (hasNextVerb && hasAudioNoun) return true

        // Comienzo cortado: solo si el resto es la PRIMERA palabra.
        val first = tokens.firstOrNull() ?: return false
        if (tokens.size == 1) return first in NEXT_CLIPPED_LEADS
        return hasAudioNoun && tokens.size == 2 && first in NEXT_CLIPPED_LEADS_BEFORE_NOUN
    }

    private fun matchesPrevious(tokens: List<String>, hasAudioNoun: Boolean): Boolean {
        val hasDirectPrevious = tokens.any { token ->
            token in PREVIOUS_EXACT_TOKENS ||
                isFuzzyMatch(token, "anterior")
        }
        if (hasDirectPrevious) return true

        val hasPrevVerb = tokens.any { token ->
            PREVIOUS_VERB_STEMS.any { stem -> token.startsWith(stem) }
        }
        if (hasPrevVerb && hasAudioNoun) return true

        // Comienzo cortado ("anterior" -> "terior"), solo como primera palabra.
        return tokens.firstOrNull() in PREVIOUS_CLIPPED_TOKENS && tokens.size <= 2
    }

    private fun matchesPlay(tokens: List<String>, hasAudioNoun: Boolean): Boolean {
        if (tokens.size == 1) {
            val single = tokens.first()
            if (single in PLAY_STANDALONE_TOKENS ||
                isFuzzyMatch(single, "musica") ||
                isFuzzyMatch(single, "play")
            ) {
                return true
            }
        }

        val hasPlayVerb = tokens.any { token ->
            PLAY_VERB_STEMS.any { stem -> token.startsWith(stem) } ||
                isFuzzyMatch(token, "play")
        }
        if (hasPlayVerb && (hasAudioNoun || tokens.any { it == "play" || it == "reproducir" || it == "reproduci" })) {
            return true
        }

        // Frases cortas con "música" cuando el reconocedor deformó "poné" (ej. "pon en música", "buena música")
        val mentionsMusic = tokens.any { token ->
            token.startsWith("music") || isFuzzyMatch(token, "musica")
        }
        if (mentionsMusic && tokens.size <= 4) {
            return true
        }

        return false
    }

    private fun isFuzzyMatch(token: String, target: String): Boolean {
        val maxDistance = 1
        if (token == target) return true
        if (kotlin.math.abs(token.length - target.length) > maxDistance) return false
        if (target.length <= 4 && token.length <= 4) {
            return levenshteinDistance(token, target) <= maxDistance &&
                token.firstOrNull() == target.firstOrNull()
        }
        return levenshteinDistance(token, target) <= maxDistance
    }

    private fun levenshteinDistance(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }

    private fun normalize(input: String): String {
        val decomposed = Normalizer.normalize(input, Normalizer.Form.NFD)
        val withoutAccents = DIACRITICS_REGEX.replace(decomposed, "").lowercase()
        val clean = NON_ALPHANUMERIC_REGEX.replace(withoutAccents, " ")
        return MULTI_SPACE_REGEX.replace(clean, " ").trim()
    }
}

/**
 * Router central de comandos ejecutables de Vectra Copilot.
 * Conecta las transcripciones finales (e hipótesis N-best) con acciones del sistema
 * y feedback hablado mediante [AudioHelper].
 *
 * En modo intercomunicador ([inActiveScoSession] = true), Vectra Copilot responde directamente
 * dentro de la sesión Bluetooth SCO ya abierta (latencia <25 ms, cero interferencia de cambio
 * de códec) y cierra SCO una sola vez al finalizar el turno para volver a A2DP estéreo.
 */
class VoiceCommandRouter(
    private val musicController: MusicControllerHelper,
    private val audioHelper: AudioHelper,
    private val duckingController: AudioDuckingController? = null,
    private val mapsController: MapsNavigationHelper? = null,
    private val placesFinder: NearbyPlacesFinder? = null
) {

    /** Opciones leídas en voz alta que esperan un "uno", "dos" o "tres". */
    private class PendingChoice(
        val count: Int,
        val onPick: (index: Int, inSco: Boolean, finishSession: (MusicReturn, () -> Unit) -> Unit) -> Unit
    )

    @Volatile
    private var pendingChoices: PendingChoice? = null
    private var pendingChoicesAt = 0L
    private var pendingChoiceRetries = 0

    private val _lastExecution = MutableStateFlow<CommandExecutionFeedback?>(null)
    val lastExecution: StateFlow<CommandExecutionFeedback?> = _lastExecution.asStateFlow()

    fun handleTranscript(
        transcript: String,
        inActiveScoSession: Boolean = false,
        onImmediateRetry: (() -> Unit)? = null,
        onCloseScoSession: ((onA2dpReady: () -> Unit) -> Unit)? = null,
        onListenAgain: (() -> Unit)? = null
    ) {
        handleTranscriptCandidates(
            candidates = listOf(transcript),
            inActiveScoSession = inActiveScoSession,
            onImmediateRetry = onImmediateRetry,
            onCloseScoSession = onCloseScoSession,
            onListenAgain = onListenAgain
        )
    }

    fun handleTranscriptCandidates(
        candidates: List<String>,
        inActiveScoSession: Boolean = false,
        onImmediateRetry: (() -> Unit)? = null,
        onCloseScoSession: ((onA2dpReady: () -> Unit) -> Unit)? = null,
        onListenAgain: (() -> Unit)? = null
    ) {
        val (command, matchedText) = VoiceCommandParser.parseBest(candidates)
        Log.i(
            TAG,
            "Comando interpretado: $command (sco=$inActiveScoSession, match=\"$matchedText\", candidatos=$candidates)"
        )

        val finishSession: (MusicReturn, () -> Unit) -> Unit = { musicReturn, afterA2dp ->
            if (inActiveScoSession && onCloseScoSession != null) {
                onCloseScoSession {
                    afterA2dp()
                    duckingController?.endInteraction(musicReturn)
                }
            } else {
                afterA2dp()
                duckingController?.endInteraction(musicReturn)
            }
        }

        // Hay opciones leídas esperando respuesta: primero se mira si esto es la elección.
        val choices = pendingChoices?.takeIf { System.currentTimeMillis() - pendingChoicesAt < CHOICE_VALID_MS }
        if (choices != null) {
            val choice = candidates.firstNotNullOfOrNull { VoiceCommandParser.parseChoice(it) }
            when {
                choice == VoiceCommandParser.CHOICE_CANCEL -> {
                    pendingChoices = null
                    playFeedback("Cancelado.", inActiveScoSession) { finishSession(MusicReturn.RESUME) {} }
                    return
                }
                choice != null && choice < choices.count -> {
                    pendingChoices = null
                    choices.onPick(choice, inActiveScoSession, finishSession)
                    return
                }
                command is CopilotCommand.Unknown && onListenAgain != null -> {
                    askChoiceAgain(choices, "No te entendí.", inActiveScoSession, onListenAgain) {
                        finishSession(MusicReturn.RESUME) {}
                    }
                    return
                }
            }
        }
        pendingChoices = null

        when (command) {
            is CopilotCommand.SearchNearby -> executeSearchNearby(command, inActiveScoSession, finishSession, onListenAgain)
            CopilotCommand.OpenMaps -> playFeedback("Abriendo mapas.", inActiveScoSession) {
                finishSession(MusicReturn.RESUME) { mapsController?.openMaps() }
            }
            CopilotCommand.PlayMusic -> executePlayMusic(inActiveScoSession, finishSession)
            CopilotCommand.PauseMusic -> executePauseMusic(inActiveScoSession, finishSession)
            CopilotCommand.NextTrack -> executeNextTrack(inActiveScoSession, finishSession)
            CopilotCommand.PreviousTrack -> executePreviousTrack(inActiveScoSession, finishSession)
            is CopilotCommand.Navigate -> executeNavigate(command, inActiveScoSession, finishSession)
            is CopilotCommand.NavigateSaved -> executeNavigateSaved(command, inActiveScoSession, finishSession)
            is CopilotCommand.Unknown -> {
                _lastExecution.value = CommandExecutionFeedback(
                    commandLabel = "Sin comando asignado",
                    detail = "\"${command.rawText}\""
                )
                if (command.rawText.isNotBlank() && onImmediateRetry != null) {
                    val spoken = audioHelper.speak(
                        text = AudioHelper.RETRY_PROMPT_PHRASE,
                        useCommunicationChannel = inActiveScoSession
                    ) {
                        if (!inActiveScoSession) {
                            duckingController?.beginInteraction()
                        }
                        onImmediateRetry()
                    }
                    if (!spoken) {
                        finishSession(MusicReturn.RESUME) {}
                    }
                } else if (command.rawText.isNotBlank()) {
                    playFeedback("No te entendí.", inActiveScoSession) { finishSession(MusicReturn.RESUME) {} }
                } else {
                    finishSession(MusicReturn.RESUME) {}
                }
            }
        }
    }

    /**
     * El turno terminó sin nada entendible (silencio, habló antes de tiempo, falló el
     * reconocedor). Si se esperaba una elección, se vuelve a preguntar en vez de abandonar.
     * Devuelve true si se hizo cargo del turno; [onGiveUp] se llama si ya no se insiste más.
     */
    fun handleEmptyTurn(inActiveScoSession: Boolean, onListenAgain: () -> Unit, onGiveUp: () -> Unit): Boolean {
        val choices = pendingChoices?.takeIf { System.currentTimeMillis() - pendingChoicesAt < CHOICE_VALID_MS }
            ?: return false
        Log.i(TAG, "Turno vacío esperando una elección (reintentos=$pendingChoiceRetries).")
        askChoiceAgain(choices, "No te escuché.", inActiveScoSession, onListenAgain, onGiveUp)
        return true
    }

    /** Repite la pregunta y vuelve a escuchar; después de [MAX_CHOICE_RETRIES] avisa y abandona. */
    private fun askChoiceAgain(
        choices: PendingChoice,
        lead: String,
        inActiveScoSession: Boolean,
        onListenAgain: () -> Unit,
        onGiveUp: () -> Unit
    ) {
        if (pendingChoiceRetries >= MAX_CHOICE_RETRIES) {
            pendingChoices = null
            playFeedback("No pude entenderte. Cancelo la búsqueda.", inActiveScoSession, onGiveUp)
            return
        }
        pendingChoiceRetries++
        pendingChoicesAt = System.currentTimeMillis()
        val options = when (choices.count) {
            1 -> "Decí uno, o cancelar."
            2 -> "Decí uno o dos."
            else -> "Decí uno, dos o tres."
        }
        val asked = audioHelper.speak("$lead ¿Cuál elegís? $options", useCommunicationChannel = inActiveScoSession) {
            pendingChoicesAt = System.currentTimeMillis()
            if (!inActiveScoSession) duckingController?.beginInteraction()
            onListenAgain()
        }
        if (!asked) {
            pendingChoices = null
            onGiveUp()
        }
    }

    /**
     * Confirma con una voz corta y continúa. Si el sonido no puede reproducirse,
     * continúa igual para no bloquear la acción ni dejar abierto el canal del casco.
     */
    private fun playFeedback(phrase: String, inActiveScoSession: Boolean, onDone: () -> Unit) {
        val started = audioHelper.speak(phrase, useCommunicationChannel = inActiveScoSession) { onDone() }
        if (!started) onDone()
    }

    private fun executePlayMusic(
        inActiveScoSession: Boolean,
        finishSession: (MusicReturn, () -> Unit) -> Unit
    ) {
        if (musicController.isMusicCurrentlyPlaying()) {
            _lastExecution.value = CommandExecutionFeedback(
                commandLabel = "Activar música",
                detail = "La música ya está reproduciéndose."
            )
            playFeedback("Reproduciendo.", inActiveScoSession) { finishSession(MusicReturn.RESUME) {} }
            return
        }

        val activeAppName = musicController.getPreferredActiveAppName()
        _lastExecution.value = CommandExecutionFeedback(
            commandLabel = "Activar música",
            detail = if (activeAppName != null) "Reproduciendo en $activeAppName." else "Activando música."
        )

        playFeedback("Reproduciendo.", inActiveScoSession) {
            finishSession(MusicReturn.RESUME) {
                val result = musicController.playOrResume()
                _lastExecution.value = CommandExecutionFeedback(
                    commandLabel = "Activar música",
                    detail = result.spokenFeedback
                )
            }
        }
    }

    private fun executePauseMusic(
        inActiveScoSession: Boolean,
        finishSession: (MusicReturn, () -> Unit) -> Unit
    ) {
        val result = musicController.pause()
        _lastExecution.value = CommandExecutionFeedback(
            commandLabel = "Pausar música",
            detail = result.spokenFeedback
        )
        playFeedback("Pausado.", inActiveScoSession) { finishSession(MusicReturn.KEEP_PAUSED) {} }
    }

    private fun executeNextTrack(
        inActiveScoSession: Boolean,
        finishSession: (MusicReturn, () -> Unit) -> Unit
    ) {
        // El cambio de tema se envía cuando el casco ya volvió a estéreo y justo antes de soltar
        // la pausa: así el tema nuevo arranca en estéreo y no se oye un fragmento por el canal
        // de llamada.
        _lastExecution.value = CommandExecutionFeedback(commandLabel = "Siguiente tema", detail = "")
        playFeedback("Siguiente.", inActiveScoSession) {
            finishSession(MusicReturn.RESUME_FADE_IN) {
                val result = musicController.nextTrack()
                _lastExecution.value = CommandExecutionFeedback(
                    commandLabel = "Siguiente tema",
                    detail = result.spokenFeedback
                )
            }
        }
    }

    private fun executePreviousTrack(
        inActiveScoSession: Boolean,
        finishSession: (MusicReturn, () -> Unit) -> Unit
    ) {
        _lastExecution.value = CommandExecutionFeedback(commandLabel = "Tema anterior", detail = "")
        playFeedback("Anterior.", inActiveScoSession) {
            finishSession(MusicReturn.RESUME_FADE_IN) {
                val result = musicController.previousTrack()
                _lastExecution.value = CommandExecutionFeedback(
                    commandLabel = "Tema anterior",
                    detail = result.spokenFeedback
                )
            }
        }
    }

    private fun executeNavigate(
        command: CopilotCommand.Navigate,
        inActiveScoSession: Boolean,
        finishSession: (MusicReturn, () -> Unit) -> Unit
    ) {
        launchNavigation(command.label, command.query, inActiveScoSession, finishSession)
    }

    /**
     * EXPERIMENTO: busca la categoría, lee hasta tres opciones y vuelve a escuchar para que el
     * usuario elija con "uno", "dos" o "tres".
     *
     * Con el lector de pantalla de Maps activo, abre la búsqueda en Google Maps, lee sus
     * resultados y toca el elegido. Si no está activo o no logra leer, usa la lista de
     * OpenStreetMap ([NearbyPlacesFinder]).
     */
    private fun executeSearchNearby(
        command: CopilotCommand.SearchNearby,
        inActiveScoSession: Boolean,
        finishSession: (MusicReturn, () -> Unit) -> Unit,
        onListenAgain: (() -> Unit)?
    ) {
        if (onListenAgain == null) {
            launchNavigation(command.label, command.query, inActiveScoSession, finishSession)
            return
        }
        val title = "Buscar ${command.plural}"
        _lastExecution.value = CommandExecutionFeedback(title, "Buscando cerca.")
        playFeedback("Buscando ${command.plural}.", inActiveScoSession) {
            readFromMaps(command, title, inActiveScoSession, finishSession, onListenAgain, retryIfMute = true)
        }
    }

    private fun readFromMaps(
        command: CopilotCommand.SearchNearby,
        title: String,
        inActiveScoSession: Boolean,
        finishSession: (MusicReturn, () -> Unit) -> Unit,
        onListenAgain: () -> Unit,
        retryIfMute: Boolean
    ) {
        run {
            val reader = MapsReaderService.instance
            if (reader != null && mapsController?.searchInMaps(command.plural) == true) {
                reader.readResults(max = 3, timeoutMs = MAPS_READ_TIMEOUT_MS) { results ->
                    if (results.isEmpty() && reader.lastReadWasMute && retryIfMute) {
                        // Maps arrancó sin el lector activo: se lo reinicia y se busca de nuevo.
                        reader.restartMaps {
                            readFromMaps(command, title, inActiveScoSession, finishSession, onListenAgain, retryIfMute = false)
                        }
                    } else if (results.isEmpty()) {
                        Log.w(TAG, "No se pudo leer la lista de Maps; se usa la búsqueda abierta.")
                        searchWithOpenData(command, title, inActiveScoSession, finishSession, onListenAgain)
                    } else {
                        offerChoices(title, results.map { it.spoken() }, inActiveScoSession, finishSession, onListenAgain) { index, inSco, finish ->
                            val picked = results[index]
                            playFeedback(NAV_STARTING_PHRASE, inSco) {
                                finish(MusicReturn.RESUME) {
                                    reader.startNavigation(picked.name) { ok ->
                                        _lastExecution.value = CommandExecutionFeedback(
                                            "Navegar",
                                            if (ok) "Navegando a ${picked.name}." else "No pude tocar la pantalla de Maps; abro la navegación directa."
                                        )
                                        if (!ok) {
                                            mapsController?.navigate(listOfNotNull(picked.name, picked.address).joinToString(", "))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                searchWithOpenData(command, title, inActiveScoSession, finishSession, onListenAgain)
            }
        }
    }

    private fun searchWithOpenData(
        command: CopilotCommand.SearchNearby,
        title: String,
        inActiveScoSession: Boolean,
        finishSession: (MusicReturn, () -> Unit) -> Unit,
        onListenAgain: () -> Unit
    ) {
        val finder = placesFinder
        if (finder == null) {
            playFeedback("No pude buscar.", inActiveScoSession) { finishSession(MusicReturn.RESUME) {} }
            return
        }
        finder.findNearby(command.amenity) { places ->
            when {
                places == null -> {
                    _lastExecution.value = CommandExecutionFeedback(title, "Sin ubicación o sin conexión.")
                    playFeedback("No pude buscar.", inActiveScoSession) { finishSession(MusicReturn.RESUME) {} }
                }
                places.isEmpty() -> {
                    _lastExecution.value = CommandExecutionFeedback(title, "Sin resultados cerca.")
                    playFeedback("No encontré ${command.plural} cerca.", inActiveScoSession) {
                        finishSession(MusicReturn.RESUME) {}
                    }
                }
                else -> offerChoices(
                    title,
                    places.map { "${it.name}, a ${it.spokenDistance()}." },
                    inActiveScoSession,
                    finishSession,
                    onListenAgain
                ) { index, inSco, finish ->
                    val place = places[index]
                    launchNavigation(place.name, "${place.lat},${place.lon}", inSco, finish)
                }
            }
        }
    }

    /** Lee las opciones numeradas y vuelve a escuchar; [onPick] se llama con la elegida. */
    private fun offerChoices(
        title: String,
        options: List<String>,
        inActiveScoSession: Boolean,
        finishSession: (MusicReturn, () -> Unit) -> Unit,
        onListenAgain: () -> Unit,
        onPick: (index: Int, inSco: Boolean, finishSession: (MusicReturn, () -> Unit) -> Unit) -> Unit
    ) {
        val numbers = listOf("Uno", "Dos", "Tres")
        val spoken = options.take(numbers.size).mapIndexed { i, option -> "${numbers[i]}: $option" }
            .joinToString(" ") + " ¿Cuál elegís?"
        _lastExecution.value = CommandExecutionFeedback(title, spoken)
        pendingChoices = PendingChoice(minOf(options.size, numbers.size), onPick)
        pendingChoicesAt = System.currentTimeMillis()
        pendingChoiceRetries = 0
        val started = audioHelper.speak(spoken, useCommunicationChannel = inActiveScoSession) {
            pendingChoicesAt = System.currentTimeMillis()
            if (!inActiveScoSession) duckingController?.beginInteraction()
            onListenAgain()
        }
        if (!started) {
            pendingChoices = null
            finishSession(MusicReturn.RESUME) {}
        }
    }

    private fun executeNavigateSaved(
        command: CopilotCommand.NavigateSaved,
        inActiveScoSession: Boolean,
        finishSession: (MusicReturn, () -> Unit) -> Unit
    ) {
        val label = if (command.place == SavedPlace.HOME) "casa" else "trabajo"
        val address = when (command.place) {
            SavedPlace.HOME -> mapsController?.homeAddress()
            SavedPlace.WORK -> mapsController?.workAddress()
        }
        if (address.isNullOrBlank()) {
            _lastExecution.value = CommandExecutionFeedback(
                commandLabel = "Navegar a $label",
                detail = "No hay dirección guardada para $label (configurala en Ajustes)."
            )
            playFeedback(NAV_NO_ADDRESS_PHRASE, inActiveScoSession) {
                finishSession(MusicReturn.RESUME) {}
            }
            return
        }
        launchNavigation(label, address, inActiveScoSession, finishSession)
    }

    /**
     * Confirma por voz e inicia la navegación en Google Maps. Con el teléfono bloqueado o la
     * pantalla apagada Android difiere la apertura hasta el desbloqueo (el intent igual queda
     * disparado), así que avisamos por voz en vez de decir que arrancó.
     */
    private fun launchNavigation(
        label: String,
        query: String,
        inActiveScoSession: Boolean,
        finishSession: (MusicReturn, () -> Unit) -> Unit
    ) {
        val blocked = mapsController?.isHandsFreeBlocked() == true
        val phrase = if (blocked) NAV_LOCKED_PHRASE else NAV_STARTING_PHRASE
        _lastExecution.value = CommandExecutionFeedback(
            commandLabel = "Navegar",
            detail = if (blocked) {
                "Teléfono bloqueado: $label se abrirá al desbloquear."
            } else {
                "Iniciando navegación a $label."
            }
        )
        playFeedback(phrase, inActiveScoSession) {
            finishSession(MusicReturn.RESUME) {
                val ok = mapsController?.navigate(query) ?: false
                _lastExecution.value = CommandExecutionFeedback(
                    commandLabel = "Navegar",
                    detail = when {
                        !ok -> "No se pudo abrir Google Maps."
                        blocked -> "$label se abrirá al desbloquear el teléfono."
                        else -> "Navegando a $label."
                    }
                )
            }
        }
    }

    companion object {
        private const val TAG = "Vectra.CmdRouter"
        private const val NAV_STARTING_PHRASE = "Iniciando navegación."
        private const val CHOICE_VALID_MS = 45_000L
        private const val MAX_CHOICE_RETRIES = 2
        private const val MAPS_READ_TIMEOUT_MS = 14_000L
        private const val NAV_LOCKED_PHRASE = "Desbloqueá el teléfono para iniciar la navegación."
        private const val NAV_NO_ADDRESS_PHRASE = "No tenés una dirección guardada."
    }
}
