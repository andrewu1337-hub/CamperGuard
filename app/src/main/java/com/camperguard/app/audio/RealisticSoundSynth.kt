package com.camperguard.app.audio

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh
import kotlin.random.Random

/**
 * Procedural DSP audio synthesizer tuned specifically for budget phone speakers
 * (emphasizing 300 Hz - 3.5 kHz presence so sounds feel loud and convincing).
 */
object RealisticSoundSynth {

    const val SAMPLE_RATE = 22050

    /**
     * Generates a 13-second natural human snoring loop with 3 varied breath cycles
     * (uvula flutter + nasal resonance + soft exhale + natural pauses).
     */
    fun generateSnoreLoopPcm(): ShortArray {
        val totalSeconds = 13.0
        val totalSamples = (SAMPLE_RATE * totalSeconds).toInt()
        val buffer = DoubleArray(totalSamples)
        val rng = Random(42)

        // 3 slightly different snore cycles so it doesn't sound mechanical
        data class Cycle(val startSec: Double, val inhaleDur: Double, val pitchHz: Double, val flutterHz: Double, val gain: Double)
        val cycles = listOf(
            Cycle(0.4, 1.55, 112.0, 27.0, 0.85),
            Cycle(4.6, 1.75, 104.0, 24.5, 0.95),
            Cycle(9.1, 1.45, 118.0, 29.0, 0.80)
        )

        var lpNoise = 0.0
        for (cycle in cycles) {
            val startIdx = (cycle.startSec * SAMPLE_RATE).toInt()
            val inhaleSamples = (cycle.inhaleDur * SAMPLE_RATE).toInt()
            val exhaleStart = startIdx + inhaleSamples + (0.25 * SAMPLE_RATE).toInt()
            val exhaleSamples = (0.85 * SAMPLE_RATE).toInt()

            // Inhale rattle (throat + uvula vibration + nasal harmonics)
            for (i in 0 until inhaleSamples) {
                val idx = startIdx + i
                if (idx >= totalSamples) break
                val t = i.toDouble() / SAMPLE_RATE
                val progress = i.toDouble() / inhaleSamples
                // Smooth attack and decay envelope
                val env = sin(PI * progress) * (0.65 + 0.35 * sin(2.0 * PI * cycle.flutterHz * t))
                val pitch = cycle.pitchHz * (1.0 + 0.08 * progress)
                // Glottal-like harmonic stack audible on small speakers
                val h1 = sin(2.0 * PI * pitch * t)
                val h2 = 0.65 * sin(2.0 * PI * pitch * 2.0 * t)
                val h3 = 0.55 * sin(2.0 * PI * pitch * 3.0 * t)
                val h4 = 0.35 * sin(2.0 * PI * pitch * 4.5 * t)
                val white = rng.nextDouble(-1.0, 1.0)
                lpNoise = lpNoise * 0.72 + white * 0.28
                val raw = (h1 + h2 + h3 + h4) * 0.32 + lpNoise * 0.55
                buffer[idx] += tanh(raw * 1.4) * env * cycle.gain
            }

            // Soft breathy exhale ("пф-ф-ф")
            for (i in 0 until exhaleSamples) {
                val idx = exhaleStart + i
                if (idx >= totalSamples) break
                val progress = i.toDouble() / exhaleSamples
                val env = sin(PI * progress) * exp(-1.2 * progress)
                val white = rng.nextDouble(-1.0, 1.0)
                lpNoise = lpNoise * 0.80 + white * 0.20
                buffer[idx] += lpNoise * env * 0.30
            }
        }

        return toPcm16(buffer)
    }

    /**
     * Generates a crisp two-part heavy metallic bolt / rack clack ("ЧК-ЧК!").
     * Very sharp in 1-5 kHz so it sounds startlingly real on budget speakers.
     */
    fun generateMetallicClackPcm(): ShortArray {
        val totalSamples = (SAMPLE_RATE * 0.85).toInt()
        val buffer = DoubleArray(totalSamples)
        val rng = Random(1337)

        fun addClick(offsetSec: Double, baseFreq: Double, durSec: Double, amp: Double) {
            val start = (offsetSec * SAMPLE_RATE).toInt()
            val len = (durSec * SAMPLE_RATE).toInt()
            for (i in 0 until len) {
                val idx = start + i
                if (idx >= totalSamples) break
                val t = i.toDouble() / SAMPLE_RATE
                val decay = exp(-t * 38.0)
                val ring = sin(2.0 * PI * baseFreq * t) +
                    0.7 * sin(2.0 * PI * (baseFreq * 1.63) * t) +
                    0.5 * sin(2.0 * PI * (baseFreq * 2.41) * t)
                val burst = rng.nextDouble(-1.0, 1.0) * exp(-t * 85.0)
                buffer[idx] += (ring * 0.55 + burst * 0.9) * decay * amp
            }
        }

        // Slide back + slide forward
        addClick(0.05, 1380.0, 0.14, 0.95)
        addClick(0.11, 1820.0, 0.12, 0.70)
        addClick(0.32, 1180.0, 0.18, 1.00)
        addClick(0.37, 2150.0, 0.14, 0.85)

        return toPcm16(buffer)
    }

    /**
     * Generates a sequence of 3 aggressive low-mid guard-dog barks with throat growl.
     */
    fun generateDogBarkPcm(): ShortArray {
        val totalSamples = (SAMPLE_RATE * 2.2).toInt()
        val buffer = DoubleArray(totalSamples)
        val rng = Random(77)

        val barkStarts = listOf(0.05, 0.55, 0.95, 1.55)
        var lp = 0.0
        for ((index, startSec) in barkStarts.withIndex()) {
            val dur = if (index == 2) 0.24 else 0.30
            val startIdx = (startSec * SAMPLE_RATE).toInt()
            val len = (dur * SAMPLE_RATE).toInt()
            var phase = 0.0
            for (i in 0 until len) {
                val idx = startIdx + i
                if (idx >= totalSamples) break
                val p = i.toDouble() / len
                // Fast sharp attack, resonant chest body, quick drop
                val env = if (p < 0.12) (p / 0.12) else exp(-3.8 * (p - 0.12))
                // Pitch drops from 390 Hz down to 165 Hz during bark
                val freq = 390.0 * (1.0 - 0.58 * p) + 18.0 * sin(2.0 * PI * 38.0 * p)
                phase += 2.0 * PI * freq / SAMPLE_RATE
                val vocal = sin(phase) + 0.75 * sin(2.0 * phase) + 0.55 * sin(3.0 * phase) + 0.35 * sin(4.5 * phase)
                val white = rng.nextDouble(-1.0, 1.0)
                lp = lp * 0.65 + white * 0.35
                val rough = (vocal * 0.45 + lp * 0.55) * (0.7 + 0.3 * sin(2.0 * PI * 42.0 * (i.toDouble() / SAMPLE_RATE)))
                buffer[idx] += tanh(rough * 1.9) * env * 0.98
            }
        }

        return toPcm16(buffer)
    }

    /**
     * Generates a piercing 2.4-second tactical alarm siren / horn.
     */
    fun generateAlarmSirenPcm(): ShortArray {
        val totalSamples = (SAMPLE_RATE * 2.4).toInt()
        val buffer = DoubleArray(totalSamples)
        var phase = 0.0
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val sweep = 1150.0 + 550.0 * sin(2.0 * PI * 2.8 * t)
            phase += 2.0 * PI * sweep / SAMPLE_RATE
            val wave = sin(phase) + 0.45 * sin(2.0 * phase) + 0.25 * sin(3.0 * phase)
            buffer[i] = tanh(wave * 1.4) * 0.92
        }
        return toPcm16(buffer)
    }

    private fun toPcm16(samples: DoubleArray): ShortArray {
        val out = ShortArray(samples.size)
        for (i in samples.indices) {
            val clamped = samples[i].coerceIn(-1.0, 1.0)
            out[i] = (clamped * Short.MAX_VALUE).toInt().toShort()
        }
        return out
    }
}
