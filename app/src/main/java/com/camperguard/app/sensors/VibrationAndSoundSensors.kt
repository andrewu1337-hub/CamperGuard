package com.camperguard.app.sensors

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sqrt

/**
 * Complementary dark-room sensors for a campervan:
 * 1. Accelerometer / Linear Acceleration: detects RV body rock when someone opens a door or steps inside.
 * 2. Acoustic spike detector: detects door creaks, knocks, or footsteps (pauses while app plays audio).
 */
class VibrationAndSoundSensors(
    private val context: Context,
    private val scope: CoroutineScope,
    private val isSelfAudioPlaying: () -> Boolean,
    private val onVibrationTriggered: (magnitude: Float) -> Unit,
    private val onSoundTriggered: (rms: Int) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val linearAccel: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val usesRawAccel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) == null

    private var gravity = floatArrayOf(0f, 0f, 9.81f)
    private var lastVibTriggerMs = 0L
    private var lastSoundTriggerMs = 0L

    private var soundJob: Job? = null
    private var audioRecord: AudioRecord? = null

    @Volatile
    var vibrationEnabled: Boolean = true

    @Volatile
    var vibrationSensitivity: Int = 70 // 1..100

    @Volatile
    var soundEnabled: Boolean = true

    @Volatile
    var soundSensitivity: Int = 65 // 1..100

    fun start() {
        if (vibrationEnabled && linearAccel != null) {
            sensorManager.registerListener(this, linearAccel, SensorManager.SENSOR_DELAY_NORMAL)
        }
        if (soundEnabled) {
            startSoundMonitor()
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        stopSoundMonitor()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!vibrationEnabled) return
        val now = System.currentTimeMillis()
        if (now - lastVibTriggerMs < 3000L) return

        val mag: Float = if (usesRawAccel) {
            val alpha = 0.85f
            gravity[0] = alpha * gravity[0] + (1 - alpha) * event.values[0]
            gravity[1] = alpha * gravity[1] + (1 - alpha) * event.values[1]
            gravity[2] = alpha * gravity[2] + (1 - alpha) * event.values[2]
            val lx = event.values[0] - gravity[0]
            val ly = event.values[1] - gravity[1]
            val lz = event.values[2] - gravity[2]
            sqrt(lx * lx + ly * ly + lz * lz)
        } else {
            val x = event.values[0]
            val y = event.values[1]
            val z = event.values[2]
            sqrt(x * x + y * y + z * z)
        }

        // Map sensitivity 1..100 -> threshold 2.5 m/s^2 (low) down to 0.22 m/s^2 (ultra)
        val threshold = (2.5f - (vibrationSensitivity * 0.0228f)).coerceIn(0.22f, 2.5f)
        if (mag >= threshold) {
            lastVibTriggerMs = now
            onVibrationTriggered(mag)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun startSoundMonitor() {
        val hasPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) return

        stopSoundMonitor()
        soundJob = scope.launch(Dispatchers.IO) {
            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return@launch

            val recorder = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            } catch (_: SecurityException) {
                return@launch
            }

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                return@launch
            }

            audioRecord = recorder
            val buf = ShortArray(minBuf / 2)
            try {
                recorder.startRecording()
                while (isActive && soundEnabled) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read <= 0) continue

                    // Never self-trigger while snoring, yelling, or recording
                    if (isSelfAudioPlaying()) continue

                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = buf[i].toDouble()
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / read).toInt()

                    // Map sensitivity 1..100 -> RMS threshold 6500 (low) down to 850 (high)
                    val threshold = (6500 - (soundSensitivity * 56)).coerceIn(850, 6500)
                    val now = System.currentTimeMillis()
                    if (rms >= threshold && now - lastSoundTriggerMs > 3000L) {
                        lastSoundTriggerMs = now
                        onSoundTriggered(rms)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    recorder.stop()
                    recorder.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun stopSoundMonitor() {
        soundJob?.cancel()
        soundJob = null
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
    }
}
