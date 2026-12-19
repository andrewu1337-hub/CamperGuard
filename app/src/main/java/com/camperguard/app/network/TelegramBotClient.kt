package com.camperguard.app.network

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Lightweight Telegram Bot API client for:
 * - Instant alert messages, photo snapshots, and MP4 video uploads
 * - Remote command polling (/photo, /video, /watch, /live, /say, /yell, /snore, /flash, /arm, /disarm, /status)
 * - Auto-detecting the owner's Chat ID after they send /start to their bot
 */
class TelegramBotClient(
    private val tokenProvider: () -> String,
    private val chatIdProvider: () -> String
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .build()

    private var pollingJob: Job? = null
    private var lastUpdateId: Long = 0L

    private fun apiUrl(method: String): String =
        "https://api.telegram.org/bot${tokenProvider()}/$method"

    suspend fun sendMessage(text: String): Boolean = withContext(Dispatchers.IO) {
        val token = tokenProvider()
        val chatId = chatIdProvider()
        if (token.isBlank() || chatId.isBlank()) return@withContext false

        try {
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId)
                .addFormDataPart("text", text)
                .build()
            val req = Request.Builder().url(apiUrl("sendMessage")).post(body).build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            Log.w("TelegramBot", "sendMessage failed: ${e.message}")
            false
        }
    }

    suspend fun sendPhoto(jpegBytes: ByteArray, caption: String): Boolean = withContext(Dispatchers.IO) {
        val token = tokenProvider()
        val chatId = chatIdProvider()
        if (token.isBlank() || chatId.isBlank()) return@withContext false

        try {
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId)
                .addFormDataPart("caption", caption)
                .addFormDataPart(
                    "photo",
                    "alert.jpg",
                    jpegBytes.toRequestBody("image/jpeg".toMediaType())
                )
                .build()
            val req = Request.Builder().url(apiUrl("sendPhoto")).post(body).build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            Log.w("TelegramBot", "sendPhoto failed: ${e.message}")
            false
        }
    }

    suspend fun sendVideo(videoFile: File, caption: String): Boolean = withContext(Dispatchers.IO) {
        val token = tokenProvider()
        val chatId = chatIdProvider()
        if (token.isBlank() || chatId.isBlank() || !videoFile.exists()) return@withContext false

        try {
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId)
                .addFormDataPart("caption", caption)
                .addFormDataPart("supports_streaming", "true")
                .addFormDataPart(
                    "video",
                    videoFile.name,
                    videoFile.asRequestBody("video/mp4".toMediaType())
                )
                .build()
            val req = Request.Builder().url(apiUrl("sendVideo")).post(body).build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            Log.w("TelegramBot", "sendVideo failed: ${e.message}")
            false
        }
    }

    /**
     * Helper for setup UI: fetches the most recent chat_id that messaged the bot.
     */
    suspend fun detectLatestChatId(botToken: String): String? = withContext(Dispatchers.IO) {
        if (botToken.isBlank()) return@withContext null
        try {
            val req = Request.Builder()
                .url("https://api.telegram.org/bot$botToken/getUpdates?limit=10")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val json = JSONObject(resp.body?.string() ?: return@withContext null)
                val result = json.optJSONArray("result") ?: return@withContext null
                for (i in result.length() - 1 downTo 0) {
                    val update = result.getJSONObject(i)
                    val msg = update.optJSONObject("message") ?: continue
                    val chat = msg.optJSONObject("chat") ?: continue
                    val id = chat.optLong("id", 0L)
                    if (id != 0L) return@withContext id.toString()
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun startCommandPolling(
        scope: CoroutineScope,
        cacheDir: File,
        onCommand: suspend (command: String, args: String) -> Unit,
        onVoiceMessage: suspend (voiceFile: File) -> Unit
    ) {
        stopCommandPolling()
        pollingJob = scope.launch(Dispatchers.IO) {
            // Skip backlog on first start
            skipOldUpdates()
            while (isActive) {
                val token = tokenProvider()
                val ownerChatId = chatIdProvider()
                if (token.isBlank() || ownerChatId.isBlank()) {
                    delay(5000L)
                    continue
                }
                try {
                    val url = "${apiUrl("getUpdates")}?timeout=25&offset=${lastUpdateId + 1}"
                    val req = Request.Builder().url(url).get().build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val json = JSONObject(resp.body?.string() ?: "{}")
                            val updates = json.optJSONArray("result")
                            if (updates != null) {
                                for (i in 0 until updates.length()) {
                                    val upd = updates.getJSONObject(i)
                                    val uid = upd.optLong("update_id", 0L)
                                    if (uid > lastUpdateId) lastUpdateId = uid
                                    val msg = upd.optJSONObject("message") ?: continue
                                    val chatId = msg.optJSONObject("chat")?.optLong("id")?.toString()
                                    // Security: only accept commands from the owner's chat_id!
                                    if (chatId != ownerChatId) continue
                                    val text = msg.optString("text", "").trim()
                                    if (text.startsWith("/")) {
                                        val parts = text.split(" ", limit = 2)
                                        val cmd = parts[0].lowercase().substringBefore("@")
                                        val args = parts.getOrNull(1)?.trim() ?: ""
                                        onCommand(cmd, args)
                                    } else if (msg.has("voice") || msg.has("audio")) {
                                        val fileId = msg.optJSONObject("voice")?.optString("file_id")
                                            ?: msg.optJSONObject("audio")?.optString("file_id")
                                            ?: ""
                                        if (fileId.isNotBlank()) {
                                            val downloaded = downloadTelegramFile(fileId, cacheDir)
                                            if (downloaded != null) {
                                                onVoiceMessage(downloaded)
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            delay(4000L)
                        }
                    }
                } catch (_: Exception) {
                    delay(4000L)
                }
            }
        }
    }

    private fun downloadTelegramFile(fileId: String, cacheDir: File): File? {
        val token = tokenProvider()
        if (token.isBlank()) return null
        return try {
            val infoReq = Request.Builder().url("${apiUrl("getFile")}?file_id=$fileId").get().build()
            val filePath = client.newCall(infoReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val json = JSONObject(resp.body?.string() ?: return null)
                json.optJSONObject("result")?.optString("file_path")
            } ?: return null

            val dlUrl = "https://api.telegram.org/file/bot$token/$filePath"
            val dlReq = Request.Builder().url(dlUrl).get().build()
            client.newCall(dlReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                val out = File(cacheDir, "tg_voice_${System.currentTimeMillis()}.ogg")
                out.writeBytes(bytes)
                out
            }
        } catch (e: Exception) {
            Log.w("TelegramBot", "downloadTelegramFile failed: ${e.message}")
            null
        }
    }

    private fun skipOldUpdates() {
        val token = tokenProvider()
        if (token.isBlank()) return
        try {
            val req = Request.Builder().url("${apiUrl("getUpdates")}?offset=-1").get().build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val json = JSONObject(resp.body?.string() ?: "{}")
                    val updates = json.optJSONArray("result")
                    if (updates != null && updates.length() > 0) {
                        lastUpdateId = updates.getJSONObject(updates.length() - 1).optLong("update_id", 0L)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    fun stopCommandPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }
}
