package com.vectra.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.vectra.app.audio.AudioHelper
import com.vectra.app.audio.AudioHelperState
import com.vectra.app.audio.BluetoothAudioState
import com.vectra.app.service.WhatsAppListenerState
import com.vectra.app.service.WhatsAppMessage
import com.vectra.app.ride.AnnounceMode
import com.vectra.app.ride.FuelEstimate
import com.vectra.app.ride.RidePrefs
import com.vectra.app.ui.theme.VectraTheme
import com.vectra.app.util.CopilotPermissionsState
import com.vectra.app.voice.CommandExecutionFeedback
import com.vectra.app.voice.VoiceCommandState
import com.vectra.app.voice.VoiceRecognitionStatus
import com.vectra.app.voice.VoiceTranscriptEntry
import com.vectra.app.voice.VoskEngineState
import com.vectra.app.voice.VoskModelState
import com.vectra.app.voice.WakeWordMatcher
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CopilotDashboardScreen(
    permissionsState: CopilotPermissionsState,
    isServiceRunning: Boolean,
    serviceError: String?,
    audioState: AudioHelperState,
    bluetoothState: BluetoothAudioState,
    voiceState: VoiceCommandState,
    useFastVoskOnIntercom: Boolean,
    voskModelState: VoskModelState,
    voskEngineState: VoskEngineState,
    lastCommandExecution: CommandExecutionFeedback?,
    whatsAppState: WhatsAppListenerState,
    onNavigateBack: () -> Unit,
    onRequestPostNotifications: () -> Unit,
    onRequestRecordAudio: () -> Unit,
    onRequestBluetoothConnect: () -> Unit,
    onOpenNotificationListenerSettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onToggleService: () -> Unit,
    onToggleVoiceListening: () -> Unit,
    onToggleFastVoskOnIntercom: (Boolean) -> Unit,
    onDownloadVoskModel: () -> Unit,
    onClearVoiceHistory: () -> Unit,
    onSelectVoice: (String) -> Unit,
    onOpenSystemTtsSettings: () -> Unit,
    onTestSpeech: (String) -> Unit,
    onTestSpeechOnHome: (String) -> Unit,
    onStopSpeech: () -> Unit,
    homeAddress: String = "",
    workAddress: String = "",
    onSaveHome: (String) -> Unit = {},
    onSaveWork: (String) -> Unit = {},
    mountLockStatus: String = "",
    mountLockPin: String = "",
    onSaveMountLockPin: (String) -> Unit = {},
    isKioskEnabled: Boolean = false,
    onToggleKiosk: (Boolean) -> Unit = {},
    onRestoreApps: () -> Unit = {},
    onOpenSystemSettings: () -> Unit = {},
    ridePrefs: RidePrefs? = null,
    fuel: FuelEstimate = FuelEstimate(0, 0.0),
    onTankFilled: () -> Unit = {},
    onFuelChanged: () -> Unit = {},
    onShowMoods: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val timeFormatter = remember {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.semantics { contentDescription = "Volver" }
                    ) {
                        BackArrowIcon(
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                },
                title = {
                    Column {
                        Text(
                            text = "Configuración",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Diagnóstico y controles de Vectra",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item(key = "permissions") {
                PermissionsSection(
                    permissionsState = permissionsState,
                    onRequestPostNotifications = onRequestPostNotifications,
                    onRequestRecordAudio = onRequestRecordAudio,
                    onRequestBluetoothConnect = onRequestBluetoothConnect,
                    onOpenNotificationListenerSettings = onOpenNotificationListenerSettings,
                    onOpenAppSettings = onOpenAppSettings
                )
            }

            item(key = "copilot_service") {
                CopilotServiceSection(
                    isServiceRunning = isServiceRunning,
                    serviceError = serviceError,
                    hasRecordAudioPermission = permissionsState.recordAudioGranted,
                    onToggleService = onToggleService
                )
            }

            item(key = "voice_commands") {
                VoiceCommandSection(
                    voiceState = voiceState,
                    bluetoothState = bluetoothState,
                    useFastVoskOnIntercom = useFastVoskOnIntercom,
                    voskModelState = voskModelState,
                    voskEngineState = voskEngineState,
                    lastCommandExecution = lastCommandExecution,
                    formatTime = { timeFormatter.format(Date(it)) },
                    onToggleListening = onToggleVoiceListening,
                    onToggleFastVoskOnIntercom = onToggleFastVoskOnIntercom,
                    onDownloadVoskModel = onDownloadVoskModel,
                    onClearHistory = onClearVoiceHistory
                )
            }

            item(key = "navigation_places") {
                NavigationPlacesSection(
                    homeAddress = homeAddress,
                    workAddress = workAddress,
                    onSaveHome = onSaveHome,
                    onSaveWork = onSaveWork
                )
            }

            item(key = "brain") {
                SectionCard(title = "Pantalla principal", badgeText = "Sin botones", badgePositive = true) {
                    Text(
                        text = "Tocar: hablar o cortar. Deslizar a la izquierda: tema siguiente; a la derecha: anterior. Deslizar el reproductor hacia abajo: guardarlo en el haz, sin cortar la música. Deslizar hacia arriba: traerlo de vuelta. Mantener apretado: menú, con la moto detenida.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    TextButton(onClick = onShowMoods) { Text("Ver los estados del copiloto") }
                }
            }

            if (ridePrefs != null) {
                item(key = "ride") {
                    RideSection(ridePrefs, fuel, onTankFilled, onFuelChanged)
                }
                item(key = "messages") {
                    MessagesSection(ridePrefs)
                }
            }

            item(key = "ride_device") {
                SectionCard(
                    title = "Equipo dedicado",
                    badgeText = if (isKioskEnabled) "Modo tablero" else "Modo normal",
                    badgePositive = isKioskEnabled
                ) {
                    Text(
                        text = "En modo tablero no hay barra de Android, ni Inicio, ni Recientes: " +
                            "solo Vectra y las apps permitidas.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(onClick = { onToggleKiosk(!isKioskEnabled) }) {
                        Text(if (isKioskEnabled) "Salir del modo tablero" else "Activar modo tablero")
                    }
                    TextButton(onClick = onOpenSystemSettings) { Text("Abrir Ajustes de Android") }
                    TextButton(onClick = onRestoreApps) { Text("Volver a mostrar las apps ocultas") }
                }
            }

            item(key = "mount_lock") {
                SectionCard(
                    title = "Anclaje a la moto (prototipo)",
                    badgeText = mountLockStatus,
                    badgePositive = mountLockStatus.startsWith("Montado") || mountLockStatus.startsWith("Listo")
                ) {
                    Text(
                        text = "Con alimentación de la moto e intercom conectado se quita el PIN. " +
                            "Al faltar cualquiera de los dos, se pone este PIN y se bloquea.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    AddressField(label = "PIN (4 a 16 dígitos)", initial = mountLockPin, onSave = onSaveMountLockPin)
                }
            }

            item(key = "audio_tts") {
                AudioTtsSection(
                    audioState = audioState,
                    lastRecognizedText = voiceState.lastFinalText,
                    onSelectVoice = onSelectVoice,
                    onOpenSystemTtsSettings = onOpenSystemTtsSettings,
                    onTestSpeech = onTestSpeech,
                    onTestSpeechOnHome = onTestSpeechOnHome,
                    onStopSpeech = onStopSpeech
                )
            }

            item(key = "whatsapp_listener") {
                WhatsAppSection(
                    whatsAppState = whatsAppState,
                    formatTime = { timeFormatter.format(Date(it)) },
                    onSpeakMessage = { msg ->
                        onTestSpeech("Mensaje de WhatsApp de ${msg.sender}: ${msg.text}")
                    }
                )
            }
        }
    }
}

@Composable
private fun PermissionsSection(
    permissionsState: CopilotPermissionsState,
    onRequestPostNotifications: () -> Unit,
    onRequestRecordAudio: () -> Unit,
    onRequestBluetoothConnect: () -> Unit,
    onOpenNotificationListenerSettings: () -> Unit,
    onOpenAppSettings: () -> Unit
) {
    SectionCard(
        title = "1. Permisos del sistema",
        badgeText = if (permissionsState.allGranted) "Completos" else "Pendientes",
        badgePositive = permissionsState.allGranted
    ) {
        PermissionRow(
            label = "Notificaciones (Android 13+)",
            granted = permissionsState.postNotificationsGranted,
            actionText = "Solicitar",
            onAction = onRequestPostNotifications
        )
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        PermissionRow(
            label = "Micrófono (RECORD_AUDIO)",
            granted = permissionsState.recordAudioGranted,
            actionText = "Solicitar",
            onAction = onRequestRecordAudio
        )
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        PermissionRow(
            label = "Dispositivos Bluetooth (Android 12+)",
            granted = permissionsState.bluetoothConnectGranted,
            actionText = "Solicitar",
            onAction = onRequestBluetoothConnect
        )
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        PermissionRow(
            label = "Acceso a Notificaciones",
            granted = permissionsState.notificationListenerGranted,
            actionText = "Ajustes",
            onAction = onOpenNotificationListenerSettings
        )
        if (!permissionsState.postNotificationsGranted ||
            !permissionsState.recordAudioGranted ||
            !permissionsState.bluetoothConnectGranted
        ) {
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(
                onClick = onOpenAppSettings,
                modifier = Modifier.align(Alignment.End)
            ) {
                Text("Abrir ajustes de la app")
            }
        }
    }
}

@Composable
private fun PermissionRow(
    label: String,
    granted: Boolean,
    actionText: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = if (granted) "Concedido" else "No concedido",
                style = MaterialTheme.typography.bodySmall,
                color = if (granted) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                }
            )
        }
        if (!granted) {
            OutlinedButton(onClick = onAction) {
                Text(actionText)
            }
        }
    }
}

@Composable
private fun CopilotServiceSection(
    isServiceRunning: Boolean,
    serviceError: String?,
    hasRecordAudioPermission: Boolean,
    onToggleService: () -> Unit
) {
    SectionCard(
        title = "2. Servicio en segundo plano",
        badgeText = if (isServiceRunning) "Activo" else "Detenido",
        badgePositive = isServiceRunning
    ) {
        Text(
            text = "CopilotService mantiene Vectra vivo en segundo plano con notificación persistente.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (!hasRecordAudioPermission && !isServiceRunning) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Nota: Android 14+ requiere el permiso de Micrófono antes de iniciar el servicio.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        if (!serviceError.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = serviceError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        Button(
            onClick = onToggleService,
            modifier = Modifier.fillMaxWidth(),
            colors = if (isServiceRunning) {
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                )
            } else {
                ButtonDefaults.buttonColors()
            }
        ) {
            Text(if (isServiceRunning) "Detener CopilotService" else "Iniciar CopilotService")
        }
    }
}

@Composable
private fun VoiceCommandSection(
    voiceState: VoiceCommandState,
    bluetoothState: BluetoothAudioState,
    useFastVoskOnIntercom: Boolean,
    voskModelState: VoskModelState,
    voskEngineState: VoskEngineState,
    lastCommandExecution: CommandExecutionFeedback?,
    formatTime: (Long) -> String,
    onToggleListening: () -> Unit,
    onToggleFastVoskOnIntercom: (Boolean) -> Unit,
    onDownloadVoskModel: () -> Unit,
    onClearHistory: () -> Unit
) {
    val statusText = when (val status = voiceState.status) {
        VoiceRecognitionStatus.Idle -> {
            when {
                bluetoothState.isScoConnecting -> "Abriendo micrófono del casco (Bluetooth SCO)..."
                bluetoothState.isIntercomConnected ->
                    "Intercomunicador listo (${bluetoothState.deviceName ?: "Bluetooth"})"
                voskEngineState is VoskEngineState.Listening ->
                    "Vosk offline esperando \"${WakeWordMatcher.PRIMARY_WAKE_PHRASE}\"..."
                else -> "En espera"
            }
        }
        VoiceRecognitionStatus.StandbyWakeWord ->
            "Esperando \"${WakeWordMatcher.PRIMARY_WAKE_PHRASE}\"..."
        VoiceRecognitionStatus.Preparing -> "Preparando micrófono..."
        VoiceRecognitionStatus.Listening -> {
            if (bluetoothState.isScoActive) "Escuchando desde el casco (SCO)..." else "Escuchando..."
        }
        VoiceRecognitionStatus.Processing -> "Procesando..."
        is VoiceRecognitionStatus.Result -> "Texto reconocido"
        is VoiceRecognitionStatus.Error -> status.message
    }

    val isError = voiceState.status is VoiceRecognitionStatus.Error

    val badgeLabel = when {
        bluetoothState.isScoActive -> "Mic casco"
        bluetoothState.isScoConnecting -> "Conectando BT"
        voiceState.isListening -> "Escuchando"
        bluetoothState.isIntercomConnected -> "BT listo"
        voskEngineState is VoskEngineState.Listening -> "Vosk activo"
        voiceState.isStandbyWakeWord -> "Wake word"
        else -> "Listo"
    }

    SectionCard(
        title = "3. Reconocimiento de voz y casco BT",
        badgeText = badgeLabel,
        badgePositive = voiceState.isListening ||
            bluetoothState.isIntercomConnected ||
            (voskEngineState is VoskEngineState.Listening) ||
            voiceState.isStandbyWakeWord
    ) {
        // Estado del intercomunicador Bluetooth
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = if (bluetoothState.isIntercomConnected) {
                        "Intercomunicador: ${bluetoothState.deviceName ?: "Conectado"}"
                    } else {
                        "Intercomunicador Bluetooth: No conectado"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(2.dp))
                val routeText = when {
                    bluetoothState.isScoActive ->
                        "Ruta actual: Bluetooth SCO (micrófono del casco en conversación activa)"
                    bluetoothState.isScoConnecting ->
                        "Ruta actual: Abriendo micrófono del casco..."
                    bluetoothState.isIntercomConnected ->
                        "Ruta actual: Música en estéreo (A2DP). Doble toque en el botón de llamada para hablar."
                    else -> "Usando micrófono interno del teléfono."
                }
                Text(
                    text = routeText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = "Comandos rápidos offline en casco (Vosk SCO)",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "Captura directa sobre el micrófono del casco con endpointing rápido (~260 ms).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = useFastVoskOnIntercom,
                onCheckedChange = onToggleFastVoskOnIntercom
            )
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Activación: doble toque en el botón de llamada del intercomunicador",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "Sin intercomunicador, tocá las ondas en la pantalla principal. Para que funcione con el teléfono bloqueado, dejá activo el servicio en segundo plano.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        VoskModelStatusBlock(
            modelState = voskModelState,
            engineState = voskEngineState,
            onDownloadClick = onDownloadVoskModel
        )

        HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

        Button(
            onClick = onToggleListening,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            colors = if (voiceState.isListening) {
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.tertiary,
                    contentColor = MaterialTheme.colorScheme.onTertiary
                )
            } else {
                ButtonDefaults.buttonColors()
            }
        ) {
            Text(
                text = if (voiceState.isListening) "Detener escucha" else "Hablar",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        Text(
            text = "Estado: $statusText",
            style = MaterialTheme.typography.bodyMedium,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        )

        Spacer(modifier = Modifier.height(8.dp))

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = if (voiceState.partialText.isNotEmpty()) {
                        "Transcripción en vivo:"
                    } else {
                        "Última transcripción exacta:"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                val displayedText = when {
                    voiceState.partialText.isNotEmpty() -> voiceState.partialText
                    !voiceState.lastFinalText.isNullOrBlank() -> voiceState.lastFinalText
                    else -> "Tocá \"Hablar\" y decí un comando de prueba."
                }
                Text(
                    text = displayedText,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (voiceState.lastFinalText != null || voiceState.partialText.isNotEmpty()) {
                        FontWeight.Medium
                    } else {
                        FontWeight.Normal
                    }
                )
                if (lastCommandExecution != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Acción: ${lastCommandExecution.commandLabel} — ${lastCommandExecution.detail}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        if (voiceState.history.isNotEmpty()) {
            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Registro (${voiceState.history.size})",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                TextButton(onClick = onClearHistory) {
                    Text("Limpiar")
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                voiceState.history.take(5).forEach { entry ->
                    Text(
                        text = "[${formatTime(entry.timestampMillis)}] ${entry.text}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun AudioTtsSection(
    audioState: AudioHelperState,
    lastRecognizedText: String?,
    onSelectVoice: (String) -> Unit,
    onOpenSystemTtsSettings: () -> Unit,
    onTestSpeech: (String) -> Unit,
    onTestSpeechOnHome: (String) -> Unit,
    onStopSpeech: () -> Unit
) {
    val textToRead = if (!lastRecognizedText.isNullOrBlank()) {
        lastRecognizedText
    } else {
        AudioHelper.DEFAULT_SAMPLE_PHRASE
    }

    val badgeLabel = when {
        audioState.isSpeaking -> "Hablando"
        audioState.isReady -> audioState.activeVoiceLabel ?: "TTS ${audioState.activeLocaleTag ?: "ES"}"
        else -> "Cargando"
    }

    SectionCard(
        title = "4. Voz natural del copiloto y Ducking",
        badgeText = badgeLabel,
        badgePositive = audioState.isReady
    ) {
        Text(
            text = "Vectra prioriza voces Neural HD de Google Speech Services y pre-cachea las respuestas frecuentes en memoria interna para que suenen humanas e instantáneas (<10 ms) incluso sin señal.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (audioState.availableVoices.isNotEmpty()) {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "Elegí el timbre de voz (tocá para escuchar y activar):",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                audioState.availableVoices.forEach { option ->
                    val isSelected = option.id == audioState.activeVoiceId
                    if (isSelected) {
                        Button(
                            onClick = { onSelectVoice(option.id) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("✓ ${option.label} (${option.localeTag})")
                        }
                    } else {
                        OutlinedButton(
                            onClick = { onSelectVoice(option.id) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("${option.label} (${option.localeTag})")
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        TextButton(
            onClick = onOpenSystemTtsSettings,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Abrir ajustes de voces HD de Android / Google")
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        Text(
            text = if (!lastRecognizedText.isNullOrBlank()) {
                "Texto a leer (última transcripción): \"$textToRead\""
            } else {
                "Texto a leer (frase de ejemplo): \"$textToRead\""
            },
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium
        )
        if (!audioState.errorMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = audioState.errorMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { onTestSpeech(textToRead) },
                enabled = audioState.isReady,
                modifier = Modifier.weight(1f)
            ) {
                Text("Probar lectura de voz")
            }
            if (audioState.isSpeaking) {
                OutlinedButton(onClick = onStopSpeech) {
                    Text("Detener")
                }
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
            onClick = { onTestSpeechOnHome(textToRead) },
            enabled = audioState.isReady,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Probar voz viendo las ondas")
        }
    }
}

@Composable
private fun WhatsAppSection(
    whatsAppState: WhatsAppListenerState,
    formatTime: (Long) -> String,
    onSpeakMessage: (WhatsAppMessage) -> Unit
) {
    SectionCard(
        title = "5. Último WhatsApp interceptado",
        badgeText = if (whatsAppState.isConnected) "Conectado" else "Sin conexión",
        badgePositive = whatsAppState.isConnected
    ) {
        val lastMessage = whatsAppState.lastMessage
        if (lastMessage == null) {
            Text(
                text = "Todavía no se interceptó ningún mensaje de WhatsApp (com.whatsapp).",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            WhatsAppMessageCard(
                message = lastMessage,
                formattedTime = formatTime(lastMessage.timestampMillis),
                onSpeak = { onSpeakMessage(lastMessage) }
            )

            val lastPriority = whatsAppState.lastPriorityMessage
            if (lastPriority != null && lastPriority.id != lastMessage.id) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "Último mensaje prioritario:",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                WhatsAppMessageCard(
                    message = lastPriority,
                    formattedTime = formatTime(lastPriority.timestampMillis),
                    onSpeak = { onSpeakMessage(lastPriority) }
                )
            }
        }
    }
}

@Composable
private fun WhatsAppMessageCard(
    message: WhatsAppMessage,
    formattedTime: String,
    onSpeak: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = message.sender,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                StatusPill(
                    text = if (message.isPriority) "Prioritario" else "Filtrado",
                    positive = message.isPriority
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = message.text,
                style = MaterialTheme.typography.bodyMedium
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = formattedTime,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = onSpeak) {
                    Text("Leer con TTS")
                }
            }
        }
    }
}

@Composable
private fun RideSection(
    prefs: RidePrefs,
    fuel: FuelEstimate,
    onTankFilled: () -> Unit,
    onFuelChanged: () -> Unit
) {
    var autoDashboard by remember { mutableStateOf(prefs.autoDashboard) }
    var ownNavigation by remember { mutableStateOf(prefs.ownNavigation) }
    SectionCard(
        title = "Ruta y nafta",
        badgeText = if (fuel.configured) "Quedan ~${fuel.remainingKm} km" else "Falta la autonomía",
        badgePositive = fuel.configured && !fuel.low
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Navegar dentro de Vectra (si no, con Google Maps)",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f)
            )
            Switch(checked = ownNavigation, onCheckedChange = {
                ownNavigation = it
                prefs.ownNavigation = it
            })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Al navegar, volver solo de Maps a Vectra",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f)
            )
            Switch(checked = autoDashboard, onCheckedChange = {
                autoDashboard = it
                prefs.autoDashboard = it
            })
        }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Cuántos kilómetros rinde el tanque lleno. Es una estimación: descontá algo por las dudas.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(6.dp))
        AddressField(
            label = "Autonomía (km)",
            initial = prefs.tankRangeKm.takeIf { it > 0 }?.toString().orEmpty(),
            placeholder = "Por ejemplo, 250",
            onSave = {
                prefs.tankRangeKm = it.filter(Char::isDigit).toIntOrNull() ?: 0
                onFuelChanged()
            }
        )
        Text(
            text = "Desde la última carga: ${fuel.sinceRefuelKm.toInt()} km. También podés decir «tanque lleno».",
            style = MaterialTheme.typography.bodySmall
        )
        OutlinedButton(onClick = onTankFilled, modifier = Modifier.fillMaxWidth()) { Text("Llené el tanque") }
    }
}

@Composable
private fun MessagesSection(prefs: RidePrefs) {
    var mode by remember { mutableStateOf(prefs.announceMode) }
    val labels = mapOf(
        AnnounceMode.ALL to "Todos los mensajes",
        AnnounceMode.PRIORITY to "Solo los contactos prioritarios",
        AnnounceMode.OFF to "No avisar"
    )
    SectionCard(
        title = "WhatsApp por voz",
        badgeText = if (mode == AnnounceMode.OFF) "Apagado" else "Activo",
        badgePositive = mode != AnnounceMode.OFF
    ) {
        Text(
            text = "Con el casco conectado, Vectra avisa quién escribió y pregunta si lo lee. " +
                "Solo responde si se lo pedís, con una de estas frases.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        labels.forEach { (option, label) ->
            TextButton(onClick = {
                mode = option
                prefs.announceMode = option
            }) { Text(if (option == mode) "✓ $label" else label) }
        }
        var contacts by remember { mutableStateOf(prefs.priorityContacts.joinToString(", ")) }
        AddressField(
            label = "Contactos prioritarios",
            initial = contacts,
            placeholder = "Nombres separados por comas",
            onSave = {
                prefs.priorityContacts = RidePrefs.splitNames(it)
                contacts = it
            }
        )
        var replies by remember { mutableStateOf(prefs.quickReplies) }
        replies.forEachIndexed { index, reply ->
            AddressField(
                label = "Respuesta ${index + 1}",
                initial = reply,
                placeholder = "Frase corta",
                onSave = { text ->
                    prefs.quickReplies = replies.mapIndexed { i, old -> if (i == index) text else old }
                    replies = prefs.quickReplies
                }
            )
        }
    }
}

@Composable
private fun NavigationPlacesSection(
    homeAddress: String,
    workAddress: String,
    onSaveHome: (String) -> Unit,
    onSaveWork: (String) -> Unit
) {
    val configured = homeAddress.isNotBlank() || workAddress.isNotBlank()
    SectionCard(
        title = "Navegación (Google Maps)",
        badgeText = if (configured) "Configurado" else "Opcional",
        badgePositive = configured
    ) {
        Text(
            text = "Por voz (doble toque): \"estación de servicio\", \"nafta\", \"café\", " +
                "\"comida\", \"cajero\" o \"farmacia\" navegan al más cercano. " +
                "\"Llevame a casa\" / \"al trabajo\" usan las direcciones de abajo.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(12.dp))
        AddressField(label = "Casa", initial = homeAddress, onSave = onSaveHome)
        Spacer(modifier = Modifier.height(12.dp))
        AddressField(label = "Trabajo", initial = workAddress, onSave = onSaveWork)
    }
}

@Composable
private fun AddressField(
    label: String,
    initial: String,
    placeholder: String = "Dirección o lugar",
    onSave: (String) -> Unit
) {
    var text by rememberSaveable(initial) { mutableStateOf(initial) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(modifier = Modifier.height(6.dp))
    val changed = text.trim() != initial.trim()
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End
    ) {
        TextButton(onClick = { onSave(text.trim()) }, enabled = changed) {
            Text(if (changed) "Guardar $label" else "Guardado")
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    badgeText: String,
    badgePositive: Boolean,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                StatusPill(text = badgeText, positive = badgePositive)
            }
            Spacer(modifier = Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
private fun StatusPill(
    text: String,
    positive: Boolean
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = if (positive) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        }
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (positive) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}

@Composable
private fun BackArrowIcon(
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cy = h / 2f
        val path = Path().apply {
            moveTo(w * 0.85f, cy)
            lineTo(w * 0.20f, cy)
            moveTo(w * 0.48f, h * 0.22f)
            lineTo(w * 0.18f, cy)
            lineTo(w * 0.48f, h * 0.78f)
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(
                width = size.minDimension * 0.11f,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
        )
    }
}

@Composable
private fun VoskModelStatusBlock(
    modelState: VoskModelState,
    engineState: VoskEngineState,
    onDownloadClick: () -> Unit
) {
    when (modelState) {
        VoskModelState.NotDownloaded -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Modelo español offline (~39 MB) pendiente",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                OutlinedButton(onClick = onDownloadClick) {
                    Text("Descargar")
                }
            }
        }

        is VoskModelState.Downloading -> {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Descargando modelo español offline (${modelState.progressPercent}%)...",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { modelState.progressPercent / 100f },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        VoskModelState.Extracting -> {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Descomprimiendo modelo offline...",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }

        is VoskModelState.Ready -> {
            val engineSummary = when (engineState) {
                VoskEngineState.Listening -> "Modelo offline listo — escuchando sin tocar AudioFocus"
                VoskEngineState.CapturingCommand -> "Capturando comando offline (0 ms de delay)"
                VoskEngineState.LoadingModel -> "Cargando modelo offline en memoria..."
                VoskEngineState.Idle -> "Modelo offline listo (en espera)"
                is VoskEngineState.Error -> engineState.message
            }
            Text(
                text = engineSummary,
                style = MaterialTheme.typography.bodySmall,
                color = if (engineState is VoskEngineState.Error) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                }
            )
        }

        is VoskModelState.Error -> {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = modelState.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(onClick = onDownloadClick) {
                    Text("Reintentar descarga")
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun CopilotDashboardPreview() {
    VectraTheme {
        CopilotDashboardScreen(
            permissionsState = CopilotPermissionsState(
                postNotificationsGranted = true,
                recordAudioGranted = true,
                notificationListenerGranted = false
            ),
            isServiceRunning = true,
            serviceError = null,
            audioState = AudioHelperState(
                isReady = true,
                isSpeaking = false,
                activeLocaleTag = "es-AR"
            ),
            bluetoothState = BluetoothAudioState(
                isIntercomConnected = true,
                deviceName = "EJEAS V6 Pro"
            ),
            voiceState = VoiceCommandState(
                status = VoiceRecognitionStatus.Result("Poné música"),
                lastFinalText = "Poné música",
                history = listOf(
                    VoiceTranscriptEntry(1L, "Poné música", System.currentTimeMillis())
                )
            ),
            useFastVoskOnIntercom = true,
            voskModelState = VoskModelState.Ready("/mock"),
            voskEngineState = VoskEngineState.Listening,
            lastCommandExecution = CommandExecutionFeedback(
                commandLabel = "Activar música",
                detail = "Reproduciendo en Spotify."
            ),
            whatsAppState = WhatsAppListenerState(
                isConnected = true,
                lastMessage = WhatsAppMessage(
                    id = "1",
                    sender = "Mamá",
                    text = "¿A qué hora llegás?",
                    timestampMillis = System.currentTimeMillis(),
                    isPriority = true
                )
            ),
            onNavigateBack = {},
            onRequestPostNotifications = {},
            onRequestRecordAudio = {},
            onRequestBluetoothConnect = {},
            onOpenNotificationListenerSettings = {},
            onOpenAppSettings = {},
            onToggleService = {},
            onToggleVoiceListening = {},
            onToggleFastVoskOnIntercom = {},
            onDownloadVoskModel = {},
            onClearVoiceHistory = {},
            onSelectVoice = {},
            onOpenSystemTtsSettings = {},
            onTestSpeech = {},
            onTestSpeechOnHome = {},
            onStopSpeech = {}
        )
    }
}
