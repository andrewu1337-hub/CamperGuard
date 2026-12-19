package com.camperguard.app.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Handles CameraX lifecycle in the foreground service:
 * - Low-light adaptive motion detection on downsampled Y-plane grid (32x24)
 * - Flashlight steady beam & blinding strobe mode
 * - Instant JPEG frame extraction for Telegram /photo & Live MJPEG Server
 * - 720p/SD MP4 video recording with audio
 */
class GuardCameraController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val scope: CoroutineScope,
    private val onMotionDetected: (score: Float) -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var strobeJob: Job? = null

    @Volatile
    var motionEnabled: Boolean = true

    @Volatile
    var motionSensitivity: Int = 75 // 1..100

    @Volatile
    var isTorchOn: Boolean = false
        private set

    @Volatile
    var isRecording: Boolean = false
        private set

    @Volatile
    var needJpegFrames: Boolean = false

    @Volatile
    var latestJpegFrame: ByteArray? = null
        private set

    // Motion detector state (32x24 luminance grid suppresses high-ISO dark noise)
    private val gridW = 32
    private val gridH = 24
    private var bgGrid: FloatArray? = null
    private var ignoreMotionUntilMs: Long = 0L
    private var lastJpegCaptureMs: Long = 0L

    fun startCamera(onReady: () -> Unit = {}) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                bindUseCases(provider)
                onReady()
            } catch (e: Exception) {
                Log.e("GuardCamera", "Failed to start camera", e)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun bindUseCases(provider: ProcessCameraProvider) {
        provider.unbindAll()

        val analysis = ImageAnalysis.Builder()
            .setTargetResolution(Size(640, 480))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { it.setAnalyzer(executor, ::analyzeFrame) }

        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.fromOrderedList(
                    listOf(Quality.HD, Quality.SD, Quality.LOWEST)
                )
            )
            .build()
        videoCapture = VideoCapture.withOutput(recorder)

        camera = provider.bindToLifecycle(
            lifecycleOwner,
            CameraSelector.DEFAULT_BACK_CAMERA,
            analysis,
            videoCapture
        )

        // Boost exposure for low-light campervan interior
        try {
            val expRange = camera?.cameraInfo?.exposureState?.exposureCompensationRange
            if (expRange != null && expRange.upper > 0) {
                camera?.cameraControl?.setExposureCompensationIndex(expRange.upper)
            }
        } catch (_: Exception) {
        }

        // Ignore first 2 seconds while auto-exposure settles
        ignoreMotionUntilMs = System.currentTimeMillis() + 2000L
    }

    private fun analyzeFrame(image: ImageProxy) {
        try {
            val now = System.currentTimeMillis()

            // Capture JPEG frame for Live MJPEG or on-demand Telegram snapshot (~5 fps max)
            if ((needJpegFrames || latestJpegFrame == null) && (now - lastJpegCaptureMs >= 180L)) {
                latestJpegFrame = YuvToJpegHelper.toJpegBytes(image, quality = 72)
                lastJpegCaptureMs = now
            }

            if (!motionEnabled || now < ignoreMotionUntilMs) return

            val currentGrid = computeLuminanceGrid(image)
            val prev = bgGrid
            if (prev == null) {
                bgGrid = currentGrid
                return
            }

            // Adaptive sensitivity mapping:
            // Higher sensitivity -> lower pixel-diff threshold & fewer changed cells required
            val pixelThreshold = (34f - (motionSensitivity * 0.24f)).coerceIn(8f, 34f)
            val requiredChangedRatio = (0.14f - (motionSensitivity * 0.0011f)).coerceIn(0.025f, 0.14f)

            var changedCells = 0
            var totalDiff = 0f
            for (i in currentGrid.indices) {
                val diff = abs(currentGrid[i] - prev[i])
                if (diff > pixelThreshold) {
                    changedCells++
                    totalDiff += diff
                }
                // Slow exponential moving average adapts to gradual lighting shifts
                prev[i] = prev[i] * 0.90f + currentGrid[i] * 0.10f
            }

            val changedRatio = changedCells.toFloat() / currentGrid.size
            if (changedRatio >= requiredChangedRatio) {
                // Cooldown so a single motion doesn't spam callbacks every frame
                ignoreMotionUntilMs = now + 2500L
                val score = (changedRatio * 100f)
                onMotionDetected(score)
            }
        } catch (e: Exception) {
            Log.w("GuardCamera", "Frame analysis error", e)
        } finally {
            image.close()
        }
    }

    private fun computeLuminanceGrid(image: ImageProxy): FloatArray {
        val yPlane = image.planes[0]
        val buf = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        val w = image.width
        val h = image.height

        val cellW = (w / gridW).coerceAtLeast(1)
        val cellH = (h / gridH).coerceAtLeast(1)
        val grid = FloatArray(gridW * gridH)

        for (gy in 0 until gridH) {
            val yStart = gy * cellH
            for (gx in 0 until gridW) {
                val xStart = gx * cellW
                var sum = 0
                var count = 0
                var y = yStart
                while (y < yStart + cellH && y < h) {
                    val rowOffset = y * rowStride
                    var x = xStart
                    while (x < xStart + cellW && x < w) {
                        val v = buf.get(rowOffset + x * pixelStride).toInt() and 0xFF
                        sum += v
                        count++
                        x += 2
                    }
                    y += 2
                }
                grid[gy * gridW + gx] = if (count > 0) sum.toFloat() / count else 0f
            }
        }
        return grid
    }

    fun setTorch(on: Boolean) {
        stopStrobe()
        isTorchOn = on
        // Ignore sudden brightness jump for 1.8s so torch doesn't self-trigger motion
        ignoreMotionUntilMs = System.currentTimeMillis() + 1800L
        try {
            camera?.cameraControl?.enableTorch(on)
        } catch (e: Exception) {
            Log.w("GuardCamera", "Torch toggle failed", e)
        }
    }

    /**
     * Blinding strobe burst for [durationMs], then holds torch steady [keepOnAfter]
     * so recorded video is clearly illuminated without flicker.
     */
    fun triggerFlashAlert(strobe: Boolean, durationMs: Long = 2200L, keepOnAfter: Boolean = true) {
        stopStrobe()
        ignoreMotionUntilMs = System.currentTimeMillis() + durationMs + 2000L
        if (!strobe) {
            setTorch(true)
            return
        }
        strobeJob = scope.launch {
            val endAt = System.currentTimeMillis() + durationMs
            var state = true
            while (isActive && System.currentTimeMillis() < endAt) {
                isTorchOn = state
                try {
                    camera?.cameraControl?.enableTorch(state)
                } catch (_: Exception) {
                }
                state = !state
                delay(110L)
            }
            isTorchOn = keepOnAfter
            try {
                camera?.cameraControl?.enableTorch(keepOnAfter)
            } catch (_: Exception) {
            }
        }
    }

    fun stopStrobe() {
        strobeJob?.cancel()
        strobeJob = null
    }

    /**
     * Captures a fresh JPEG snapshot (optionally turning on torch briefly for pitch-dark scenes).
     */
    suspend fun captureFreshPhoto(useFlash: Boolean): ByteArray? {
        val wasTorchOn = isTorchOn
        val prevNeed = needJpegFrames
        needJpegFrames = true
        if (useFlash && !wasTorchOn) {
            setTorch(true)
            delay(550L) // Let auto-exposure adjust to flash
        } else {
            delay(250L)
        }
        val frame = latestJpegFrame
        needJpegFrames = prevNeed
        if (useFlash && !wasTorchOn && !isRecording) {
            setTorch(false)
        }
        return frame
    }

    /**
     * Records an MP4 clip for [durationSeconds] and delivers the File to [onFinished].
     */
    fun recordVideoClip(
        durationSeconds: Int,
        withTorch: Boolean,
        onFinished: (File?) -> Unit
    ) {
        if (isRecording) {
            onFinished(null)
            return
        }
        val vc = videoCapture ?: run {
            onFinished(null)
            return
        }

        isRecording = true
        if (withTorch) {
            setTorch(true)
        }

        val outDir = File(context.cacheDir, "videos").apply { mkdirs() }
        val videoFile = File(outDir, "alert_${System.currentTimeMillis()}.mp4")
        val outputOptions = FileOutputOptions.Builder(videoFile).build()

        var pending = vc.output.prepareRecording(context, outputOptions)
        val hasAudio = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasAudio) {
            pending = pending.withAudioEnabled()
        }

        activeRecording = pending.start(ContextCompat.getMainExecutor(context)) { event ->
            if (event is VideoRecordEvent.Finalize) {
                isRecording = false
                activeRecording = null
                if (withTorch) {
                    setTorch(false)
                }
                if (event.hasError()) {
                    Log.e("GuardCamera", "Video error: ${event.error}")
                    onFinished(null)
                } else {
                    onFinished(videoFile)
                }
            }
        }

        // Stop automatically after durationSeconds
        scope.launch {
            delay(durationSeconds * 1000L)
            try {
                activeRecording?.stop()
            } catch (_: Exception) {
            }
        }
    }

    fun release() {
        stopStrobe()
        try {
            activeRecording?.stop()
        } catch (_: Exception) {
        }
        try {
            camera?.cameraControl?.enableTorch(false)
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
        executor.shutdown()
    }
}
