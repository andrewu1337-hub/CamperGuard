package com.camperguard.app.config

import android.content.Context
import android.content.SharedPreferences

/**
 * Persistent configuration for CamperGuard.
 */
class GuardConfig(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("camper_guard_prefs", Context.MODE_PRIVATE)

    var telegramBotToken: String
        get() = prefs.getString("tg_token", "") ?: ""
        set(value) = prefs.edit().putString("tg_token", value.trim()).apply()

    var telegramChatId: String
        get() = prefs.getString("tg_chat_id", "") ?: ""
        set(value) = prefs.edit().putString("tg_chat_id", value.trim()).apply()

    var ownerPhoneNumber: String
        get() = prefs.getString("owner_phone", "") ?: ""
        set(value) = prefs.edit().putString("owner_phone", value.trim()).apply()

    var autoAnswerEnabled: Boolean
        get() = prefs.getBoolean("auto_answer", false)
        set(value) = prefs.edit().putBoolean("auto_answer", value).apply()

    // Detection toggles
    var motionDetectionEnabled: Boolean
        get() = prefs.getBoolean("motion_enabled", true)
        set(value) = prefs.edit().putBoolean("motion_enabled", value).apply()

    var vibrationDetectionEnabled: Boolean
        get() = prefs.getBoolean("vibration_enabled", false)
        set(value) = prefs.edit().putBoolean("vibration_enabled", value).apply()

    var soundDetectionEnabled: Boolean
        get() = prefs.getBoolean("sound_enabled", false)
        set(value) = prefs.edit().putBoolean("sound_enabled", value).apply()

    // Sensitivity 1..100 (default high for low-light RV)
    var motionSensitivity: Int
        get() = prefs.getInt("motion_sensitivity", 75)
        set(value) = prefs.edit().putInt("motion_sensitivity", value.coerceIn(1, 100)).apply()

    var vibrationSensitivity: Int
        get() = prefs.getInt("vibration_sensitivity", 70)
        set(value) = prefs.edit().putInt("vibration_sensitivity", value.coerceIn(1, 100)).apply()

    var soundSensitivity: Int
        get() = prefs.getInt("sound_sensitivity", 65)
        set(value) = prefs.edit().putInt("sound_sensitivity", value.coerceIn(1, 100)).apply()

    // Deterrent & presence features
    var snoringEnabled: Boolean
        get() = prefs.getBoolean("snoring_enabled", true)
        set(value) = prefs.edit().putBoolean("snoring_enabled", value).apply()

    var snoringVolumePercent: Int
        get() = prefs.getInt("snoring_volume", 45)
        set(value) = prefs.edit().putInt("snoring_volume", value.coerceIn(10, 100)).apply()

    var flashOnTrigger: Boolean
        get() = prefs.getBoolean("flash_on_trigger", true)
        set(value) = prefs.edit().putBoolean("flash_on_trigger", value).apply()

    var flashStrobeMode: Boolean
        get() = prefs.getBoolean("flash_strobe", false)
        set(value) = prefs.edit().putBoolean("flash_strobe", value).apply()

    // Sound mode: "COMBO", "VOICE_ONLY", "DOG_AND_VOICE", "SIREN_AND_VOICE", "CUSTOM"
    var alarmSoundMode: String
        get() = prefs.getString("alarm_sound_mode", "COMBO") ?: "COMBO"
        set(value) = prefs.edit().putString("alarm_sound_mode", value).apply()

    var customAudioUri: String
        get() = prefs.getString("custom_audio_uri", "") ?: ""
        set(value) = prefs.edit().putString("custom_audio_uri", value).apply()

    // Video recording duration in seconds
    var videoDurationSeconds: Int
        get() = prefs.getInt("video_duration_sec", 10)
        set(value) = prefs.edit().putInt("video_duration_sec", value.coerceIn(5, 30)).apply()

    // Arming delay in seconds
    var armDelaySeconds: Int
        get() = prefs.getInt("arm_delay_sec", 15)
        set(value) = prefs.edit().putInt("arm_delay_sec", value.coerceIn(0, 60)).apply()

    // Live MJPEG server port
    var liveStreamPort: Int
        get() = prefs.getInt("live_port", 8080)
        set(value) = prefs.edit().putInt("live_port", value).apply()

    var liveStreamEnabled: Boolean
        get() = prefs.getBoolean("live_enabled", true)
        set(value) = prefs.edit().putBoolean("live_enabled", value).apply()

    // Camera guard mode: "PATROL" (both alternating), "BACK", "FRONT"
    var cameraGuardMode: String
        get() = prefs.getString("camera_guard_mode", "PATROL") ?: "PATROL"
        set(value) = prefs.edit().putString("camera_guard_mode", value).apply()

    // Daytime Eco Mode (10:00 - 22:00): saves ~40-50% power during the day
    var ecoModeEnabled: Boolean
        get() = prefs.getBoolean("eco_mode_enabled", true)
        set(value) = prefs.edit().putBoolean("eco_mode_enabled", value).apply()

    // Optional PIN code to protect Disarm & exiting Stealth Blackout screen from intruders
    var lockPinCode: String
        get() = prefs.getString("lock_pin_code", "") ?: ""
        set(value) = prefs.edit().putString("lock_pin_code", value.trim()).apply()

    // Anti-sleep / watchdog persistence (auto-resume after reboot or OS kill)
    var wasArmedPersisted: Boolean
        get() = prefs.getBoolean("was_armed_persisted", false)
        set(value) = prefs.edit().putBoolean("was_armed_persisted", value).apply()

    val isTelegramConfigured: Boolean
        get() = telegramBotToken.isNotBlank() && telegramChatId.isNotBlank()
}
