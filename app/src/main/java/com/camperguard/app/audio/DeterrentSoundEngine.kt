package com.camperguard.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import com.camperguard.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.random.Random

/**
 * Manages:
 * 1. Real human snoring audio loop (R.raw.real_snore or user's custom MP3/OGG)
 * 2. Authentic Netherlands Police two-tone siren (R.raw.dutch_police_siren)
 * 3. Multi-stage loud deterrent sequence (Dutch police siren, metallic clack, guard dog, Russian TTS yelling, or custom MP3)
 */
class DeterrentSoundEngine(
    private val context: Context,
    private val scope: CoroutineScope
) : TextToSpeech.OnInitListener {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady = false

    @Volatile
    var isPlayingAudio: Boolean = false
        private set

    @Volatile
    var isSnoringActive: Boolean = false
        private set

    private var snorePlayer: MediaPlayer? = null
    private var alarmPlayer: MediaPlayer? = null
    private var alarmJob: Job? = null
    private var sfxTrack: AudioTrack? = null

    private val clackPcm by lazy { RealisticSoundSynth.generateMetallicClackPcm() }
    private val dogPcm by lazy { RealisticSoundSynth.generateDogBarkPcm() }

    private val angryPhrases = listOf(
        "Эй! Кто здесь?! Пошёл вон отсюда!",
        "Стой! Ты куда лезешь?! Выходи быстро, я вызываю полицию!",
        "Эй, мужик! Я не сплю! Убирайся сейчас же!",
        "Внимание! Камера сняла твоё лицо! Видео уже отправлено владельцу!",
        "Кто там?! Не подходи! Полиция уже едет!"
    )

    init {
        tts = TextToSpeech(context, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val ru = Locale("ru", "RU")
            val res = tts?.setLanguage(ru)
            if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
                ttsReady = true
            } else {
                tts?.setLanguage(Locale.getDefault())
                ttsReady = true
            }
            tts?.setPitch(0.76f)
            tts?.setSpeechRate(1.06f)
        }
    }

    /**
     * Starts real human snoring loop (R.raw.real_snore) via MediaPlayer.
     */
    fun startSnoring(volumePercent: Int, customSnoreUri: String = "") {
        if (isSnoringActive) return
        isSnoringActive = true
        stopSnoringInternal()
        isSnoringActive = true

        scope.launch(Dispatchers.Main) {
            try {
                setMediaVolumePercent(volumePercent)
                val mp = if (customSnoreUri.isNotBlank()) {
                    MediaPlayer().apply {
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        setDataSource(context, Uri.parse(customSnoreUri))
                        isLooping = true
                        prepare()
                    }
                } else {
                    MediaPlayer.create(context, R.raw.real_snore)?.apply {
                        isLooping = true
                    }
                }
                snorePlayer = mp
                mp?.start()
            } catch (_: Exception) {
                isSnoringActive = false
            }
        }
    }

    fun stopSnoring() {
        isSnoringActive = false
        stopSnoringInternal()
    }

    private fun stopSnoringInternal() {
        try {
            snorePlayer?.stop()
            snorePlayer?.release()
        } catch (_: Exception) {
        }
        snorePlayer = null
    }

    /**
     * Triggers the deterrent sequence.
     * - [allowDelayedSiren]: TRUE only when triggered by CAMERA motion (not vibration/sound sensors!).
     * - [sirenDelaySec]: waits 20 seconds after camera motion before blasting the Dutch Police Siren.
     */
    fun triggerAlarm(
        mode: String,
        customAudioUri: String = "",
        allowDelayedSiren: Boolean = true,
        sirenDelaySec: Int = 20
    ) {
        stopSnoring()
        stopAlarm()
        isPlayingAudio = true

        alarmJob = scope.launch(Dispatchers.IO) {
            try {
                forceMaxVolume()

                // Phase 1 (0..20s): immediate deterrent (voice / clack / dog / custom) WITHOUT siren yet
                when (mode) {
                    "CUSTOM" -> {
                        if (customAudioUri.isNotBlank()) {
                            playCustomAudio(customAudioUri)
                            delay(6000)
                        } else {
                            playPcmSync(clackPcm)
                            speakAngryPhrase()
                        }
                    }

                    "DUTCH_SIREN_ONLY" -> {
                        // Immediate warning voice while 20s countdown ticks before siren
                        speakAngryPhrase()
                    }

                    "VOICE_ONLY" -> {
                        playPcmSync(clackPcm)
                        delay(150)
                        speakAngryPhrase()
                        delay(4200)
                        speakAngryPhrase()
                    }

                    "DOG_AND_VOICE" -> {
                        playPcmSync(dogPcm)
                        delay(150)
                        speakAngryPhrase()
                        delay(4000)
                        playPcmSync(dogPcm)
                    }

                    else -> { // "COMBO" & "SIREN_AND_VOICE"
                        playPcmSync(clackPcm)
                        delay(120)
                        speakAngryPhrase()
                        delay(4200)
                        speakAngryPhrase()
                    }
                }

                // Phase 2: Dutch Police Siren triggers ONLY on camera motion, strictly after 20 seconds!
                val wantsSiren = allowDelayedSiren && (
                    mode == "COMBO" || mode == "DUTCH_SIREN_ONLY" || mode == "SIREN_AND_VOICE"
                    )
                if (wantsSiren) {
                    val alreadyElapsedSec = when (mode) {
                        "DUTCH_SIREN_ONLY" -> 0
                        else -> 5
                    }
                    val remainingMs = ((sirenDelaySec - alreadyElapsedSec).coerceAtLeast(0)) * 1000L
                    if (remainingMs > 0) {
                        delay(remainingMs)
                    }
                    forceMaxVolume()
                    playDutchPoliceSiren(durationMs = 20_000L)
                }
            } finally {
                isPlayingAudio = false
            }
        }
    }

    fun speakCustomPhrase(text: String) {
        if (isSnoringActive) stopSnoring()
        scope.launch(Dispatchers.IO) {
            isPlayingAudio = true
            try {
                forceMaxVolume()
                speakText(text)
                delay(4500)
            } finally {
                isPlayingAudio = false
            }
        }
    }

    fun stopAlarm() {
        alarmJob?.cancel()
        alarmJob = null
        try {
            sfxTrack?.stop()
            sfxTrack?.release()
        } catch (_: Exception) {
        }
        sfxTrack = null
        try {
            alarmPlayer?.stop()
            alarmPlayer?.release()
        } catch (_: Exception) {
        }
        alarmPlayer = null
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        isPlayingAudio = false
    }

    fun release() {
        stopSnoring()
        stopAlarm()
        tts?.shutdown()
        tts = null
    }

    private suspend fun playDutchPoliceSiren(durationMs: Long) {
        try {
            val mp = MediaPlayer.create(context, R.raw.dutch_police_siren) ?: return
            mp.isLooping = true
            mp.setVolume(1.0f, 1.0f)
            alarmPlayer = mp
            mp.start()
            delay(durationMs)
            try {
                mp.stop()
                mp.release()
            } catch (_: Exception) {
            }
            if (alarmPlayer === mp) alarmPlayer = null
        } catch (_: Exception) {
        }
    }

    private fun speakAngryPhrase() {
        val phrase = angryPhrases[Random.nextInt(angryPhrases.size)]
        speakText(phrase)
    }

    private fun speakText(text: String) {
        if (!ttsReady) return
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_ALARM)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "guard_tts_${System.currentTimeMillis()}")
    }

    private suspend fun playPcmSync(pcm: ShortArray) {
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RealisticSoundSynth.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(pcm.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        sfxTrack = track
        track.write(pcm, 0, pcm.size)
        track.play()
        val durationMs = (pcm.size * 1000L) / RealisticSoundSynth.SAMPLE_RATE
        delay(durationMs + 80L)
        try {
            track.stop()
            track.release()
        } catch (_: Exception) {
        }
        if (sfxTrack === track) sfxTrack = null
    }

    private fun playCustomAudio(uriString: String) {
        try {
            val uri = Uri.parse(uriString)
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(context, uri)
                prepare()
                start()
            }
            alarmPlayer = mp
        } catch (_: Exception) {
            speakAngryPhrase()
        }
    }

    private fun forceMaxVolume() {
        try {
            val maxAlarm = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, maxAlarm, 0)
            val maxMusic = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxMusic, 0)
        } catch (_: Exception) {
        }
    }

    private fun setMediaVolumePercent(percent: Int) {
        try {
            val maxMusic = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val target = ((maxMusic * percent) / 100).coerceIn(1, maxMusic)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        } catch (_: Exception) {
        }
    }
}
