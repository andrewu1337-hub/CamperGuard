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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.random.Random

/**
 * Manages:
 * 1. Realistic continuous snoring presence simulator (when armed and quiet)
 * 2. Multi-stage loud deterrent sequence on intrusion (metallic clack, guard dog, siren, Russian TTS yelling, or custom MP3/WAV)
 * 3. Remote TTS shouting via Telegram (/say <text>)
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

    private var snoreJob: Job? = null
    private var alarmJob: Job? = null
    private var snoreTrack: AudioTrack? = null
    private var sfxTrack: AudioTrack? = null
    private var customPlayer: MediaPlayer? = null

    // Pre-synthesized PCM buffers (lazy initialized in background)
    private val snorePcm by lazy { RealisticSoundSynth.generateSnoreLoopPcm() }
    private val clackPcm by lazy { RealisticSoundSynth.generateMetallicClackPcm() }
    private val dogPcm by lazy { RealisticSoundSynth.generateDogBarkPcm() }
    private val sirenPcm by lazy { RealisticSoundSynth.generateAlarmSirenPcm() }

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
            tts?.setPitch(0.76f) // Deep assertive male voice
            tts?.setSpeechRate(1.06f)
        }
    }

    /**
     * Starts the natural snoring presence loop at a realistic indoor volume.
     */
    fun startSnoring(volumePercent: Int) {
        if (isSnoringActive) return
        isSnoringActive = true
        snoreJob?.cancel()
        snoreJob = scope.launch(Dispatchers.IO) {
            setMediaVolumePercent(volumePercent)
            val pcm = snorePcm
            val track = createTrack(pcm.size * 2, AudioTrack.MODE_STATIC, AudioAttributes.USAGE_MEDIA)
            snoreTrack = track
            track.write(pcm, 0, pcm.size)
            track.setLoopPoints(0, pcm.size, -1)
            track.play()
        }
    }

    fun stopSnoring() {
        isSnoringActive = false
        snoreJob?.cancel()
        snoreJob = null
        try {
            snoreTrack?.stop()
            snoreTrack?.release()
        } catch (_: Exception) {
        }
        snoreTrack = null
    }

    /**
     * Triggers the full loud deterrent sequence!
     * Stops snoring immediately, forces 100% volume, plays realistic SFX + shouts via TTS.
     */
    fun triggerAlarm(mode: String, customAudioUri: String = "") {
        stopSnoring()
        stopAlarm()
        isPlayingAudio = true

        alarmJob = scope.launch(Dispatchers.IO) {
            try {
                forceMaxVolume()

                when (mode) {
                    "CUSTOM" -> {
                        if (customAudioUri.isNotBlank()) {
                            playCustomAudio(customAudioUri)
                            delay(5000)
                        } else {
                            playPcmSync(clackPcm)
                            speakAngryPhrase()
                        }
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

                    "SIREN_AND_VOICE" -> {
                        playPcmSync(sirenPcm)
                        speakAngryPhrase()
                        delay(4000)
                        playPcmSync(sirenPcm)
                    }

                    else -> { // "COMBO" — maximum realism & deterrence
                        // 1. Sharp metallic clack (waking up / grabbing gear)
                        playPcmSync(clackPcm)
                        delay(100)
                        // 2. Angry voice shouting
                        speakAngryPhrase()
                        delay(3800)
                        // 3. Guard dog barking
                        playPcmSync(dogPcm)
                        delay(200)
                        // 4. Second warning phrase
                        speakAngryPhrase()
                        delay(3800)
                        // 5. Piercing alarm horn
                        playPcmSync(sirenPcm)
                    }
                }
            } finally {
                isPlayingAudio = false
            }
        }
    }

    /**
     * Speaks a custom phrase immediately at 100% volume (e.g., from Telegram /say command).
     */
    fun speakCustomPhrase(text: String) {
        val wasSnoring = isSnoringActive
        if (wasSnoring) stopSnoring()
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
            customPlayer?.stop()
            customPlayer?.release()
        } catch (_: Exception) {
        }
        customPlayer = null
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
        val track = createTrack(pcm.size * 2, AudioTrack.MODE_STATIC, AudioAttributes.USAGE_ALARM)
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
            customPlayer = mp
        } catch (_: Exception) {
            speakAngryPhrase()
        }
    }

    private fun createTrack(bufferBytes: Int, mode: Int, usage: Int): AudioTrack {
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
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
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(mode)
            .build()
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
