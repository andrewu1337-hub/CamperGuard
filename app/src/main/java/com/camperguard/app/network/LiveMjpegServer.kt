package com.camperguard.app.network

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Built-in lightweight HTTP Live Stream & Remote Control server (MJPEG).
 * Lets the owner watch real-time camera video in any browser, toggle flashlight,
 * trigger alarm/yell, toggle snoring, or speak custom Russian text live!
 */
class LiveMjpegServer(
    private val port: Int,
    private val scope: CoroutineScope,
    private val frameProvider: () -> ByteArray?,
    private val onStreamClientsChanged: (activeClients: Int) -> Unit,
    private val onFlashToggle: (Boolean) -> Unit,
    private val onYell: () -> Unit,
    private val onSnoreToggle: (Boolean) -> Unit,
    private val onSay: (String) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private val activeStreamClients = AtomicInteger(0)

    fun start() {
        stop()
        acceptJob = scope.launch(Dispatchers.IO) {
            try {
                val ss = ServerSocket(port)
                serverSocket = ss
                while (isActive && !ss.isClosed) {
                    val client = ss.accept()
                    launch(Dispatchers.IO) { handleClient(client) }
                }
            } catch (e: Exception) {
                Log.w("LiveMjpegServer", "Server stopped: ${e.message}")
            }
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    fun getLocalIpAddress(): String {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
                ?.hostAddress ?: "127.0.0.1"
        } catch (_: Exception) {
            "127.0.0.1"
        }
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                val requestLine = reader.readLine() ?: return
                val path = requestLine.split(" ").getOrNull(1) ?: "/"
                val out = s.getOutputStream()

                when {
                    path.startsWith("/stream") -> serveMjpegStream(out)
                    path.startsWith("/api/flash") -> {
                        val on = path.contains("on=1")
                        onFlashToggle(on)
                        sendText(out, "OK")
                    }
                    path.startsWith("/api/yell") -> {
                        onYell()
                        sendText(out, "OK")
                    }
                    path.startsWith("/api/snore") -> {
                        val on = path.contains("on=1")
                        onSnoreToggle(on)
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
                delay(200L)
            }
        } catch (_: Exception) {
        } finally {
            val left = activeStreamClients.decrementAndGet().coerceAtLeast(0)
            onStreamClientsChanged(left)
        }
    }

    private fun sendText(out: OutputStream, body: String) {
        val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.length}\r\n\r\n$body"
        out.write(resp.toByteArray())
        out.flush()
    }

    private fun sendHtmlDashboard(out: OutputStream) {
        val html = """
            <!DOCTYPE html>
            <html lang="ru">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1" />
              <title>Страж Автодома — Live</title>
              <style>
                body { background:#0d1117; color:#f0f6fc; font-family:sans-serif; margin:0; padding:14px; text-align:center; }
                img { width:100%; max-width:640px; border-radius:12px; border:2px solid #30363d; background:#000; }
                .row { display:flex; gap:8px; justify-content:center; flex-wrap:wrap; margin:12px 0; }
                button { padding:12px 16px; border:none; border-radius:10px; font-weight:bold; font-size:15px; cursor:pointer; color:#fff; }
                .red { background:#da3633; } .blue { background:#1f6feb; } .green { background:#238636; } .gray { background:#30363d; }
                input { padding:11px; border-radius:8px; border:1px solid #30363d; background:#161b22; color:#fff; width:65%; max-width:360px; font-size:15px; }
              </style>
            </head>
            <body>
              <h2>🛡 Страж Автодома — Прямой эфир</h2>
              <img src="/stream" alt="Live Camera" />
              <div class="row">
                <button class="red" onclick="fetch('/api/yell')">🔊 КРИК + ТРЕВОГА</button>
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
        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n\r\n"
        out.write(header.toByteArray())
        out.write(bytes)
        out.flush()
    }
}
