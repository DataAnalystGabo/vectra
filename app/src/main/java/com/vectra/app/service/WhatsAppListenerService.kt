package com.vectra.app.service

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.vectra.app.ride.MapsGuidance
import com.vectra.app.ride.RidePrefs
import java.text.Normalizer
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class WhatsAppMessage(
    val id: String,
    val sender: String,
    val text: String,
    val timestampMillis: Long,
    val isPriority: Boolean,
    /** Clave de la notificación: identifica la conversación. */
    val chatKey: String = "",
    val group: String? = null
)

data class WhatsAppListenerState(
    val isConnected: Boolean = false,
    val lastMessage: WhatsAppMessage? = null,
    val lastPriorityMessage: WhatsAppMessage? = null,
    /** Sin leer por voz ni en otro teléfono, del más viejo al más nuevo. */
    val unread: List<WhatsAppMessage> = emptyList()
)

/**
 * Lee dos cosas de las notificaciones: los mensajes de WhatsApp y las indicaciones de Google Maps
 * (ver [MapsGuidance]). El nombre se conserva porque Android ata el permiso concedido a esta clase.
 */
class WhatsAppListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        _state.update { it.copy(isConnected = true) }
        Log.i(TAG, "Lector de notificaciones conectado.")
        // Lo que ya estaba publicado: una navegación en curso se retoma; los mensajes viejos no se anuncian.
        try {
            activeNotifications?.forEach { handle(it, announce = false) }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudieron leer las notificaciones activas.", e)
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        _state.update { it.copy(isConnected = false) }
        Log.w(TAG, "Lector de notificaciones desconectado.")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) handle(sbn, announce = true)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        when (sbn?.packageName) {
            MapsGuidance.MAPS_PACKAGE ->
                if (sbn.notification?.category == Notification.CATEGORY_NAVIGATION) MapsGuidance.onRemoved()
            // Se leyó en el otro teléfono: ya no está pendiente.
            WHATSAPP_PACKAGE -> markRead(sbn.key)
        }
    }

    private fun handle(sbn: StatusBarNotification, announce: Boolean) {
        when (sbn.packageName) {
            MapsGuidance.MAPS_PACKAGE -> MapsGuidance.onPosted(this, sbn)
            WHATSAPP_PACKAGE -> onWhatsApp(sbn, announce)
        }
    }

    private fun onWhatsApp(sbn: StatusBarNotification, announce: Boolean) {
        if (sbn.isOngoing) return
        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val extras = notification.extras ?: return

        val style = lastStyledMessage(extras)
        // En una conversación, un mensaje sin remitente es el que escribió uno mismo.
        if (style != null && style.sender.isNullOrBlank()) return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val isGroup = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION)
        val groupTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim()
        val text = style?.text
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val sender = style?.sender?.takeIf { it.isNotBlank() } ?: title
        if (sender.isBlank() || text.isBlank()) return

        val replyAction = notification.actions?.firstOrNull { action ->
            action.remoteInputs?.any { it.allowFreeFormInput } == true
        }
        // Avisos propios de WhatsApp ("Buscando mensajes…") no son un chat: no se pueden responder.
        if (style == null && replyAction == null) return
        if (replyAction != null) replies[sbn.key] = replyAction

        accept(
            WhatsAppMessage(
                id = "${sbn.key}_${style?.time ?: sbn.postTime}_${text.hashCode()}",
                sender = sender,
                text = text,
                timestampMillis = style?.time ?: sbn.postTime,
                isPriority = isPriorityContact(sender, RidePrefs(this).priorityContacts),
                chatKey = sbn.key,
                group = if (isGroup) groupTitle ?: title else null
            ),
            announce
        )
    }

    private class StyledMessage(val sender: String?, val text: String, val time: Long)

    /** El último mensaje de una notificación de conversación; null si es de otro tipo. */
    private fun lastStyledMessage(extras: Bundle): StyledMessage? {
        @Suppress("DEPRECATION")
        val bundles = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
        val last = Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles).lastOrNull() ?: return null
        val text = last.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return null
        return StyledMessage(last.senderPerson?.name?.toString(), text, last.timestamp)
    }

    companion object {
        private const val TAG = "Vectra.WhatsApp"
        const val WHATSAPP_PACKAGE = "com.whatsapp"
        private const val MAX_UNREAD = 40

        private val replies = HashMap<String, Notification.Action>()

        private val _state = MutableStateFlow(WhatsAppListenerState())
        val state: StateFlow<WhatsAppListenerState> = _state.asStateFlow()

        private val _incoming = MutableSharedFlow<WhatsAppMessage>(extraBufferCapacity = 16)
        /** Mensajes recién llegados, para anunciarlos. */
        val incoming: SharedFlow<WhatsAppMessage> = _incoming.asSharedFlow()

        internal fun accept(message: WhatsAppMessage, announce: Boolean) {
            // WhatsApp vuelve a publicar la misma notificación varias veces.
            if (_state.value.unread.any { it.id == message.id } || _state.value.lastMessage?.id == message.id) return
            _state.update { current ->
                current.copy(
                    lastMessage = message,
                    lastPriorityMessage = if (message.isPriority) message else current.lastPriorityMessage,
                    unread = (current.unread + message).takeLast(MAX_UNREAD)
                )
            }
            Log.i(TAG, "Mensaje nuevo (prioritario=${message.isPriority}).")
            if (announce) _incoming.tryEmit(message)
        }

        fun markRead(chatKey: String) =
            _state.update { s -> s.copy(unread = s.unread.filter { it.chatKey != chatKey }) }

        fun canReply(chatKey: String): Boolean = replies.containsKey(chatKey)

        /** Usa la respuesta rápida de la notificación, igual que al escribir en ella. */
        fun reply(context: Context, chatKey: String, text: String): Boolean {
            val action = replies[chatKey] ?: return false
            val inputs = action.remoteInputs ?: return false
            return try {
                val results = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, text) } }
                val fill = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                RemoteInput.addResultsToIntent(inputs, fill, results)
                action.actionIntent.send(context, 0, fill)
                true
            } catch (e: PendingIntent.CanceledException) {
                Log.w(TAG, "WhatsApp ya no acepta la respuesta.", e)
                replies.remove(chatKey)
                false
            }
        }

        /** Compara palabras enteras: "Casa" no tiene que coincidir con "Casandra". */
        internal fun isPriorityContact(sender: String, priorityContacts: List<String>): Boolean {
            val name = " ${normalizeText(sender)} "
            return priorityContacts.any { contact ->
                val wanted = normalizeText(contact)
                wanted.isNotEmpty() && name.contains(" $wanted ")
            }
        }

        private fun normalizeText(input: String): String =
            Normalizer.normalize(input, Normalizer.Form.NFD)
                .replace(DIACRITICS_REGEX, "").lowercase()
                .replace(NON_WORD_REGEX, " ").trim()

        private val DIACRITICS_REGEX = "\\p{InCombiningDiacriticalMarks}+".toRegex()
        private val NON_WORD_REGEX = "[^\\p{L}\\p{N}]+".toRegex()
    }
}
