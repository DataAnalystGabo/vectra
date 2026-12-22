package com.vectra.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import com.vectra.app.engine.CopilotEngine
import com.vectra.app.util.PermissionUtils

/**
 * Recibe el doble toque del intercomunicador. Android solo sabe avisarlo abriendo una pantalla, así
 * que esta no dibuja nada y se cierra en el acto: lo que estaba a la vista (Maps, por ejemplo) sigue
 * ahí mientras el copiloto escucha desde el servicio.
 */
class VoiceTriggerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i("Vectra.VoiceTrigger", "Orden de voz del intercomunicador.")
        if (PermissionUtils.hasRecordAudioPermission(this)) {
            CopilotEngine.get(this).startActiveVoiceCapture(fromHeadsetVoiceCommand = true)
        } else {
            // Falta el permiso: solo la pantalla principal puede pedirlo.
            startActivity(
                Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_REQUEST_VOICE, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        finish()
    }
}
