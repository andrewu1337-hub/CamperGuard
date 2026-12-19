package com.camperguard.app.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.camperguard.app.R
import com.camperguard.app.audio.DeterrentSoundEngine
import com.camperguard.app.camera.GuardCameraController
import com.camperguard.app.config.GuardConfig
import com.camperguard.app.network.LiveMjpegServer
import com.camperguard.app.network.TelegramBotClient
import com.camperguard.app.sensors.VibrationAndSoundSensors
import com.camperguard.app.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

enum class GuardMode { DISARMED, ARMING, ARMED, ALARM }

data class GuardUiState(
    val mode: GuardMode = GuardMode.DISARMED,
    val countdownSec: Int = 0,
    val lastEvent: String = "Система готова к работе",
    val liveUrl: String = "",
    val snoringActive: Boolean = false
)

/**
 * Foreground LifecycleService that keeps CameraX, low-light motion detection,
 * RV vibration & sound sensors, snoring simulator, flashlight, Telegram bot,
 * and Live MJPEG stream running reliably even when the screen is dimmed/off.
 */
class GuardService : LifecycleService() {

    companion object {
        const val ACTION_ARM = "com.camperguard.app.ACTION_ARM"
        const val ACTION_ARM_IMMEDIATE = "com.camperguard.app.ACTION_ARM_IMMEDIATE"
        const val ACTION_DISARM = "com.camperguard.app.ACTION_DISARM"
        const val ACTION_TEST_ALARM = "com.camperguard.app.ACTION_TEST_ALARM"
        const val ACTION_TOGGLE_SNORE_TEST = "com.camperguard.app.ACTION_TOGGLE_SNORE_TEST"

        private const val CHANNEL_ID = "camper_guard_channel"
        private const val NOTIF_ID = 1001

        private val _uiState = MutableStateFlow(GuardUiState())
        val uiState: StateFlow<GuardUiState> = _uiState
    }

    private lateinit var config: GuardConfig
    private lateinit var soundEngine: DeterrentSoundEngine
    private lateinit var cameraController: GuardCameraController
    private lateinit var sensors: VibrationAndSoundSensors
    private lateinit var telegram: TelegramBotClient
    private var liveServer: LiveMjpegServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var armCountdownJob: Job? = null
    private var watchJob: Job? = null
    private var batteryJob: Job? = null
    private var ecoScheduleJob: Job? = null
    private var lastEcoState: Boolean? = null
    private var lowBatteryWarned = false
    private var lastAlarmTriggerMs = 0L

    override fun onCreate() {
        super.onCreate()
        config = GuardConfig(this)
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("Инициализация охраны..."))
        acquireWakeLock()

        soundEngine = DeterrentSoundEngine(this, lifecycleScope)

        cameraController = GuardCameraController(
            context = this,
            lifecycleOwner = this,
            scope = lifecycleScope,
            onMotionDetected = { score, camLabel ->
                if (_uiState.value.mode == GuardMode.ARMED) {
                    onIntrusionDetected("Движение ($camLabel, ${score.toInt()}%)", fromCamera = true)
                }
            }
        )

        sensors = VibrationAndSoundSensors(
            context = this,
            scope = lifecycleScope,
            isSelfAudioPlaying = {
                soundEngine.isPlayingAudio || soundEngine.isSnoringActive || cameraController.isRecording
            },
            onVibrationTriggered = { mag ->
                if (_uiState.value.mode == GuardMode.ARMED) {
                    onIntrusionDetected(
                        "Вибрация/качка автодома (${String.format(Locale.US, "%.2f", mag)} м/с²)",
                        fromCamera = false
                    )
                }
            },
            onSoundTriggered = { rms ->
                if (_uiState.value.mode == GuardMode.ARMED) {
                    onIntrusionDetected("Резкий звук/дверь (уровень $rms)", fromCamera = false)
                }
            }
        )

        telegram = TelegramBotClient(
            tokenProvider = { config.telegramBotToken },
            chatIdProvider = { config.telegramChatId }
        )

        cameraController.startCamera()
        startLiveServerIfEnabled()
        startTelegramPolling()
        startBatteryMonitor()
        startEcoScheduler()
    }

    private fun isEcoActiveNow(): Boolean {
        if (!config.ecoModeEnabled) return false
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return hour in 10..21 // 10:00 .. 21:59
    }

    private fun startEcoScheduler() {
        ecoScheduleJob?.cancel()
        ecoScheduleJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                val ecoNow = isEcoActiveNow()
                cameraController.isEcoMode = ecoNow
                if (_uiState.value.mode == GuardMode.ARMED && lastEcoState != ecoNow) {
                    lastEcoState = ecoNow
                    if (ecoNow) {
                        // Daytime Eco (10:00 - 22:00): pause snoring, throttle camera & patrol
                        soundEngine.stopSnoring()
                        _uiState.value = _uiState.value.copy(
                            snoringActive = false,
                            lastEvent = "[${nowTime()}] 🌿 Включён дневной Эко-режим (10:00–22:00)"
                        )
                        updateNotification("🌿 Эко-охрана (10:00–22:00)")
                    } else {
                        // Night Full Mode (22:00 - 10:00): resume snoring & full-speed low-light watch
                        if (config.snoringEnabled) {
                            soundEngine.startSnoring(config.snoringVolumePercent)
                        }
                        _uiState.value = _uiState.value.copy(
                            snoringActive = config.snoringEnabled,
                            lastEvent = "[${nowTime()}] 🌙 Включён ночной режим охраны (22:00–10:00)"
                        )
                        updateNotification("🛡 Ночная охрана (храп: ${if (config.snoringEnabled) "ВКЛ" else "ВЫКЛ"})")
                    }
                }
                delay(60_000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_ARM -> beginArming(withDelay = true)
            ACTION_ARM_IMMEDIATE -> beginArming(withDelay = false)
            ACTION_DISARM -> disarmSystem()
            ACTION_TEST_ALARM -> onIntrusionDetected("Ручной тест тревоги", fromCamera = true)
            ACTION_TOGGLE_SNORE_TEST -> toggleSnoreTest()
        }
        return START_STICKY
    }

    private fun beginArming(withDelay: Boolean) {
        armCountdownJob?.cancel()
        soundEngine.stopAlarm()
        val delaySec = if (withDelay) config.armDelaySeconds else 0

        if (delaySec <= 0) {
            activateArmedMode()
            return
        }

        armCountdownJob = lifecycleScope.launch {
            for (sec in delaySec downTo 1) {
                _uiState.value = _uiState.value.copy(
                    mode = GuardMode.ARMING,
                    countdownSec = sec,
                    lastEvent = "Постановка на охрану через $sec сек..."
                )
                updateNotification("Постановка на охрану: $sec сек")
                delay(1000L)
            }
            activateArmedMode()
        }
    }

    private fun activateArmedMode() {
        config.wasArmedPersisted = true
        cameraController.motionEnabled = config.motionDetectionEnabled
        cameraController.motionSensitivity = config.motionSensitivity
        when (config.cameraGuardMode) {
            "PATROL" -> cameraController.startPatrol { _uiState.value.mode == GuardMode.ARMED }
            "FRONT" -> {
                cameraController.stopPatrol()
                cameraController.switchCamera(useFront = true)
            }
            else -> {
                cameraController.stopPatrol()
                cameraController.switchCamera(useFront = false)
            }
        }
        sensors.vibrationEnabled = config.vibrationDetectionEnabled
        sensors.vibrationSensitivity = config.vibrationSensitivity
        sensors.soundEnabled = config.soundDetectionEnabled
        sensors.soundSensitivity = config.soundSensitivity
        sensors.start()

        val ecoNow = isEcoActiveNow()
        lastEcoState = ecoNow
        cameraController.isEcoMode = ecoNow

        val shouldSnoreNow = config.snoringEnabled && !ecoNow
        if (shouldSnoreNow) {
            soundEngine.startSnoring(config.snoringVolumePercent)
        } else {
            soundEngine.stopSnoring()
        }

        val ts = nowTime()
        val modeLabel = if (ecoNow) "🌿 ЭКО-РЕЖИМ (10:00–22:00)" else "🌙 НОЧНОЙ РЕЖИМ"
        _uiState.value = _uiState.value.copy(
            mode = GuardMode.ARMED,
            countdownSec = 0,
            snoringActive = shouldSnoreNow,
            lastEvent = "[$ts] Под охраной • $modeLabel (храп: ${if (shouldSnoreNow) "ВКЛ" else "ВЫКЛ"})"
        )
        updateNotification(if (ecoNow) "🌿 Эко-охрана (10:00–22:00)" else "🛡 Автодом под охраной")

        lifecycleScope.launch {
            telegram.sendMessage(
                "🛡 Страж Автодома ВКЛЮЧЁН!\n" +
                    "Батарея: ${getBatteryPercent()}%\n" +
                    "Храп: ${if (config.snoringEnabled) "ВКЛ" else "ВЫКЛ"}\n" +
                    "Команды: /photo /video /watch /live /say /yell /status"
            )
        }
    }

    private fun disarmSystem() {
        config.wasArmedPersisted = false
        armCountdownJob?.cancel()
        watchJob?.cancel()
        sensors.stop()
        soundEngine.stopSnoring()
        soundEngine.stopAlarm()
        cameraController.stopPatrol()
        cameraController.setTorch(false)
        cameraController.motionEnabled = false

        _uiState.value = _uiState.value.copy(
            mode = GuardMode.DISARMED,
            countdownSec = 0,
            snoringActive = false,
            lastEvent = "[${nowTime()}] Охрана снята"
        )
        updateNotification("Охрана выключена")
    }

    private fun stopAlarmOnly() {
        soundEngine.stopAlarm()
        cameraController.stopStrobe()
        cameraController.setTorch(false)
        val newMode = if (config.wasArmedPersisted) GuardMode.ARMED else GuardMode.DISARMED
        _uiState.value = _uiState.value.copy(
            mode = newMode,
            lastEvent = "[${nowTime()}] 🔇 Тревога/сирена остановлена удалённо"
        )
        updateNotification(if (newMode == GuardMode.ARMED) "🛡 Автодом под охраной" else "Охрана выключена")
    }

    private fun toggleSnoreTest() {
        if (soundEngine.isSnoringActive) {
            soundEngine.stopSnoring()
            _uiState.value = _uiState.value.copy(
                snoringActive = false,
                lastEvent = "[${nowTime()}] Тест храпа остановлен"
            )
        } else {
            soundEngine.startSnoring(config.snoringVolumePercent)
            _uiState.value = _uiState.value.copy(
                snoringActive = true,
                lastEvent = "[${nowTime()}] Тест храпа запущен (${config.snoringVolumePercent}%)"
            )
        }
    }

    private fun onIntrusionDetected(reason: String, fromCamera: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastAlarmTriggerMs < 25_000L && !reason.startsWith("Ручной")) return
        lastAlarmTriggerMs = now

        val wasArmed = _uiState.value.mode == GuardMode.ARMED
        val ts = nowTime()
        val sirenNote = if (fromCamera) " (сирена NL через 20 сек!)" else " (датчик — без сирены)"
        _uiState.value = _uiState.value.copy(
            mode = GuardMode.ALARM,
            lastEvent = "[$ts] ТРЕВОГА: $reason$sirenNote"
        )
        updateNotification("🚨 ТРЕВОГА: $reason")

        // 1. Instant flashlight / strobe!
        if (config.flashOnTrigger) {
            cameraController.triggerFlashAlert(
                strobe = config.flashStrobeMode,
                durationMs = 2000L,
                keepOnAfter = true
            )
        }

        // 2. Deterrent audio: Dutch Police Siren triggers ONLY on camera motion, strictly 20s later!
        soundEngine.triggerAlarm(
            mode = config.alarmSoundMode,
            customAudioUri = config.customAudioUri,
            allowDelayedSiren = fromCamera,
            sirenDelaySec = 20
        )

        // 3. Instant photo + Dual-camera MP4 videos -> Telegram
        lifecycleScope.launch(Dispatchers.IO) {
            delay(500L)
            val photo = cameraController.captureFreshPhoto(useFlash = false)
            val caption = "🚨 ТРЕВОГА В АВТОДОМЕ!\nПричина: $reason\n" +
                (if (fromCamera) "⏱ Сирена полиции NL включится через 20 сек (/disarm для отмены)\n" else "") +
                "Время: $ts\nБатарея: ${getBatteryPercent()}%"
            if (photo != null) {
                telegram.sendPhoto(photo, caption)
            } else {
                telegram.sendMessage(caption)
            }

            // Record videos from BOTH cameras (back with torch + front) and send each to Telegram!
            cameraController.recordDualCameraVideos(
                durationPerCameraSec = config.videoDurationSeconds.coerceAtMost(10),
                withTorch = config.flashOnTrigger,
                onVideoReady = { videoFile, camLabel ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        if (videoFile.exists()) {
                            telegram.sendVideo(videoFile, "🎥 $camLabel ($reason, $ts)")
                            videoFile.delete()
                        }
                    }
                },
                onAllDone = {
                    lifecycleScope.launch(Dispatchers.IO) {
                        delay(2000L)
                        if (wasArmed && _uiState.value.mode == GuardMode.ALARM) {
                            _uiState.value = _uiState.value.copy(
                                mode = GuardMode.ARMED,
                                snoringActive = config.snoringEnabled
                            )
                            updateNotification("🛡 Автодом под охраной")
                            if (config.snoringEnabled) {
                                soundEngine.startSnoring(config.snoringVolumePercent)
                            }
                        } else if (!wasArmed) {
                            _uiState.value = _uiState.value.copy(mode = GuardMode.DISARMED)
                            updateNotification("Охрана выключена")
                        }
                    }
                }
            )
        }
    }

    private fun startLiveServerIfEnabled() {
        if (!config.liveStreamEnabled) return
        val server = LiveMjpegServer(
            context = this,
            port = config.liveStreamPort,
            scope = lifecycleScope,
            frameProvider = { cameraController.latestJpegFrame },
            onStreamClientsChanged = { active ->
                cameraController.needJpegFrames = active > 0
            },
            onFlashToggle = { on -> cameraController.setTorch(on) },
            onYell = { onIntrusionDetected("Команда с Live-панели", fromCamera = true) },
            onStopAlarm = { stopAlarmOnly() },
            onSnoreToggle = { on ->
                if (on) soundEngine.startSnoring(config.snoringVolumePercent)
                else soundEngine.stopSnoring()
                _uiState.value = _uiState.value.copy(snoringActive = on)
            },
            onSay = { text -> soundEngine.speakCustomPhrase(text) },
            onSwitchCamera = { useFront -> cameraController.switchCamera(useFront) },
            onPlayVoiceFile = { file -> soundEngine.playVoiceFile(file) },
            onLivePcmChunk = { pcm -> soundEngine.playLivePcmChunk(pcm) }
        )
        server.start()
        liveServer = server
        val ip = server.getLocalIpAddress()
        val url = if (ip != null) "https://$ip:${server.httpsPort}" else ""
        _uiState.value = _uiState.value.copy(liveUrl = url)
    }

    private fun startTelegramPolling() {
        telegram.startCommandPolling(
            scope = lifecycleScope,
            cacheDir = cacheDir,
            onCommand = { cmd, args ->
            when (cmd) {
                "/start", "/help" -> {
                    telegram.sendMessage(
                        "🛡 Команды Стража Автодома:\n" +
                            "/photo — фото со вспышкой прямо сейчас\n" +
                            "/video — записать видео с ОБОИХ камер (задняя + передняя)\n" +
                            "/cam front | back — переключить камеру\n" +
                            "/watch — серия живых фото каждые 3 сек (36 сек)\n" +
                            "/live — ссылка на прямую видеотрансляцию\n" +
                            "/say <текст> — крикнуть фразу через динамик\n" +
                            "🎤 Голосовое сообщение боту — сразу проиграет ваш живой голос на 100% громкости!\n" +
                            "/yell — включить сирену и вспышку\n" +
                            "/stop — 🔇 остановить тревогу/сирену (охрана остаётся)\n" +
                            "/snore on | off — включить/выключить храп\n" +
                            "/flash on | off — включить/выключить вспышку\n" +
                            "/arm | /disarm — поставить/снять охрану\n" +
                            "/status — состояние и заряд батареи"
                    )
                }

                "/photo" -> {
                    val photo = cameraController.captureFreshPhoto(useFlash = true)
                    if (photo != null) {
                        telegram.sendPhoto(photo, "📸 Фото по запросу (${nowTime()})")
                    } else {
                        telegram.sendMessage("⚠️ Камера ещё не готова")
                    }
                }

                "/video" -> {
                    telegram.sendMessage("🎥 Записываю видео с ОБОИХ камер (задняя со вспышкой + передняя)...")
                    cameraController.recordDualCameraVideos(
                        durationPerCameraSec = config.videoDurationSeconds.coerceAtMost(10),
                        withTorch = true,
                        onVideoReady = { file, camLabel ->
                            lifecycleScope.launch(Dispatchers.IO) {
                                if (file.exists()) {
                                    telegram.sendVideo(file, "🎥 $camLabel (${nowTime()})")
                                    file.delete()
                                }
                            }
                        },
                        onAllDone = { }
                    )
                }

                "/cam" -> {
                    val front = args.lowercase().contains("front") || args.lowercase().contains("перед")
                    cameraController.switchCamera(front) {
                        lifecycleScope.launch {
                            telegram.sendMessage(if (front) "🤳 Включена передняя камера" else "📷 Включена задняя камера")
                        }
                    }
                }

                "/watch" -> {
                    watchJob?.cancel()
                    watchJob = lifecycleScope.launch(Dispatchers.IO) {
                        telegram.sendMessage("👁 Запускаю живой просмотр (12 кадров с вспышкой)...")
                        cameraController.setTorch(true)
                        cameraController.needJpegFrames = true
                        delay(500L)
                        try {
                            for (i in 1..12) {
                                if (!isActive) break
                                val frame = cameraController.latestJpegFrame
                                if (frame != null) {
                                    telegram.sendPhoto(frame, "👁 Live кадр $i/12 (${nowTime()})")
                                }
                                delay(3000L)
                            }
                        } finally {
                            cameraController.needJpegFrames = false
                            if (!cameraController.isRecording) cameraController.setTorch(false)
                        }
                    }
                }

                "/live" -> {
                    val liveIp = liveServer?.getLocalIpAddress()
                    val url = if (liveIp != null) "https://$liveIp:${liveServer?.httpsPort ?: 8443}" else ""
                    if (url.isNotBlank()) {
                        _uiState.value = _uiState.value.copy(liveUrl = url)
                        telegram.sendMessage("📺 Прямая трансляция видео + ЖИВОГО ГОЛОСА (нажмите «Дополнительно → Перейти» для самоподписанного HTTPS):\n$url\n(или без HTTPS: http://$liveIp:${config.liveStreamPort})\n\nЧерез мобильный 4G/5G используйте /watch или /video.")
                    } else {
                        telegram.sendMessage("📶 Телефон сейчас на мобильном 4G/5G (без Wi-Fi).\nПрямая локальная ссылка доступна только по Wi-Fi или Tailscale.\nДля просмотра через 4G/5G напишите /watch или /video!")
                    }
                }

                "/say" -> {
                    if (args.isNotBlank()) {
                        soundEngine.speakCustomPhrase(args)
                        telegram.sendMessage("📢 Озвучено в автодоме: «$args»")
                    } else {
                        telegram.sendMessage("Пример: /say Эй, я тебя вижу, уходи быстро!")
                    }
                }

                "/yell" -> {
                    onIntrusionDetected("Удалённая тревога из Telegram", fromCamera = true)
                }

                "/stop" -> {
                    stopAlarmOnly()
                    telegram.sendMessage("🔇 Тревога и сирена отключены!")
                }

                "/snore" -> {
                    val on = args.lowercase() != "off"
                    if (on) soundEngine.startSnoring(config.snoringVolumePercent)
                    else soundEngine.stopSnoring()
                    _uiState.value = _uiState.value.copy(snoringActive = on)
                    telegram.sendMessage(if (on) "😴 Храп ВКЛЮЧЁН" else "🤫 Храп ВЫКЛЮЧЕН")
                }

                "/flash" -> {
                    val on = args.lowercase() != "off"
                    cameraController.setTorch(on)
                    telegram.sendMessage(if (on) "🔦 Вспышка ВКЛЮЧЕНА" else "🔦 Вспышка ВЫКЛЮЧЕНА")
                }

                "/arm" -> beginArming(withDelay = false)
                "/disarm" -> {
                    disarmSystem()
                    telegram.sendMessage("🔓 Охрана снята удалённо")
                }

                "/status" -> {
                    val st = _uiState.value
                    val ecoTxt = if (isEcoActiveNow()) "🌿 ЭКО (10:00–22:00)" else "🌙 НОЧНОЙ (22:00–10:00)"
                    telegram.sendMessage(
                        "📊 Статус Стража Автодома:\n" +
                            "Режим: ${st.mode} ($ecoTxt)\n" +
                            "Батарея: ${getBatteryPercent()}%\n" +
                            "Храп: ${if (st.snoringActive) "ВКЛ" else "ВЫКЛ"}\n" +
                            "Вспышка: ${if (cameraController.isTorchOn) "ВКЛ" else "ВЫКЛ"}\n" +
                            "Последнее событие: ${st.lastEvent}\n" +
                            "Live URL: ${st.liveUrl}"
                    )
                }
            }
        },
            onVoiceMessage = { voiceFile ->
                soundEngine.playVoiceFile(voiceFile)
                telegram.sendMessage("📢 Ваше голосовое воспроизведено в автодоме на 100% громкости!")
            }
        )
    }

    private fun startBatteryMonitor() {
        batteryJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                val pct = getBatteryPercent()
                if (pct in 1..15 && !lowBatteryWarned) {
                    lowBatteryWarned = true
                    telegram.sendMessage("🪫 Внимание! Низкий заряд телефона охраны в автодоме: $pct%!")
                } else if (pct > 25) {
                    lowBatteryWarned = false
                }
                delay(5 * 60 * 1000L)
            }
        }
    }

    private fun getBatteryPercent(): Int {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        return if (level >= 0 && scale > 0) (level * 100) / scale else -1
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CamperGuard::GuardWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "CamperGuard::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Watchdog for aggressive OEM task killers (realme UI / ColorOS):
     * if the app task is swiped away while armed, automatically revives the service in 2 seconds.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (config.wasArmedPersisted) {
            try {
                val restartIntent = Intent(this, BootCompletedReceiver::class.java).apply {
                    action = "com.camperguard.app.ACTION_RESTART_GUARD"
                }
                val pi = PendingIntent.getBroadcast(
                    this,
                    2002,
                    restartIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val am = getSystemService(ALARM_SERVICE) as AlarmManager
                am.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + 2000L,
                    pi
                )
            } catch (_: Exception) {
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Страж Автодома",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_guard_shield)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun nowTime(): String =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

    override fun onDestroy() {
        armCountdownJob?.cancel()
        watchJob?.cancel()
        batteryJob?.cancel()
        ecoScheduleJob?.cancel()
        telegram.stopCommandPolling()
        liveServer?.stop()
        sensors.stop()
        soundEngine.release()
        cameraController.release()
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
