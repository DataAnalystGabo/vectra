package com.motopilot.app.voice

import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import kotlin.math.sqrt

/**
 * Procesador DSP en tiempo real (cero asignaciones por frame) diseñado para limpiar la señal
 * del micrófono del intercomunicador del casco frente a viento y música en reproducción:
 *
 * 1. Efectos HAL nativos de Android sobre la sesión del `AudioRecord`:
 *    - [AcousticEchoCanceler] (AEC): resta la señal de referencia de música (YouTube Music / Spotify)
 *      que sale del teléfono y se filtra desde los parlantes del casco hacia el micrófono boom.
 *    - [NoiseSuppressor] (NS): atenúa ruido estacionario de viento y motor.
 *    - [AutomaticGainControl] (AGC): estabiliza el nivel vocal del piloto.
 * 2. Filtro pasa-altos Butterworth de 2.º orden a 150 Hz (@ 16 kHz): elimina el retumbo aerodinámico
 *    del viento en el casco y los graves de la música (<145 Hz) sin afectar los formantes de voz.
 * 3. Clarificador de consonantes para Bluetooth SCO: compensa la atenuación de agudos (1.2–3.5 kHz)
 *    de la espuma cortaviento del micrófono y del códec HFP para que las oclusivas K-P-T de
 *    "Co-pi-lo-to" entren nítidas al decodificador acústico de Vosk.
 * 4. Seguidor adaptativo de piso de ruido (música/viento estacionario) para distinguir picos de voz
 *    reales cercanos al micrófono frente a sonido de fondo constante.
 */
class HelmetAudioDspProcessor(
    private val isBluetoothSco: Boolean
) {

    class HardwareEffectsHandle(
        private val echoCanceler: AcousticEchoCanceler?,
        private val noiseSuppressor: NoiseSuppressor?,
        private val autoGainControl: AutomaticGainControl?
    ) {
        fun release() {
            try {
                echoCanceler?.release()
            } catch (_: Exception) {
            }
            try {
                noiseSuppressor?.release()
            } catch (_: Exception) {
            }
            try {
                autoGainControl?.release()
            } catch (_: Exception) {
            }
        }
    }

    // Estado del biquad Butterworth HPF 150 Hz @ 16 kHz (Direct Form II Transposed)
    private var z1: Float = 0f
    private var z2: Float = 0f
    private var prevHpfSample: Float = 0f

    // Seguidor adaptativo de piso de ruido estacionario (viento / música constante)
    private var noiseFloorRms: Float = 0.018f
    private var recentPeakSnrRatio: Float = 1f

    /**
     * Filtra `pcmBuffer[0 until count]` in-place y devuelve el RMS normalizado (0f..1f)
     * de la banda vocal limpia.
     */
    fun processInPlace(pcmBuffer: ShortArray, count: Int): Float {
        if (count <= 0) return 0f

        var sumSquares = 0.0
        var s1 = z1
        var s2 = z2
        var prevHpf = prevHpfSample
        val applyScoConsonantBoost = isBluetoothSco

        for (i in 0 until count) {
            val x = pcmBuffer[i].toFloat()

            // Biquad Butterworth HPF 150 Hz @ 16 kHz
            val hpf = (HPF_B0 * x) + s1
            s1 = (HPF_B1 * x) - (HPF_A1 * hpf) + s2
            s2 = (HPF_B2 * x) - (HPF_A2 * hpf)

            // Realce suave de consonantes oclusivas (k, p, t) en Bluetooth HFP/SCO
            val shaped = if (applyScoConsonantBoost) {
                (hpf + (SCO_HIGH_SHELF_COEFF * (hpf - prevHpf))) * SCO_MAKEUP_GAIN
            } else {
                hpf
            }
            prevHpf = hpf

            val clamped = shaped.toInt().coerceIn(-32768, 32767)
            pcmBuffer[i] = clamped.toShort()

            val norm = clamped / 32768.0
            sumSquares += norm * norm
        }

        z1 = s1
        z2 = s2
        prevHpfSample = prevHpf

        val rawRms = sqrt(sumSquares / count).toFloat()
        val uiScaledRms = (rawRms * 5.4f).coerceIn(0f, 1f)

        // Actualización asimétrica del piso de ruido:
        // - Si la energía baja, el piso desciende rápido para seguir pausas de la música.
        // - Si la energía sube de forma sostenida, el piso sube muy lento (no se traga la voz).
        noiseFloorRms = if (rawRms < noiseFloorRms) {
            (noiseFloorRms * 0.75f) + (rawRms * 0.25f)
        } else {
            (noiseFloorRms * 0.985f) + (rawRms * 0.015f)
        }.coerceIn(0.008f, 0.22f)

        val currentSnr = rawRms / noiseFloorRms.coerceAtLeast(0.008f)
        recentPeakSnrRatio = maxOf(currentSnr, recentPeakSnrRatio * 0.86f)

        return uiScaledRms
    }

    /**
     * Indica si en los últimos ~300 ms hubo una modulación vocal real por encima del piso
     * estacionario de música/viento (evita falsos disparos cuando suena música instrumental
     * o ruido constante sin que el piloto hable).
     */
    fun hasRecentVocalModulationOverNoise(): Boolean {
        return recentPeakSnrRatio >= MIN_VOCAL_SNR_RATIO
    }

    /**
     * Indica si el bloque actual sigue teniendo energía vocal activa por encima del piso de ruido
     * (permite hacer endpointing rápido aun cuando hay música suave sonando de fondo).
     */
    fun isCurrentFrameVocalActive(uiScaledRms: Float): Boolean {
        val dynamicFloor = (noiseFloorRms * 5.4f * 1.45f).coerceAtLeast(0.062f)
        return uiScaledRms >= dynamicFloor
    }

    companion object {
        private const val TAG = "MotoPilot.HelmetDsp"

        // Coeficientes Butterworth 2.º orden High-Pass fc = 150 Hz, fs = 16000 Hz
        private const val HPF_B0 = 0.9592031f
        private const val HPF_B1 = -1.9184062f
        private const val HPF_B2 = 0.9592031f
        private const val HPF_A1 = -1.9167412f
        private const val HPF_A2 = 0.9200713f

        private const val SCO_HIGH_SHELF_COEFF = 0.34f
        private const val SCO_MAKEUP_GAIN = 1.18f
        private const val MIN_VOCAL_SNR_RATIO = 1.32f

        /**
         * Adjunta cancelador de eco acústico (música), supresor de ruido (viento/motor) y AGC
         * del HAL de Android a la sesión del `AudioRecord` si el dispositivo los soporta.
         */
        fun attachHardwareEffects(audioSessionId: Int): HardwareEffectsHandle {
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            var agc: AutomaticGainControl? = null

            if (audioSessionId > 0) {
                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        aec = AcousticEchoCanceler.create(audioSessionId)?.also {
                            it.enabled = true
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo activar AcousticEchoCanceler.", e)
                }

                try {
                    if (NoiseSuppressor.isAvailable()) {
                        ns = NoiseSuppressor.create(audioSessionId)?.also {
                            it.enabled = true
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo activar NoiseSuppressor.", e)
                }

                try {
                    if (AutomaticGainControl.isAvailable()) {
                        agc = AutomaticGainControl.create(audioSessionId)?.also {
                            it.enabled = true
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo activar AutomaticGainControl.", e)
                }
            }

            Log.i(
                TAG,
                "DSP HAL en AudioRecord(session=$audioSessionId): AEC=${aec?.enabled == true}, NS=${ns?.enabled == true}, AGC=${agc?.enabled == true}"
            )
            return HardwareEffectsHandle(aec, ns, agc)
        }
    }
}
