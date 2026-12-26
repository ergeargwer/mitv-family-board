package com.mitv.familyhome

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * 手機配對輸入 Token 的本機 HTTP 伺服器。
 * 只在配對 dialog 開啟期間運作：5 分鐘逾時、配對碼錯誤 3 次即關閉。
 * Token 不寫 log、不回顯。
 */
class TokenPairingServer(
    private val onTokenReceived: (String) -> Unit,
    private val onClosed: (String) -> Unit
) {
    val pairingCode: String = String.format("%06d", SecureRandom().nextInt(1_000_000))

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private var failedAttempts = 0

    val port: Int get() = serverSocket?.localPort ?: 0

    fun start(): Boolean {
        return try {
            val socket = ServerSocket(0)
            serverSocket = socket
            running = true
            thread(isDaemon = true, name = "token-pairing") { acceptLoop(socket) }
            thread(isDaemon = true, name = "token-pairing-timeout") {
                Thread.sleep(TIMEOUT_MS)
                if (running) close("配對逾時（5 分鐘），伺服器已關閉")
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun close(reason: String) {
        if (!running) return
        stop()
        onClosed(reason)
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (e: Exception) {
                break
            }
            thread(isDaemon = true) { handle(client) }
        }
    }

    private fun handle(client: Socket) {
        client.use { sock ->
            try {
                sock.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val path = parts[1].substringBefore("?")
                var contentLength = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                    }
                }
                when {
                    method == "GET" && path == "/" -> respond(sock, 200, formPage(""))
                    method == "POST" && path == "/pair" -> {
                        val body = CharArray(contentLength.coerceIn(0, 8192)).let { buf ->
                            var read = 0
                            while (read < buf.size) {
                                val n = reader.read(buf, read, buf.size - read)
                                if (n < 0) break
                                read += n
                            }
                            String(buf, 0, read)
                        }
                        val params = body.split("&").mapNotNull {
                            val kv = it.split("=", limit = 2)
                            if (kv.size == 2) {
                                URLDecoder.decode(kv[0], "UTF-8") to URLDecoder.decode(kv[1], "UTF-8")
                            } else null
                        }.toMap()
                        val code = params["code"]?.trim().orEmpty()
                        val token = params["token"]?.trim().orEmpty()
                        when {
                            code != pairingCode -> {
                                failedAttempts++
                                if (failedAttempts >= MAX_ATTEMPTS) {
                                    respond(sock, 403, messagePage("配對碼錯誤次數過多，配對已關閉。請回電視重新開啟。"))
                                    close("配對碼錯誤 3 次，伺服器已關閉")
                                } else {
                                    respond(sock, 200, formPage("配對碼錯誤，還可嘗試 ${MAX_ATTEMPTS - failedAttempts} 次。"))
                                }
                            }
                            token.isBlank() -> respond(sock, 200, formPage("Token 不能空白。"))
                            else -> {
                                respond(sock, 200, messagePage("✅ Token 已送到電視，可以關閉此頁。"))
                                stop()
                                onTokenReceived(token)
                            }
                        }
                    }
                    else -> respond(sock, 404, messagePage("找不到頁面。"))
                }
            } catch (e: Exception) {
                // 連線異常直接結束，不記錄任何請求內容
            }
        }
    }

    private fun respond(sock: Socket, status: Int, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val statusText = when (status) {
            200 -> "OK"
            403 -> "Forbidden"
            else -> "Not Found"
        }
        val header = "HTTP/1.1 $status $statusText\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        sock.getOutputStream().apply {
            write(header.toByteArray(Charsets.UTF_8))
            write(bytes)
            flush()
        }
    }

    private fun formPage(error: String): String {
        val errorHtml = if (error.isBlank()) "" else
            """<p style="color:#c0392b;font-weight:bold">$error</p>"""
        return """<!DOCTYPE html><html lang="zh-Hant"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>電視留言板 Token 配對</title></head>
<body style="font-family:sans-serif;max-width:480px;margin:24px auto;padding:0 16px">
<h2>📺 電視留言板 Token 配對</h2>
<p>輸入電視畫面上的 6 位配對碼，貼上 GitHub Token 後送出。</p>
$errorHtml
<form method="POST" action="/pair">
<p><label>配對碼<br><input name="code" inputmode="numeric" autocomplete="off"
 style="font-size:24px;letter-spacing:4px;width:100%;padding:10px;box-sizing:border-box"></label></p>
<p><label>GitHub Token<br><textarea name="token" rows="3" autocomplete="off" autocapitalize="none"
 style="font-size:16px;width:100%;padding:10px;box-sizing:border-box"
 placeholder="github_pat_..."></textarea></label></p>
<p><button type="submit" style="font-size:20px;width:100%;padding:14px">送出到電視</button></p>
</form></body></html>"""
    }

    private fun messagePage(message: String): String =
        """<!DOCTYPE html><html lang="zh-Hant"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>電視留言板 Token 配對</title></head>
<body style="font-family:sans-serif;max-width:480px;margin:24px auto;padding:0 16px">
<h2>📺 電視留言板</h2><p style="font-size:20px">$message</p></body></html>"""

    companion object {
        private const val TIMEOUT_MS = 5L * 60L * 1000L
        private const val MAX_ATTEMPTS = 3

        /** 電視區網 IPv4（site-local），取不到回 null。 */
        fun localIpAddress(): String? {
            return try {
                NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.toList() }
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { it.isSiteLocalAddress }
                    ?.hostAddress
            } catch (e: Exception) {
                null
            }
        }
    }
}
