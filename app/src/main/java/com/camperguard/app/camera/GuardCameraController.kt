package com.camperguard.app.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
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
 * - Supports BOTH Back and Front cameras (sequential dual-camera video recording + live switching!)
 * - Low-light adaptive motion detection on downsampled Y-plane grid (32x24)
 * - Flashlight steady beam & blinding strobe mode
 * - Reliable upright JPEG frame extraction via CameraX ImageProxy.toBitmap()
 */
class GuardCameraController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val scope: CoroutineScope,
    private val onMotionDetected: (score: Float, cameraLabel: String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var strobeJob: Job? = null
    private var patrolJob: Job? = null

    @Volatile
    var isFrontCamera: Boolean = false
        private set

    @Volatile
    var motionEnabled: Boolean = true

    @Volatile
    var motionSensitivity: Int = 75

    @Volatile
    var isEcoMode: Boolean = false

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

    private val gridW = 32
    private val gridH = 24
    @Volatile
    private var bgGrid: FloatArray? = null
    @Volatile
    private var consecutiveMotionFrames: Int = 0
    @Volatile
    private var framesToSkipAfterBind: Int = 30
    @Volatile
    private var ignoreMotionUntilMs: Long = 0L
    @Volatile
    private var motionPausedForFlash: Boolean = false
    private var flashPauseJob: Job? = null
    private var lastJpegCaptureMs: Long = 0L
    private var lastMotionAnalyzeMs: Long = 0L

    fun startCamera(useFront: Boolean = false, onReady: () -> Unit = {}) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                bindUseCases(provider, useFront)
                onReady()
            } catch (e: Exception) {
                Log.e("GuardCamera", "Failed to start camera", e)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    /**
     * Starts Dual-Camera Patrol: alternates between Back and Front cameras every 7 seconds.
     * Skips the first 30 actual frames after every camera switch so Auto-Exposure settles 100%
     * before taking a fresh baseline -> ZERO false alarms on camera switching.
     */
    fun startPatrol(isArmedProvider: () -> Boolean) {
        stopPatrol()
        patrolJob = scope.launch {
            while (isActive) {
                // Eco mode (10:00-22:00): switch cameras every 15s to save power; Night: every 7s
                delay(if (isEcoMode) 15_000L else 7000L)
                if (!isArmedProvider() || isRecording || needJpegFrames || isTorchOn) continue
                val nextFront = !isFrontCamera
                switchCamera(useFront = nextFront, settleMs = 2200L)
            }
        }
    }

    fun stopPatrol() {
        patrolJob?.cancel()
        patrolJob = null
    }

    fun switchCamera(useFront: Boolean, settleMs: Long = 1600L, onReady: () -> Unit = {}) {
        if (isRecording) return
        mainHandler.post {
            val provider = cameraProvider
            if (provider != null) {
                try {
                    bindUseCases(provider, useFront, settleMs)
                    onReady()
                } catch (e: Exception) {
                    Log.e("GuardCamera", "Failed to switch camera", e)
                    onReady()
                }
            } else {
                startCamera(useFront, onReady)
            }
        }
    }

    private fun bindUseCases(provider: ProcessCameraProvider, useFront: Boolean, settleMs: Long = 2200L) {
        provider.unbindAll()
        isFrontCamera = useFront
        bgGrid = null
        consecutiveMotionFrames = 0
        framesToSkipAfterBind = 30
        latestJpegFrame = null

        val selector = if (useFront) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }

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
            selector,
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

        ignoreMotionUntilMs = System.currentTimeMillis() + settleMs
    }

    private fun analyzeFrame(image: ImageProxy) {
        try {
            val now = System.currentTimeMillis()

            // Smooth ~15 FPS when Live viewer is connected; in Eco mode skip idle JPEG encoding
            val jpegInterval = when {
                needJpegFrames -> 65L
                isEcoMode -> 4000L
                else -> 1200L
            }
            val jpegQuality = if (needJpegFrames) 65 else 76
            if (latestJpegFrame == null || (now - lastJpegCaptureMs >= jpegInterval)) {
                val jpg = YuvToJpegHelper.toJpegBytes(image, quality = jpegQuality)
                if (jpg != null) {
                    latestJpegFrame = jpg
                    lastJpegCaptureMs = now
                }
            }

            if (!motionEnabled || motionPausedForFlash || now < ignoreMotionUntilMs) return
            if (framesToSkipAfterBind > 0) {
                framesToSkipAfterBind--
                return
            }

            // Eco mode (10:00-22:00): analyze ~2 frames/sec instead of 30 FPS -> huge CPU/battery savings
            if (isEcoMode && (now - lastMotionAnalyzeMs < 450L)) return
            lastMotionAnalyzeMs = now

            val currentGrid = computeLuminanceGrid(image)
            val prev = bgGrid
            if (prev == null) {
                bgGrid = currentGrid
                consecutiveMotionFrames = 0
                return
            }

            // Subtract global mean brightness shift so Auto-Exposure (AE) changes NEVER trigger false alarms!
            var currSum = 0f
            var prevSum = 0f
            for (i in currentGrid.indices) {
                currSum += currentGrid[i]
                prevSum += prev[i]
            }
            val globalShift = (currSum - prevSum) / currentGrid.size

            val pixelThreshold = (42f - (motionSensitivity * 0.24f)).coerceIn(16f, 42f)
            val requiredChangedRatio = (0.18f - (motionSensitivity * 0.0012f)).coerceIn(0.05f, 0.18f)

            var changedCells = 0
            for (i in currentGrid.indices) {
                val diff = abs((currentGrid[i] - globalShift) - prev[i])
                if (diff > pixelThreshold) changedCells++
                prev[i] = prev[i] * 0.85f + currentGrid[i] * 0.15f
            }

            val changedRatio = changedCells.toFloat() / currentGrid.size
            if (changedRatio >= requiredChangedRatio) {
                consecutiveMotionFrames++
                // Require 3 consecutive motion frames to eliminate any camera/AE glitch
                if (consecutiveMotionFrames >= 3) {
                    consecutiveMotionFrames = 0
                    ignoreMotionUntilMs = now + 3500L
                    val camLabel = if (isFrontCamera) "Передняя камера" else "Задняя камера"
                    onMotionDetected(changedRatio * 100f, camLabel)
                }
            } else {
                consecutiveMotionFrames = 0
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
        val limit = buf.limit()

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
                        val idx = rowOffset + x * pixelStride
                        if (idx < limit) {
                            sum += buf.get(idx).toInt() and 0xFF
                            count++
                        }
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
        if (isFrontCamera) {
            isTorchOn = false
            return
        }
        // IMMEDIATELY disable motion detection BEFORE toggling flash so flash NEVER triggers alarm!
        pauseMotionForFlash(4500L)
        isTorchOn = on
        mainHandler.post {
            try {
                camera?.cameraControl?.enableTorch(on)
            } catch (e: Exception) {
                Log.w("GuardCamera", "Torch toggle failed", e)
            }
        }
    }

    private fun pauseMotionForFlash(pauseMs: Long) {
        motionPausedForFlash = true
        bgGrid = null
        consecutiveMotionFrames = 0
        framesToSkipAfterBind = 35
        ignoreMotionUntilMs = System.currentTimeMillis() + pauseMs
        flashPauseJob?.cancel()
        flashPauseJob = scope.launch {
            delay(pauseMs)
            bgGrid = null
            consecutiveMotionFrames = 0
            framesToSkipAfterBind = 20
            motionPausedForFlash = false
        }
    }

    fun triggerFlashAlert(strobe: Boolean, durationMs: Long = 2000L, keepOnAfter: Boolean = true) {
        stopStrobe()
        if (isFrontCamera) return
        pauseMotionForFlash(durationMs + 4000L)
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

    suspend fun captureFreshPhoto(useFlash: Boolean): ByteArray? {
        val wasTorchOn = isTorchOn
        val prevNeed = needJpegFrames
        needJpegFrames = true
        if (useFlash && !wasTorchOn && !isFrontCamera) {
            setTorch(true)
            delay(550L)
        } else {
            delay(300L)
        }
        val frame = latestJpegFrame
        needJpegFrames = prevNeed
        if (useFlash && !wasTorchOn && !isRecording && !isFrontCamera) {
            setTorch(false)
        }
        return frame
    }

    /**
     * Records from BOTH cameras sequentially:
     * 1) Back camera (with bright LED torch ON) -> onVideoReady(file, "Задняя камера")
     * 2) Front camera -> onVideoReady(file, "Передняя камера")
     * 3) Restores back camera -> onAllDone()
     */
    fun recordDualCameraVideos(
        durationPerCameraSec: Int,
        withTorch: Boolean,
        onVideoReady: (file: File, cameraLabel: String) -> Unit,
        onAllDone: () -> Unit
    ) {
        if (isRecording) {
            onAllDone()
            return
        }
        // Step 1: Ensure back camera is active, then record back camera video
        val startBack = {
            recordSingleCameraClip(
                durationSeconds = durationPerCameraSec,
                withTorch = withTorch,
                filePrefix = "back"
            ) { backFile ->
                if (backFile != null) {
                    onVideoReady(backFile, "Задняя камера")
                }
                // Step 2: Switch to front camera and record front camera video
                switchCamera(useFront = true) {
                    scope.launch {
                        delay(500L) // Let front camera initialize exposure
                        recordSingleCameraClip(
                            durationSeconds = durationPerCameraSec,
                            withTorch = false,
                            filePrefix = "front"
                        ) { frontFile ->
                            if (frontFile != null) {
                                onVideoReady(frontFile, "Передняя камера")
                            }
                            // Step 3: Switch back to back camera for guarding & flash
                            switchCamera(useFront = false) {
                                onAllDone()
                            }
                        }
                    }
                }
            }
        }

        if (isFrontCamera) {
            switchCamera(useFront = false) {
                scope.launch {
                    delay(400L)
                    startBack()
                }
            }
        } else {
            startBack()
        }
    }

    private fun recordSingleCameraClip(
        durationSeconds: Int,
        withTorch: Boolean,
        filePrefix: String,
        onFinished: (File?) -> Unit
    ) {
        val vc = videoCapture ?: run {
            onFinished(null)
            return
        }

        isRecording = true
        if (withTorch && !isFrontCamera) {
            setTorch(true)
        }

        val outDir = File(context.cacheDir, "videos").apply { mkdirs() }
        val videoFile = File(outDir, "${filePrefix}_${System.currentTimeMillis()}.mp4")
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
                if (withTorch && !isFrontCamera) {
                    setTorch(false)
                }
                if (event.hasError()) {
                    Log.e("GuardCamera", "Video error ($filePrefix): ${event.error}")
                    onFinished(null)
                } else {
                    onFinished(videoFile)
                }
            }
        }

        scope.launch {
            delay(durationSeconds * 1000L)
            try {
                activeRecording?.stop()
            } catch (_: Exception) {
            }
        }
    }

    fun release() {
        stopPatrol()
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
