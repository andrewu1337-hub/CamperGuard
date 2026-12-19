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
    private var liveVoiceTrack: AudioTrack? = null
    private var liveVoiceCleanupJob: Job? = null

    private val clackPcm by lazy { RealisticSoundSynth.generateMetallicClackPcm() }
    private val dogPcm by lazy { RealisticSoundSynth.generateDogBarkPcm() }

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
     * Triggers the deterrent sequence (NO cheesy TTS shouting!).
     * - [allowDelayedSiren]: TRUE only when triggered by CAMERA motion (not vibration/sound sensors).
     * - [sirenDelaySec]: waits 20 seconds after camera motion before blasting the Dutch Police Siren.
     */
    fun triggerAlarm(
        mode: String,
        customAudioUri: String = "",
        allowDelayedSiren: Boolean = true,
        sirenDelaySec: Int = 20
    ) {
        // Keep snoring playing continuously even on detection and while the siren blasts!
        stopAlarm()
        isPlayingAudio = true

        alarmJob = scope.launch(Dispatchers.IO) {
            try {
                forceMaxVolume()

                when (mode) {
                    "CUSTOM" -> {
                        if (customAudioUri.isNotBlank()) {
                            playCustomAudio(customAudioUri)
                            delay(8000)
                        }
                    }

                    "DOG_AND_VOICE" -> {
                        playPcmSync(dogPcm)
                        delay(1500)
                        playPcmSync(dogPcm)
                    }

                    else -> {
                        // Silent/clean flash + dual-camera recording for 20s, then Dutch Police Siren!
                        if (allowDelayedSiren) {
                            if (sirenDelaySec > 0) {
                                delay(sirenDelaySec * 1000L)
                            }
                            forceMaxVolume()
                            playDutchPoliceSiren(durationMs = 25_000L)
                        }
                    }
                }
            } finally {
                isPlayingAudio = false
            }
        }
    }

    /**
     * Plays live real-time 16 kHz mono 16-bit PCM voice chunks streamed from the owner's browser mic.
     */
    @Synchronized
    fun playLivePcmChunk(pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        try {
            forceMaxVolume()
            var track = liveVoiceTrack
            if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                val minBuf = AudioTrack.getMinBufferSize(
                    16000,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(8192)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(16000)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track.play()
                liveVoiceTrack = track
            }
            track.write(pcmBytes, 0, pcmBytes.size)
            liveVoiceCleanupJob?.cancel()
            liveVoiceCleanupJob = scope.launch(Dispatchers.IO) {
                delay(4000L)
                stopLiveVoiceTrack()
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun stopLiveVoiceTrack() {
        try {
            liveVoiceTrack?.stop()
            liveVoiceTrack?.release()
        } catch (_: Exception) {
        }
        liveVoiceTrack = null
    }

    /**
     * Plays a downloaded Telegram voice message (.ogg) at 100% volume through the campervan speaker.
     */
    fun playVoiceFile(file: java.io.File, onDone: () -> Unit = {}) {
        scope.launch(Dispatchers.IO) {
            isPlayingAudio = true
            try {
                forceMaxVolume()
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(file.absolutePath)
                    setVolume(1.0f, 1.0f)
                    prepare()
                }
                mp.setOnCompletionListener {
                    try { it.release() } catch (_: Exception) {}
                    try { file.delete() } catch (_: Exception) {}
                    isPlayingAudio = false
                    onDone()
                }
                mp.start()
            } catch (_: Exception) {
                isPlayingAudio = false
                try { file.delete() } catch (_: Exception) {}
                onDone()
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
        stopLiveVoiceTrack()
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
