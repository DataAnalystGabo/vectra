package com.motopilot.app.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.Normalizer

data class WhatsAppMessage(
    val id: String,
    val sender: String,
    val text: String,
    val timestampMillis: Long,
    val isPriority: Boolean
)

data class WhatsAppListenerState(
    val isConnected: Boolean = false,
    val lastMessage: WhatsAppMessage? = null,
    val lastPriorityMessage: WhatsAppMessage? = null,
    val priorityContacts: List<String> = WhatsAppListenerService.PRIORITY_CONTACTS
)

/**
 * NotificationListenerService que intercepta únicamente notificaciones de WhatsApp (com.whatsapp),
 * aplica un filtro básico de contactos prioritarios y expone el último mensaje mediante StateFlow.
 */
class WhatsAppListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        _state.update { it.copy(isConnected = true) }
        Log.i(TAG, "WhatsAppListenerService conectado.")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        _state.update { it.copy(isConnected = false) }
        Log.w(TAG, "WhatsAppListenerService desconectado.")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != WHATSAPP_PACKAGE) return
        if (sbn.isOngoing) return

        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = notification.extras ?: return
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        val regularText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        val messageText = if (!bigText.isNullOrBlank()) bigText else regularText.orEmpty()

        if (sender.isBlank() || messageText.isBlank()) return

        val priority = isPriorityContact(sender)
        val intercepted = WhatsAppMessage(
            id = "${sbn.key}_${sbn.postTime}",
            sender = sender,
            text = messageText,
            timestampMillis = sbn.postTime,
            isPriority = priority
        )

        if (priority) {
            Log.i(TAG, "[PRIORITARIO] WhatsApp de '$sender': $messageText")
        } else {
            Log.d(TAG, "[FILTRADO] WhatsApp de '$sender': $messageText")
        }

        _state.update { current ->
            current.copy(
                isConnected = true,
                lastMessage = intercepted,
                lastPriorityMessage = if (priority) intercepted else current.lastPriorityMessage
            )
        }
    }

    companion object {
        private const val TAG = "MotoPilot.WhatsApp"
        const val WHATSAPP_PACKAGE = "com.whatsapp"

        /**
         * Lista hardcodeada de nombres prioritarios para validación del MVP.
         * La comparación ignora mayúsculas/minúsculas y acentos.
         */
        val PRIORITY_CONTACTS: List<String> = listOf(
            "Mamá",
            "Papá",
            "Casa",
            "Amor",
            "Emergencia",
            "Trabajo"
        )

        private val _state = MutableStateFlow(WhatsAppListenerState())
        val state: StateFlow<WhatsAppListenerState> = _state.asStateFlow()

        internal fun isPriorityContact(
            sender: String,
            priorityContacts: List<String> = PRIORITY_CONTACTS
        ): Boolean {
            val normalizedSender = normalizeText(sender)
            if (normalizedSender.isBlank()) return false
            return priorityContacts.any { contact ->
                val normalizedContact = normalizeText(contact)
                normalizedContact.isNotBlank() && normalizedSender.contains(normalizedContact)
            }
        }

        private fun normalizeText(input: String): String {
            val decomposed = Normalizer.normalize(input, Normalizer.Form.NFD)
            return DIACRITICS_REGEX.replace(decomposed, "").lowercase().trim()
        }

        private val DIACRITICS_REGEX = "\\p{InCombiningDiacriticalMarks}+".toRegex()
    }
}
