package com.camperguard.app.util

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/**
 * Helper tailored for realme UI / ColorOS (e.g., realme 16 5G) to prevent
 * aggressive background app killing, Doze mode, and network sleeping.
 */
object RealmeAntiSleepHelper {

    fun isBatteryOptimizationIgnored(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOptimization(context: Context) {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            openAppDetails(context)
        }
    }

    /**
     * Tries known ColorOS / realme UI Auto-Launch & Background Freeze settings screens,
     * falling back cleanly to the app's system settings page.
     */
    fun openRealmeAutoStartSettings(context: Context) {
        val realmeIntents = listOf(
            // ColorOS / realme UI 4/5/6 Auto-launch manager
            Intent().setComponent(
                ComponentName(
                    "com.oplus.battery",
                    "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"
                )
            ),
            Intent().setComponent(
                ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.startupapp.StartupAppListActivity"
                )
            ),
            Intent().setComponent(
                ComponentName(
                    "com.oplus.safecenter",
                    "com.oplus.safecenter.startupapp.StartupAppListActivity"
                )
            ),
            Intent().setComponent(
                ComponentName(
                    "com.coloros.oppoguardelf",
                    "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"
                )
            )
        )

        for (intent in realmeIntents) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (context.packageManager.resolveActivity(intent, 0) != null) {
                    context.startActivity(intent)
                    return
                }
            } catch (_: Exception) {
            }
        }
        openAppDetails(context)
    }

    fun openAppDetails(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun getRealmeChecklistText(): String = """
        Чтобы realme 16 5G НИКОГДА не усыплял охрану:

        1️⃣ Нажмите кнопку «Отключить сон Android» (разрешите работу без ограничений батареи).

        2️⃣ Настройки → Приложения → Управление приложениями → «Страж Автодома» → Использование батареи:
           • Включите «Разрешить фоновую работу»
           • Включите «Разрешить автозапуск»

        3️⃣ Откройте список недавних приложений (свайп вверх с удержанием) → нажмите «⋮» над окном «Страж Автодома» → выберите «Заблокировать» (появится замочек 🔒).

        4️⃣ Нажмите «Чёрный экран» в приложении!
           На AMOLED-экране realme 16 5G чисто чёрные пиксели почти не тратят заряд, зато телефон гарантированно не заблокируется и не уйдёт в глубокий сон (Doze).
    """.trimIndent()
}
