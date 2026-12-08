package com.sunnysangip.burmesetts

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Minimal Edge TTS client (same protocol as Microsoft Edge Read Aloud).
 * Free, no API key. Voices: my-MM-NilarNeural (female), my-MM-ThihaNeural (male).
 */
object EdgeTts {
    private const val TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val WSS_URL =
        "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
    private const val CHROMIUM_VERSION = "143.0.3650.75"

    @Volatile private var clockSkewSeconds: Long = 0

    private fun secMsGec(): String {
        // Windows file time ticks rounded down to 5 minutes, SHA-256 of ticks+token
        val epochTicks = 11644473600L
        var ticks = (System.currentTimeMillis() / 1000 + clockSkewSeconds + epochTicks) * 10_000_000L
        ticks -= ticks % 3_000_000_000L
        val input = "$ticks$TOKEN"
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.US_ASCII))
        return digest.joinToString("") { "%02X".format(it) }
    }

    private fun timestamp(): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    /**
     * Synthesize [text] and return MP3 bytes. Blocking; call from a background thread.
     * [ratePercent] e.g. -20..+50, [pitchHz] e.g. -50..+50.
     */
    fun synthesize(text: String, voice: String, ratePercent: Int, pitchHz: Int): ByteArray {
        return try {
            synthesizeOnce(text, voice, ratePercent, pitchHz)
        } catch (e: ForbiddenException) {
            // Token/clock rejected: skew was corrected from the server Date header; retry once.
            synthesizeOnce(text, voice, ratePercent, pitchHz)
        }
    }

    private class ForbiddenException : RuntimeException("403")

    private fun synthesizeOnce(text: String, voice: String, ratePercent: Int, pitchHz: Int): ByteArray {
        val connectionId = UUID.randomUUID().toString().replace("-", "")
        val url = "$WSS_URL?TrustedClientToken=$TOKEN&Sec-MS-GEC=${secMsGec()}" +
            "&Sec-MS-GEC-Version=1-$CHROMIUM_VERSION&ConnectionId=$connectionId"
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
        val audio = ByteArrayOutputStream()
        val latch = CountDownLatch(1)
        var error: String? = null

        val request = Request.Builder()
            .url(url)
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                    "Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0"
            )
            .build()

        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val config = "X-Timestamp:${timestamp()}\r\nContent-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":" +
                    "{\"sentenceBoundaryEnabled\":false,\"wordBoundaryEnabled\":false}," +
                    "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}"
                webSocket.send(config)

                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='my-MM'>" +
                    "<voice name='$voice'><prosody pitch='${pitchHz}Hz' rate='${ratePercent}%'>" +
                    "${escapeXml(text)}</prosody></voice></speak>"
                val requestId = UUID.randomUUID().toString().replace("-", "")
                val msg = "X-RequestId:$requestId\r\nContent-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:${timestamp()}Z\r\nPath:ssml\r\n\r\n$ssml"
                webSocket.send(msg)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    webSocket.close(1000, null)
                    latch.countDown()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val data = bytes.toByteArray()
                if (data.size < 2) return
                val headerLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                if (data.size > 2 + headerLen) {
                    synchronized(audio) { audio.write(data, 2 + headerLen, data.size - 2 - headerLen) }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response?.code == 403) {
                    response.header("Date")?.let { dateStr ->
                        try {
                            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
                            val serverMs = fmt.parse(dateStr)?.time ?: 0L
                            if (serverMs > 0) clockSkewSeconds = (serverMs - System.currentTimeMillis()) / 1000
                        } catch (_: Exception) {}
                    }
                    error = "403"
                } else {
                    error = t.message ?: "connection failed"
                }
                latch.countDown()
            }
        })

        if (!latch.await(90, TimeUnit.SECONDS)) {
            ws.cancel()
            throw RuntimeException("အချိန်ကြာလွန်းပါတယ် — အင်တာနက် စစ်ပါ")
        }
        error?.let {
            if (it == "403") throw ForbiddenException()
            throw RuntimeException(it)
        }
        val out = synchronized(audio) { audio.toByteArray() }
        if (out.isEmpty()) throw RuntimeException("အသံ မရပါ — စာသား သို့မဟုတ် အင်တာနက် စစ်ပါ")
        return out
    }
}
