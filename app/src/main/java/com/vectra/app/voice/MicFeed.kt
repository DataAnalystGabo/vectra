package com.vectra.app.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * El micrófono de una escucha (el del casco o el del teléfono), entregado al reconocedor por un
 * tubo. Lo abre Vectra y no el reconocedor: así sirve el del casco, se descarta "Te escucho" para
 * que no se mezcle con lo que dice el usuario, y Google no hace sonar sus bips.
 *
 * @param gate con el canal del casco todavía abriéndose, devuelve true cuando ya entrega audio.
 * @param onRealAudio se llama en el primer audio real del casco: es el momento de decir "Te escucho".
 * @param isSpeaking mientras Vectra habla, no se escucha.
 * @param cueAsked se acaba de pedir "Te escucho", aunque todavía no haya empezado a sonar.
 * @param recording para probar en el banco: escucha este archivo WAV en vez del micrófono.
 */
class MicFeed(
    context: Context,
    private val useHelmet: Boolean,
    private val isSpeaking: () -> Boolean,
    private val cueAsked: Boolean = false,
    private val gate: (() -> Boolean)? = null,
    private val onRealAudio: (() -> Unit)? = null,
    private val recording: File? = null
) {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val pipe = ParcelFileDescriptor.createPipe()
    private val running = AtomicBoolean(false)
    private val pending = LinkedBlockingQueue<ByteArray>()
    private val someoneSpoke = AtomicBoolean(false)

    /** Extremo que lee el reconocedor. */
    val source: ParcelFileDescriptor get() = pipe[0]

    /** [onEnded] avisa, desde otro hilo, que ya no se entrega más audio. */
    fun start(onEnded: () -> Unit) {
        if (!running.compareAndSet(false, true)) return
        thread(name = "Vectra-MicTubo", isDaemon = true) { writeToPipe() }
        thread(name = "Vectra-Mic", isDaemon = true) {
            try {
                if (recording != null) playRecording(recording) else capture()
            } catch (e: Exception) {
                Log.e(TAG, "Falló la captura del micrófono (casco=$useHelmet).", e)
            } finally {
                running.set(false)
                pending.put(END)
                onEnded()
            }
        }
    }

    /** El reconocedor oyó que alguien empezó a hablar. */
    fun onSpeech() = someoneSpoke.set(true)

    /** Con el audio entregado así, el reconocedor no corta solo si nadie habla. */
    private fun isOver(deliveringSince: Long): Boolean {
        val elapsed = SystemClock.uptimeMillis() - deliveringSince
        return elapsed >= MAX_LISTEN_MS || (!someoneSpoke.get() && elapsed >= NO_SPEECH_MS)
    }

    /** No hay más audio: el reconocedor contesta con lo que ya escuchó. */
    fun finish() = running.set(false)

    /** Terminó la escucha. */
    fun close() {
        running.set(false)
        try {
            pipe[0].close()
        } catch (_: IOException) {
        }
    }

    private fun writeToPipe() {
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                while (true) {
                    val chunk = pending.take()
                    if (chunk === END) break
                    out.write(chunk)
                }
            }
        } catch (_: IOException) {
            // El reconocedor ya tiene su respuesta y cerró el tubo.
            running.set(false)
        }
    }

    @SuppressLint("MissingPermission")
    private fun capture() {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val recorder = AudioRecord(
            if (useHelmet) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE_HZ, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer * 2, CHUNK_SAMPLES * 2 * 4)
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            Log.e(TAG, "No se pudo abrir el micrófono (casco=$useHelmet).")
            return
        }
        inputDevice()?.let { recorder.setPreferredDevice(it) }
        val effects = if (useHelmet) HelmetAudioDspProcessor.attachHardwareEffects(recorder.audioSessionId) else null
        try {
            recorder.startRecording()
            deliver(recorder)
        } finally {
            try {
                recorder.stop()
            } catch (_: IllegalStateException) {
            }
            recorder.release()
            effects?.release()
        }
    }

    private fun deliver(recorder: AudioRecord) {
        val dsp = HelmetAudioDspProcessor(isBluetoothSco = useHelmet)
        val buffer = ShortArray(CHUNK_SAMPLES)
        val openedAt = SystemClock.uptimeMillis()
        var gateOpen = gate == null
        var realAudio = onRealAudio == null
        var deafUntil = if (cueAsked) openedAt + CUE_START_MS else 0L
        var deliveringSince = 0L
        while (running.get()) {
            val read = recorder.read(buffer, 0, buffer.size)
            if (read < 0) return
            if (read == 0) continue
            val now = SystemClock.uptimeMillis()
            if (!gateOpen) {
                if (gate?.invoke() == true) {
                    gateOpen = true
                } else if (now - openedAt >= GATE_MAX_WAIT_MS) {
                    Log.w(TAG, "El audio del casco no llegó en ${now - openedAt} ms.")
                    return
                } else {
                    continue
                }
            }
            if (!realAudio) {
                val peak = (0 until read).maxOf { abs(buffer[it].toInt()) }
                if (peak < REAL_AUDIO_PEAK && now - openedAt < REAL_AUDIO_MAX_WAIT_MS) continue
                realAudio = true
                deafUntil = now + CUE_START_MS
                Log.d(TAG, "Audio real del casco a los ${now - openedAt} ms (pico=$peak).")
                Handler(Looper.getMainLooper()).post { onRealAudio?.invoke() }
            }
            if (now < deafUntil || (deliveringSince == 0L && isSpeaking())) continue
            if (deliveringSince == 0L) {
                deliveringSince = now
                Log.i(TAG, "Escuchando (casco=$useHelmet) a los ${now - openedAt} ms de abrir el micrófono.")
            } else if (isOver(deliveringSince)) {
                Log.i(TAG, "Se cierra la escucha (alguien habló=${someoneSpoke.get()}).")
                return
            }
            dsp.processInPlace(buffer, read)
            pending.put(buffer.toBytes(read))
        }
    }

    /** Entrega el archivo al ritmo real y sigue con silencio, como un micrófono. */
    private fun playRecording(file: File) {
        val bytes = file.readBytes()
        while (running.get() && gate?.invoke() == false) SystemClock.sleep(CHUNK_MS)
        if (!running.get()) return
        onRealAudio?.let { cue -> Handler(Looper.getMainLooper()).post { cue() } }
        if (cueAsked || onRealAudio != null) SystemClock.sleep(CUE_START_MS)
        while (running.get() && isSpeaking()) SystemClock.sleep(CHUNK_MS)
        Log.i(TAG, "Empieza la grabación ${file.name} (casco=$useHelmet).")
        val startedAt = SystemClock.uptimeMillis()
        var offset = WAV_HEADER_BYTES
        var sent = 0
        while (running.get() && !isOver(startedAt)) {
            val chunk = ByteArray(CHUNK_SAMPLES * 2)
            if (offset < bytes.size) {
                bytes.copyInto(chunk, 0, offset, minOf(offset + chunk.size, bytes.size))
                offset += chunk.size
                if (offset >= bytes.size) Log.i(TAG, "Fin de la grabación ${file.name}.")
            }
            pending.put(chunk)
            sent++
            SystemClock.sleep((startedAt + sent * CHUNK_MS - SystemClock.uptimeMillis()).coerceAtLeast(0L))
        }
    }

    private fun inputDevice(): AudioDeviceInfo? =
        audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.firstOrNull {
            if (useHelmet) {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            } else {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
            }
        }

    private fun ShortArray.toBytes(count: Int): ByteArray {
        val out = ByteArray(count * 2)
        for (i in 0 until count) {
            val sample = this[i].toInt()
            out[i * 2] = sample.toByte()
            out[i * 2 + 1] = (sample shr 8).toByte()
        }
        return out
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        private const val TAG = "Vectra.MicFeed"
        private const val CHUNK_SAMPLES = 640
        private const val CHUNK_MS = 40L
        private const val WAV_HEADER_BYTES = 44
        private const val CUE_START_MS = 400L
        private const val GATE_MAX_WAIT_MS = 2_500L
        private const val REAL_AUDIO_MAX_WAIT_MS = 1_500L
        /** El silencio digital que manda el casco antes de abrirse no pasa de unos 8. */
        private const val REAL_AUDIO_PEAK = 60
        private const val MAX_LISTEN_MS = 12_000L
        private const val NO_SPEECH_MS = 5_000L
        private val END = ByteArray(0)
    }
}
