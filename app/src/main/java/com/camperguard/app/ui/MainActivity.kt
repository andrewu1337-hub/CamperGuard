package com.camperguard.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.camperguard.app.R
import com.camperguard.app.config.GuardConfig
import com.camperguard.app.databinding.ActivityMainBinding
import com.camperguard.app.network.TelegramBotClient
import com.camperguard.app.service.GuardMode
import com.camperguard.app.service.GuardService
import com.camperguard.app.util.RealmeAntiSleepHelper
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var config: GuardConfig

    private var stealthTapCount = 0
    private var lastStealthTapMs = 0L
    private var isPinUnlockedThisSession = false

    private val cameraModeKeys = listOf("PATROL", "BACK", "FRONT")
    private val cameraModeLabels = listOf(
        "🔄 Патруль: обе камеры по очереди (360°)",
        "📷 Только задняя камера",
        "🤳 Только передняя камера"
    )

    private val alarmModeKeys = listOf(
        "DUTCH_SIREN_ONLY",
        "DOG_AND_VOICE",
        "CUSTOM"
    )
    private val alarmModeLabels = listOf(
        "🇳🇱 Сирена полиции Нидерландов (через 20 сек)",
        "🐕 Лай собаки",
        "🎵 Свой MP3/WAV файл"
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val cameraGranted = results[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (cameraGranted) {
            ensureServiceStarted()
        } else {
            Toast.makeText(this, "Нужен доступ к камере для охраны и вспышки!", Toast.LENGTH_LONG).show()
        }
    }

    private val audioPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
            config.customAudioUri = uri.toString()
            config.alarmSoundMode = "CUSTOM"
            binding.spAlarmMode.setSelection(alarmModeKeys.indexOf("CUSTOM"))
            Toast.makeText(this, "Свой звук выбран!", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Prevent phone from ever sleeping / locking while CamperGuard is open (especially with AMOLED Blackout mode)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        config = GuardConfig(this)
        setupUiFromConfig()
        setupListeners()
        observeServiceState()
        requestRequiredPermissions()

        // Block hardware/gesture Back button while Stealth Blackout screen is active
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.stealthOverlay.visibility == View.VISIBLE) {
                    requirePinIfSet("Выход из Чёрного экрана") {
                        enterStealthMode(false)
                    }
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        updateBatteryOptIndicator()
        // Re-lock screen automatically after Power-button screen OFF/ON if armed & PIN is set!
        val mode = GuardService.uiState.value.mode
        if (config.lockPinCode.isNotBlank() &&
            (mode == GuardMode.ARMED || mode == GuardMode.ALARM) &&
            !isPinUnlockedThisSession
        ) {
            enterStealthMode(true)
        }
    }

    override fun onPause() {
        super.onPause()
        // Whenever screen turns OFF or app loses focus, require PIN again on next wake
        isPinUnlockedThisSession = false
    }

    private fun updateBatteryOptIndicator() {
        val ignored = RealmeAntiSleepHelper.isBatteryOptimizationIgnored(this)
        if (ignored) {
            binding.tvBatteryOptStatus.text = "✅ Сон Android отключён (отлично! Используйте «Чёрный экран» на AMOLED)"
            binding.tvBatteryOptStatus.setTextColor(getColor(R.color.accent_green_bright))
        } else {
            binding.tvBatteryOptStatus.text = "⚠️ Оптимизация батареи ВКЛЮЧЕНА! Нажмите «1. Отключить сон», иначе realme может усыпить охрану."
            binding.tvBatteryOptStatus.setTextColor(getColor(R.color.accent_orange))
        }
    }

    private fun requestRequiredPermissions() {
        val perms = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            ensureServiceStarted()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun requestCallPermissionsIfNeeded() {
        val callPerms = listOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_CALL_LOG
        ).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (callPerms.isNotEmpty()) {
            permissionLauncher.launch(callPerms.toTypedArray())
        }
    }

    private fun ensureServiceStarted() {
        val intent = Intent(this, GuardService::class.java)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, GuardService::class.java).apply { this.action = action }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun setupUiFromConfig() {
        binding.swEcoMode.isChecked = config.ecoModeEnabled
        binding.swSnoring.isChecked = config.snoringEnabled
        binding.sbSnoreVol.progress = config.snoringVolumePercent
        binding.tvSnoreVolLabel.text = "Громкость храпа: ${config.snoringVolumePercent}%"

        binding.swFlash.isChecked = config.flashOnTrigger
        binding.swStrobe.isChecked = config.flashStrobeMode

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, alarmModeLabels)
        binding.spAlarmMode.adapter = adapter
        val modeIdx = alarmModeKeys.indexOf(config.alarmSoundMode).coerceAtLeast(0)
        binding.spAlarmMode.setSelection(modeIdx)

        binding.swMotion.isChecked = config.motionDetectionEnabled
        val camAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, cameraModeLabels)
        binding.spCameraMode.adapter = camAdapter
        binding.spCameraMode.setSelection(cameraModeKeys.indexOf(config.cameraGuardMode).coerceAtLeast(0))
        binding.sbMotionSens.progress = config.motionSensitivity
        binding.tvMotionSens.text = "Чувствительность камеры: ${config.motionSensitivity}%"

        binding.swVibration.isChecked = config.vibrationDetectionEnabled
        binding.sbVibSens.progress = config.vibrationSensitivity
        binding.tvVibSens.text = "Чувствительность качки: ${config.vibrationSensitivity}%"

        binding.swSound.isChecked = config.soundDetectionEnabled

        binding.etBotToken.setText(config.telegramBotToken)
        binding.etChatId.setText(config.telegramChatId)
        binding.swAutoAnswer.isChecked = config.autoAnswerEnabled
        binding.etOwnerPhone.setText(config.ownerPhoneNumber)
        binding.etLockPin.setText(config.lockPinCode)
    }

    private fun setupListeners() {
        binding.btnArmToggle.setOnClickListener {
            saveSettings(showToast = false)
            val currentMode = GuardService.uiState.value.mode
            if (currentMode == GuardMode.DISARMED) {
                sendServiceAction(GuardService.ACTION_ARM)
            } else {
                requirePinIfSet("Снять с охраны") {
                    sendServiceAction(GuardService.ACTION_DISARM)
                }
            }
        }

        binding.btnTestAlarm.setOnClickListener {
            saveSettings(showToast = false)
            sendServiceAction(GuardService.ACTION_TEST_ALARM)
        }

        binding.btnTestSnore.setOnClickListener {
            saveSettings(showToast = false)
            sendServiceAction(GuardService.ACTION_TOGGLE_SNORE_TEST)
        }

        binding.btnStealth.setOnClickListener {
            enterStealthMode(true)
        }

        val copyLiveAction = View.OnClickListener {
            val url = GuardService.uiState.value.liveUrl
            if (url.isNotBlank()) {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("CamperGuard Live URL", url))
                Toast.makeText(this, "Скопировано: $url", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Live-ссылка ещё запускается...", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnCopyLiveUrl.setOnClickListener(copyLiveAction)
        binding.tvLiveUrl.setOnClickListener(copyLiveAction)

        binding.btnDisableBatteryOpt.setOnClickListener {
            RealmeAntiSleepHelper.requestIgnoreBatteryOptimization(this)
        }

        binding.btnRealmeBgSettings.setOnClickListener {
            RealmeAntiSleepHelper.openRealmeAutoStartSettings(this)
        }

        binding.btnRealmeGuide.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Настройка анти-сна (realme 16 5G)")
                .setMessage(RealmeAntiSleepHelper.getRealmeChecklistText())
                .setPositiveButton("Понятно", null)
                .show()
        }

        binding.stealthOverlay.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastStealthTapMs < 700L) {
                stealthTapCount++
            } else {
                stealthTapCount = 1
            }
            lastStealthTapMs = now
            if (stealthTapCount >= 3) {
                stealthTapCount = 0
                requirePinIfSet("Выход из Чёрного экрана") {
                    enterStealthMode(false)
                }
            }
        }

        binding.btnPickAudio.setOnClickListener {
            audioPickerLauncher.launch(arrayOf("audio/*"))
        }

        binding.swAutoAnswer.setOnCheckedChangeListener { _, isChecked ->
            config.autoAnswerEnabled = isChecked
            if (isChecked) requestCallPermissionsIfNeeded()
        }

        binding.sbSnoreVol.setOnSeekBarChangeListener(simpleSeek { p ->
            val v = p.coerceAtLeast(10)
            config.snoringVolumePercent = v
            binding.tvSnoreVolLabel.text = "Громкость храпа: $v%"
        })

        binding.sbMotionSens.setOnSeekBarChangeListener(simpleSeek { p ->
            config.motionSensitivity = p.coerceAtLeast(1)
            binding.tvMotionSens.text = "Чувствительность камеры: ${config.motionSensitivity}%"
        })

        binding.sbVibSens.setOnSeekBarChangeListener(simpleSeek { p ->
            config.vibrationSensitivity = p.coerceAtLeast(1)
            binding.tvVibSens.text = "Чувствительность качки: ${config.vibrationSensitivity}%"
        })

        binding.spAlarmMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                config.alarmSoundMode = alarmModeKeys[pos]
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.spCameraMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                config.cameraGuardMode = cameraModeKeys[pos]
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.btnDetectChatId.setOnClickListener {
            val token = binding.etBotToken.text.toString().trim()
            if (token.isBlank()) {
                Toast.makeText(this, "Сначала вставьте токен бота от @BotFather", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch {
                val tg = TelegramBotClient({ token }, { "" })
                val foundId = tg.detectLatestChatId(token)
                if (foundId != null) {
                    binding.etChatId.setText(foundId)
                    config.telegramBotToken = token
                    config.telegramChatId = foundId
                    Toast.makeText(this@MainActivity, "Chat ID найден: $foundId", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "Не найдено. Напишите /start своему боту в Telegram и нажмите ещё раз!",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        binding.btnSaveSettings.setOnClickListener {
            saveSettings(showToast = true)
        }
    }

    private fun saveSettings(showToast: Boolean) {
        config.ecoModeEnabled = binding.swEcoMode.isChecked
        config.snoringEnabled = binding.swSnoring.isChecked
        config.flashOnTrigger = binding.swFlash.isChecked
        config.flashStrobeMode = binding.swStrobe.isChecked
        config.motionDetectionEnabled = binding.swMotion.isChecked
        config.vibrationDetectionEnabled = binding.swVibration.isChecked
        config.soundDetectionEnabled = binding.swSound.isChecked
        config.telegramBotToken = binding.etBotToken.text.toString()
        config.telegramChatId = binding.etChatId.text.toString()
        config.autoAnswerEnabled = binding.swAutoAnswer.isChecked
        config.ownerPhoneNumber = binding.etOwnerPhone.text.toString()
        config.lockPinCode = binding.etLockPin.text.toString()

        if (showToast) {
            Toast.makeText(this, "Настройки сохранены!", Toast.LENGTH_SHORT).show()
        }
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            GuardService.uiState.collectLatest { state ->
                val ver = try {
                    packageManager.getPackageInfo(packageName, 0).versionName ?: ""
                } catch (_: Exception) {
                    ""
                }
                binding.tvLastEvent.text = "[v$ver] ${state.lastEvent}"
                if (state.liveUrl.isNotBlank()) {
                    binding.tvLiveUrl.text = "📺 Live: ${state.liveUrl}"
                } else {
                    binding.tvLiveUrl.text = "📶 4G/5G: смотрите через /watch в Telegram (Live нужен Wi-Fi)"
                }

                when (state.mode) {
                    GuardMode.DISARMED -> {
                        binding.tvStatusTitle.text = getString(R.string.status_disarmed)
                        binding.tvStatusTitle.setTextColor(getColor(R.color.text_secondary))
                        binding.btnArmToggle.text = getString(R.string.btn_arm)
                        binding.btnArmToggle.backgroundTintList = getColorStateList(R.color.accent_green)
                    }

                    GuardMode.ARMING -> {
                        binding.tvStatusTitle.text = "ПОСТАНОВКА: ${state.countdownSec} сек..."
                        binding.tvStatusTitle.setTextColor(getColor(R.color.accent_orange))
                        binding.btnArmToggle.text = "ОТМЕНИТЬ"
                        binding.btnArmToggle.backgroundTintList = getColorStateList(R.color.accent_orange)
                    }

                    GuardMode.ARMED -> {
                        binding.tvStatusTitle.text = getString(R.string.status_armed)
                        binding.tvStatusTitle.setTextColor(getColor(R.color.accent_green_bright))
                        binding.btnArmToggle.text = getString(R.string.btn_disarm)
                        binding.btnArmToggle.backgroundTintList = getColorStateList(R.color.accent_red)
                    }

                    GuardMode.ALARM -> {
                        binding.tvStatusTitle.text = getString(R.string.status_alarm)
                        binding.tvStatusTitle.setTextColor(getColor(R.color.accent_red))
                        binding.btnArmToggle.text = "ОСТАНОВИТЬ ТРЕВОГУ"
                        binding.btnArmToggle.backgroundTintList = getColorStateList(R.color.accent_red)
                    }
                }
            }
        }
    }

    private fun requirePinIfSet(title: String, onUnlocked: () -> Unit) {
        val savedPin = config.lockPinCode
        if (savedPin.isBlank()) {
            onUnlocked()
            return
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "Введите PIN-код"
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("🔒 $title")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                if (input.text.toString().trim() == savedPin) {
                    isPinUnlockedThisSession = true
                    onUnlocked()
                } else {
                    Toast.makeText(this, "❌ Неверный PIN-код!", Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch {
                        if (config.isTelegramConfigured) {
                            TelegramBotClient({ config.telegramBotToken }, { config.telegramChatId })
                                .sendMessage("⚠️ ВНИМАНИЕ! Кто-то ввёл неверный PIN-код на телефоне в автодоме!")
                        }
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun enterStealthMode(enable: Boolean) {
        binding.stealthOverlay.visibility = if (enable) View.VISIBLE else View.GONE
        val lp = window.attributes
        lp.screenBrightness = if (enable) 0.01f else -1f
        window.attributes = lp
        // Pin app to screen (blocks Home, Recents, status bar & exit) when PIN is set!
        if (config.lockPinCode.isNotBlank()) {
            try {
                if (enable) startLockTask() else stopLockTask()
            } catch (_: Exception) {
            }
        }
    }

    private fun simpleSeek(onProgress: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onProgress(progress)
        }
        override fun onStartTrackingTouch(sb: SeekBar?) = Unit
        override fun onStopTrackingTouch(sb: SeekBar?) = Unit
    }
}
