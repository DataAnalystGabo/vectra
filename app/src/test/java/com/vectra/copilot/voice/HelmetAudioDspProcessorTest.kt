package com.vectra.copilot.voice

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class HelmetAudioDspProcessorTest {

    @Test
    fun attenuatesLowFrequencyWindRumbleWhilePreservingSpeechBand() {
        val sampleRate = 16_000
        val numSamples = 6_400 // 400 ms

        val windSignal = ShortArray(numSamples) { i ->
            (16_000.0 * sin(2.0 * PI * 45.0 * i / sampleRate)).toInt().toShort()
        }
        val speechSignal = ShortArray(numSamples) { i ->
            (12_000.0 * sin(2.0 * PI * 1_100.0 * i / sampleRate)).toInt().toShort()
        }

        val dspWind = HelmetAudioDspProcessor(isBluetoothSco = true)
        val dspSpeech = HelmetAudioDspProcessor(isBluetoothSco = true)

        dspWind.processInPlace(windSignal, windSignal.size)
        dspSpeech.processInPlace(speechSignal, speechSignal.size)

        // Medimos RMS tras el transitorio inicial (segunda mitad de la ventana)
        val windOutRms = computeRms(windSignal, numSamples / 2, numSamples)
        val speechOutRms = computeRms(speechSignal, numSamples / 2, numSamples)

        // A 45 Hz el filtro Butterworth de 2.º orden (fc=150 Hz) debe reducir >80% del retumbo
        assertTrue("Expected wind rumble < 2500 RMS but got $windOutRms", windOutRms < 2_500.0)
        // A 1.1 kHz (banda vocal de consonantes y formantes) la señal debe mantenerse fuerte y clara
        assertTrue("Expected speech band > 8000 RMS but got $speechOutRms", speechOutRms > 8_000.0)
    }

    private fun computeRms(samples: ShortArray, from: Int, to: Int): Double {
        var sumSq = 0.0
        for (i in from until to) {
            val v = samples[i].toDouble()
            sumSq += v * v
        }
        return sqrt(sumSq / (to - from))
    }
}
