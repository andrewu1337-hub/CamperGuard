package com.camperguard.app.call

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.camperguard.app.config.GuardConfig

/**
 * Automatically answers incoming GSM calls ONLY from the whitelisted owner's phone number
 * and enables speakerphone so the owner can listen in and yell live into the campervan.
 */
class AutoAnswerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val config = GuardConfig(context)
        if (!config.autoAnswerEnabled) return

        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        if (state != TelephonyManager.EXTRA_STATE_RINGING) return

        val incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER) ?: return
        val ownerDigits = digitsOnly(config.ownerPhoneNumber)
        val incomingDigits = digitsOnly(incomingNumber)

        if (ownerDigits.length < 7 || incomingDigits.length < 7) return
        val ownerSuffix = ownerDigits.takeLast(9)
        val incomingSuffix = incomingDigits.takeLast(9)
        if (ownerSuffix != incomingSuffix) return

        val hasAnswerPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ANSWER_PHONE_CALLS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasAnswerPerm) return

        try {
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            @Suppress("DEPRECATION")
            tm.acceptRingingCall()
            Log.i("AutoAnswer", "Auto-answered owner call!")

            // Enable speakerphone shortly after call connects
            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    am.mode = AudioManager.MODE_IN_CALL
                    am.isSpeakerphoneOn = true
                    val maxVoice = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                    am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, maxVoice, 0)
                } catch (_: Exception) {
                }
            }, 1500L)
        } catch (e: Exception) {
            Log.e("AutoAnswer", "Failed to auto-answer", e)
        }
    }

    private fun digitsOnly(s: String): String = s.filter { it.isDigit() }
}
