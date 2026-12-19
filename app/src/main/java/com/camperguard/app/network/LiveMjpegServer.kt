package com.camperguard.app.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.camperguard.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

/**
 * Built-in HTTP Live Stream & Remote Control server:
 * - / : Mobile-friendly Live Dashboard with both MJPEG & Snapshot auto-refresh fallback
 * - /stream : Multipart MJPEG live stream
 * - /snapshot.jpg : Instant single JPEG frame (100% compatible with all mobile browsers)
 * - /api/camera?front=1|0 : Switch between Back and Front cameras live!
 * - /api/flash?on=1|0, /api/yell, /api/snore?on=1|0, /api/say?text=...
 */
class LiveMjpegServer(
    private val context: Context,
    private val port: Int,
    private val scope: CoroutineScope,
    private val frameProvider: () -> ByteArray?,
    private val onStreamClientsChanged: (activeClients: Int) -> Unit,
    private val onFlashToggle: (Boolean) -> Unit,
    private val onYell: () -> Unit,
    private val onStopAlarm: () -> Unit,
    private val onSnoreToggle: (Boolean) -> Unit,
    private val onSay: (String) -> Unit,
    private val onSwitchCamera: (useFront: Boolean) -> Unit,
    private val onPlayVoiceFile: (File) -> Unit,
    private val onLivePcmChunk: (ByteArray) -> Unit
) {
    val httpsPort: Int = 8443
    private var serverSocket: ServerSocket? = null
    private var httpsServerSocket: SSLServerSocket? = null
    private var acceptJob: Job? = null
    private var httpsAcceptJob: Job? = null
    private var keepAliveResetJob: Job? = null
    private val activeStreamClients = AtomicInteger(0)

    private fun markSnapshotActivity() {
        onStreamClientsChanged(activeStreamClients.get() + 1)
        keepAliveResetJob?.cancel()
        keepAliveResetJob = scope.launch {
            delay(5000L)
            onStreamClientsChanged(activeStreamClients.get())
        }
    }

    fun start() {
        stop()
        // 1. Plain HTTP server (port 8080)
        acceptJob = scope.launch(Dispatchers.IO) {
            try {
                val ss = ServerSocket(port)
                ss.reuseAddress = true
                serverSocket = ss
                while (isActive && !ss.isClosed) {
                    val client = ss.accept()
                    launch(Dispatchers.IO) { handleClient(client) }
                }
            } catch (e: Exception) {
                Log.w("LiveMjpegServer", "HTTP server stopped: ${e.message}")
            }
        }

        // 2. HTTPS server (port 8443) — enables live browser microphone (getUserMedia) on Chrome/Safari!
        httpsAcceptJob = scope.launch(Dispatchers.IO) {
            try {
                val ks = KeyStore.getInstance("PKCS12")
                context.resources.openRawResource(R.raw.live_tls).use { input ->
                    ks.load(input, "camperguard".toCharArray())
                }
                val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                kmf.init(ks, "camperguard".toCharArray())
                val sslCtx = SSLContext.getInstance("TLS")
                sslCtx.init(kmf.keyManagers, null, null)
                val ss = sslCtx.serverSocketFactory.createServerSocket(httpsPort) as SSLServerSocket
                ss.reuseAddress = true
                httpsServerSocket = ss
                while (isActive && !ss.isClosed) {
                    val client = ss.accept()
                    launch(Dispatchers.IO) { handleClient(client) }
                }
            } catch (e: Exception) {
                Log.w("LiveMjpegServer", "HTTPS server stopped: ${e.message}")
            }
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        httpsAcceptJob?.cancel()
        httpsAcceptJob = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        try {
            httpsServerSocket?.close()
        } catch (_: Exception) {
        }
        httpsServerSocket = null
    }

    /**
     * Returns reachable Wi-Fi / Hotspot / Tailscale IPv4 address.
     * Explicitly ignores 4G/5G carrier CLAT interfaces (192.0.0.x, rmnet, ccmni) which are unreachable.
     */
    fun getLocalIpAddress(): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .filter {
                    val n = it.name.lowercase()
                    !n.contains("rmnet") && !n.contains("ccmni") && !n.startsWith("v4-") && !n.startsWith("dummy")
                }

            fun validIpv4(iface: NetworkInterface): String? =
                iface.inetAddresses.toList()
                    .firstOrNull { addr ->
                        !addr.isLoopbackAddress && addr is Inet4Address &&
                            !(addr.hostAddress ?: "").startsWith("192.0.0.") &&
                            !(addr.hostAddress ?: "").startsWith("169.254.")
                    }?.hostAddress

            val preferred = ifaces.firstOrNull {
                val n = it.name.lowercase()
                n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("tun") || n.startsWith("tailscale")
            }
            if (preferred != null) {
                val ip = validIpv4(preferred)
                if (ip != null) return ip
            }

            ifaces.firstNotNullOfOrNull { validIpv4(it) }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 15000
                val input = s.getInputStream()
                val headerText = readHttpHeaders(input) ?: return
                val headerLines = headerText.split("\r\n")
                val requestLine = headerLines.firstOrNull() ?: return
                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0) ?: "GET"
                val path = parts.getOrNull(1) ?: "/"
                val contentLength = headerLines
                    .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                    ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0

                val out = s.getOutputStream()

                when {
                    path.startsWith("/stream") -> serveMjpegStream(out)
                    path.startsWith("/audio") -> serveLiveAudioStream(out)
                    path.startsWith("/snapshot.jpg") -> serveSnapshot(out)
                    method.equals("POST", ignoreCase = true) && path.startsWith("/api/pcm") -> {
                        if (contentLength in 2..262_144) {
                            val pcmBytes = readExactBytes(input, contentLength)
                            onLivePcmChunk(pcmBytes)
                            sendText(out, "OK")
                        } else {
                            sendText(out, "EMPTY")
                        }
                    }
                    method.equals("POST", ignoreCase = true) && path.startsWith("/api/talk") -> {
                        if (contentLength in 100..5_000_000) {
                            val audioBytes = readExactBytes(input, contentLength)
                            val ext = when {
                                path.contains("ext=m4a") -> "m4a"
                                path.contains("ext=ogg") -> "ogg"
                                path.contains("ext=mp3") -> "mp3"
                                path.contains("ext=wav") -> "wav"
                                else -> "webm"
                            }
                            val voiceFile = File(context.cacheDir, "web_talk_${System.currentTimeMillis()}.$ext")
                            voiceFile.writeBytes(audioBytes)
                            onPlayVoiceFile(voiceFile)
                            sendText(out, "OK")
                        } else {
                            sendText(out, "EMPTY")
                        }
                    }
                    path.startsWith("/api/flash") -> {
                        onFlashToggle(path.contains("on=1"))
                        sendText(out, "OK")
                    }
                    path.startsWith("/api/camera") -> {
                        onSwitchCamera(path.contains("front=1"))
                        sendText(out, "OK")
                    }
                    path.startsWith("/api/yell") -> {
                        onYell()
                        sendText(out, "OK")
                    }
                    path.startsWith("/api/stop_alarm") -> {
                        onStopAlarm()
                        sendText(out, "OK")
                    }
                    path.startsWith("/api/snore") -> {
                        onSnoreToggle(path.contains("on=1"))
                        sendText(out, "OK")
                    }
                    path.startsWith("/api/say") -> {
                        val raw = path.substringAfter("text=", "")
                        val decoded = URLDecoder.decode(raw, "UTF-8").trim()
                        if (decoded.isNotEmpty()) onSay(decoded)
                        sendText(out, "OK")
                    }
                    else -> sendHtmlDashboard(out)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun readHttpHeaders(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var matched = 0
        val marker = byteArrayOf(13, 10, 13, 10) // \r\n\r\n
        while (buf.size() < 16384) {
            val b = input.read()
            if (b == -1) return if (buf.size() > 0) buf.toString("UTF-8") else null
            buf.write(b)
            if (b.toByte() == marker[matched]) {
                matched++
                if (matched == 4) break
            } else {
                matched = if (b.toByte() == marker[0]) 1 else 0
            }
        }
        return buf.toString("UTF-8")
    }

    private fun readExactBytes(input: InputStream, length: Int): ByteArray {
        val data = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(data, offset, length - offset)
            if (read <= 0) break
            offset += read
        }
        return if (offset == length) data else data.copyOf(offset)
    }

    private suspend fun serveSnapshot(out: OutputStream) {
        markSnapshotActivity()
        var jpeg = frameProvider()
        var tries = 0
        while (jpeg == null && tries < 10) {
            delay(80L)
            jpeg = frameProvider()
            tries++
        }
        if (jpeg == null) {
            val resp = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            out.write(resp.toByteArray())
            out.flush()
            return
        }
        val header = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${jpeg.size}\r\n" +
                "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray()
        out.write(header)
        out.write(jpeg)
        out.flush()
    }

    private suspend fun serveMjpegStream(out: OutputStream) {
        val count = activeStreamClients.incrementAndGet()
        onStreamClientsChanged(count)
        try {
            val header = (
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                    "Cache-Control: no-cache\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray()
            out.write(header)
            out.flush()

            while (scope.isActive) {
                val jpeg = frameProvider()
                if (jpeg != null) {
                    val partHeader = (
                        "--frame\r\n" +
                            "Content-Type: image/jpeg\r\n" +
                            "Content-Length: ${jpeg.size}\r\n\r\n"
                        ).toByteArray()
                    out.write(partHeader)
                    out.write(jpeg)
                    out.write("\r\n".toByteArray())
                    out.flush()
                }
                delay(70L)
            }
        } catch (_: Exception) {
        } finally {
            val left = activeStreamClients.decrementAndGet().coerceAtLeast(0)
            onStreamClientsChanged(left)
        }
    }

    /**
     * Streams live 16kHz 16-bit mono PCM microphone audio as an infinite WAV stream
     * so the owner can listen to the campervan interior live in Chrome/Safari/Firefox.
     */
    private fun serveLiveAudioStream(out: OutputStream) {
        val hasPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            sendText(out, "RECORD_AUDIO permission missing")
            return
        }

        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (_: SecurityException) {
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return
        }

        try {
            val httpHeader = (
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: audio/wav\r\n" +
                    "Cache-Control: no-cache\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray()
            out.write(httpHeader)
            out.write(buildStreamingWavHeader(sampleRate, channels = 1, bitsPerSample = 16))
            out.flush()

            val buf = ByteArray(minBuf)
            recorder.startRecording()
            while (scope.isActive) {
                val read = recorder.read(buf, 0, buf.size)
                if (read > 0) {
                    out.write(buf, 0, read)
                    out.flush()
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                recorder.stop()
                recorder.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun buildStreamingWavHeader(sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = 0x7FFFF000
        val chunkSize = dataSize + 36
        val h = ByteArray(44)
        fun putStr(offset: Int, s: String) { for (i in s.indices) h[offset + i] = s[i].code.toByte() }
        fun putIntLE(offset: Int, v: Int) {
            h[offset] = (v and 0xFF).toByte()
            h[offset + 1] = ((v ushr 8) and 0xFF).toByte()
            h[offset + 2] = ((v ushr 16) and 0xFF).toByte()
            h[offset + 3] = ((v ushr 24) and 0xFF).toByte()
        }
        fun putShortLE(offset: Int, v: Int) {
            h[offset] = (v and 0xFF).toByte()
            h[offset + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        putStr(0, "RIFF"); putIntLE(4, chunkSize); putStr(8, "WAVE")
        putStr(12, "fmt "); putIntLE(16, 16); putShortLE(20, 1)
        putShortLE(22, channels); putIntLE(24, sampleRate); putIntLE(28, byteRate)
        putShortLE(32, blockAlign); putShortLE(34, bitsPerSample)
        putStr(36, "data"); putIntLE(40, dataSize)
        return h
    }

    private fun sendText(out: OutputStream, body: String) {
        val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        out.write(resp.toByteArray())
        out.flush()
    }

    private fun sendHtmlDashboard(out: OutputStream) {
        val ver = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0"
        } catch (_: Exception) {
            "1.0"
        }
        val html = """
            <!DOCTYPE html>
            <html lang="ru">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1" />
              <title>Страж Автодома v$ver — Live</title>
              <style>
                body { background:#0d1117; color:#f0f6fc; font-family:sans-serif; margin:0; padding:14px; text-align:center; }
                img { width:100%; max-width:560px; min-height:240px; border-radius:12px; border:2px solid #30363d; background:#000; object-fit:contain; }
                .row { display:flex; gap:8px; justify-content:center; flex-wrap:wrap; margin:10px 0; }
                button { padding:12px 16px; border:none; border-radius:10px; font-weight:bold; font-size:15px; cursor:pointer; color:#fff; }
                .red { background:#da3633; } .blue { background:#1f6feb; } .green { background:#238636; } .gray { background:#30363d; } .orange { background:#d29922; }
                input { padding:11px; border-radius:8px; border:1px solid #30363d; background:#161b22; color:#fff; width:62%; max-width:340px; font-size:14px; }
                .hint { color:#8b949e; font-size:12px; margin-top:6px; }
              </style>
            </head>
            <body>
              <h2>🛡 Страж Автодома v$ver — Прямой эфир</h2>
              <img id="liveImg" src="/stream" alt="Live Camera" />
              <div class="hint" id="fpsInfo">🟢 Прямой видеопоток (~15 FPS)</div>
              <div class="row">
                <button class="green" id="btnAudio" onclick="toggleAudio()">🎧 Слушать автодом</button>
                <button class="red" id="btnTalk" onclick="toggleLiveMic()">🎙 ТРАНСЛЯЦИЯ ГОЛОСА: ВЫКЛ</button>
              </div>
              <div class="hint" id="talkStatus">Нажмите «Трансляция голоса», чтобы говорить в реальном времени</div>
              <audio id="liveAudio" style="width:100%;max-width:420px;margin:6px auto;display:none;" controls></audio>
              <div class="row">
                <button class="orange" onclick="switchCam(0)">📷 Задняя камера</button>
                <button class="orange" onclick="switchCam(1)">🤳 Передняя камера</button>
              </div>
              <div class="row">
                <button class="red" onclick="fetch('/api/yell')">🚨 СИРЕНА NL</button>
                <button class="green" onclick="fetch('/api/stop_alarm')">🔇 СТОП ТРЕВОГА</button>
              </div>
              <div class="row">
                <button class="blue" onclick="fetch('/api/flash?on=1')">🔦 Вспышка ВКЛ</button>
                <button class="gray" onclick="fetch('/api/flash?on=0')">🔦 Вспышка ВЫКЛ</button>
              </div>
              <div class="row">
                <button class="green" onclick="fetch('/api/snore?on=1')">😴 Храп ВКЛ</button>
                <button class="gray" onclick="fetch('/api/snore?on=0')">🤫 Храп ВЫКЛ</button>
              </div>
              <div class="row">
                <input id="txt" placeholder="Сказать фразу через динамик..." />
                <button class="blue" onclick="say()">📢 Сказать</button>
              </div>
              <script>
                const img = document.getElementById('liveImg');
                const info = document.getElementById('fpsInfo');
                let fallbackStarted = false;
                let frames = 0;
                // Auto-fallback to fast ~12 FPS snapshot loop if browser blocks MJPEG
                img.onerror = () => {
                  if (fallbackStarted) return;
                  fallbackStarted = true;
                  function nextFrame() {
                    const loader = new Image();
                    loader.onload = () => {
                      img.src = loader.src;
                      frames++;
                      info.textContent = '🟢 Прямой эфир активен (кадр #' + frames + ')';
                      setTimeout(nextFrame, 75);
                    };
                    loader.onerror = () => {
                      info.textContent = '⏳ Переподключение к камере...';
                      setTimeout(nextFrame, 500);
                    };
                    loader.src = '/snapshot.jpg?t=' + Date.now();
                  }
                  nextFrame();
                };
                let audioOn = false;
                function toggleAudio() {
                  const a = document.getElementById('liveAudio');
                  const b = document.getElementById('btnAudio');
                  if (!audioOn) {
                    audioOn = true;
                    a.style.display = 'block';
                    a.src = '/audio?t=' + Date.now();
                    a.play().catch(() => {});
                    b.textContent = '🔇 Выключить звук';
                    b.className = 'gray';
                  } else {
                    audioOn = false;
                    a.pause();
                    a.removeAttribute('src');
                    a.load();
                    a.style.display = 'none';
                    b.textContent = '🎧 Слушать звук из автодома';
                    b.className = 'green';
                  }
                }
                let micCtx = null;
                let micStream = null;
                let micNode = null;
                let liveMicOn = false;
                let pcmQueue = [];
                let pcmSamples = 0;

                function downsampleTo16k(floatBuf, inRate) {
                  const ratio = inRate / 16000;
                  const outLen = Math.floor(floatBuf.length / ratio);
                  const out = new Int16Array(outLen);
                  for (let i = 0; i < outLen; i++) {
                    const s = Math.max(-1, Math.min(1, floatBuf[Math.floor(i * ratio)]));
                    out[i] = s < 0 ? s * 0x8000 : s * 0x7FFF;
                  }
                  return out;
                }

                async function toggleLiveMic() {
                  const btn = document.getElementById('btnTalk');
                  const st = document.getElementById('talkStatus');
                  if (!liveMicOn) {
                    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
                      const httpsUrl = 'https://' + location.hostname + ':8443/';
                      st.innerHTML = '⚠️ Для живого микрофона откройте защищённую ссылку: <a style="color:#58a6ff" href="' + httpsUrl + '">' + httpsUrl + '</a>';
                      return;
                    }
                    try {
                      micStream = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true } });
                      micCtx = new (window.AudioContext || window.webkitAudioContext)();
                      const src = micCtx.createMediaStreamSource(micStream);
                      micNode = micCtx.createScriptProcessor(4096, 1, 1);
                      pcmQueue = [];
                      pcmSamples = 0;
                      micNode.onaudioprocess = (e) => {
                        if (!liveMicOn) return;
                        const input = e.inputBuffer.getChannelData(0);
                        const i16 = downsampleTo16k(input, micCtx.sampleRate);
                        pcmQueue.push(i16);
                        pcmSamples += i16.length;
                        // Flush every ~250ms (4000 samples @ 16kHz) for real-time low-latency speech
                        if (pcmSamples >= 4000) {
                          const merged = new Int16Array(pcmSamples);
                          let off = 0;
                          for (const c of pcmQueue) { merged.set(c, off); off += c.length; }
                          pcmQueue = [];
                          pcmSamples = 0;
                          fetch('/api/pcm', { method: 'POST', body: merged.buffer }).catch(() => {});
                        }
                      };
                      src.connect(micNode);
                      micNode.connect(micCtx.destination);
                      liveMicOn = true;
                      btn.textContent = '🔴 ГОВОРЮ В АВТОДОМ (нажмите чтобы выкл)';
                      btn.className = 'orange';
                      st.textContent = '🟢 Живая трансляция вашего голоса идёт прямо сейчас!';
                    } catch (err) {
                      const httpsUrl = 'https://' + location.hostname + ':8443/';
                      st.innerHTML = '⚠️ Нет доступа к микрофону. Откройте по HTTPS: <a style="color:#58a6ff" href="' + httpsUrl + '">' + httpsUrl + '</a>';
                    }
                  } else {
                    liveMicOn = false;
                    try { if (micNode) micNode.disconnect(); } catch (e) {}
                    try { if (micCtx) micCtx.close(); } catch (e) {}
                    try { if (micStream) micStream.getTracks().forEach(t => t.stop()); } catch (e) {}
                    micNode = null; micCtx = null; micStream = null;
                    btn.textContent = '🎙 ТРАНСЛЯЦИЯ ГОЛОСА: ВЫКЛ';
                    btn.className = 'red';
                    st.textContent = 'Микрофон выключен';
                  }
                }
                function switchCam(f) {
                  info.textContent = '🔄 Переключаю камеру...';
                  fetch('/api/camera?front=' + f);
                  if (!fallbackStarted) {
                    setTimeout(() => { img.src = '/stream?t=' + Date.now(); }, 600);
                  }
                }
                function say() {
                  const v = document.getElementById('txt').value.trim();
                  if (!v) return;
                  fetch('/api/say?text=' + encodeURIComponent(v));
                  document.getElementById('txt').value = '';
                }
              </script>
            </body>
            </html>
        """.trimIndent()
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n" +
                "Pragma: no-cache\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            )
        out.write(header.toByteArray())
        out.write(bytes)
        out.flush()
    }
}
