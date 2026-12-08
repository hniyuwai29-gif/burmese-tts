package com.sunnysangip.burmesetts

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Edge TTS client implementing the current Sec-MS-GEC v2 protocol
 * (verified against edge-tts 7.4.2 source and test vectors).
 * Voices: my-MM-NilarNeural (female), my-MM-ThihaNeural (male).
 */
object EdgeTts {

    private const val TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val WSS_URL =
        "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
    private const val CHROMIUM_VERSION = "143.0.3650.75"
    private const val SEC_MS_GEC_VERSION = "2-$CHROMIUM_VERSION"
    private const val OUTPUT_FORMAT = "audio-24khz-48kbitrate-mono-mp3"
    private const val WIN_EPOCH = 11644473600L
    private const val MASK = 0xFFFFFFFFL

    @Volatile private var clockSkewSeconds = 0.0
    private val secureRandom = SecureRandom()

    // ---------------- SHA-256 (custom variant used by Sec-MS-GEC v2) ----------------

    private val SHA256_INITIAL = longArrayOf(
        0x6A09E667, 0xBB67AE85, 0x3C6EF372, 0xA54FF53A,
        0x510E527F, 0x9B05688C, 0x1F83D9AB, 0x5BE0CD19
    )
    private val SHA256_STATE = longArrayOf(
        0xFD9FBEA2, 0x91243CE7, 0xBE499094, 0xCD2E1E0A,
        0x6C006F49, 0x04BD35AB, 0xFEB0A7E4, 0x03EFFBD2
    )
    private val SHA256_SCHEDULE = longArrayOf(
        0xEB24BF9E, 0x1558691F, 0xA0C09EE2, 0x0CFA32BA,
        0xA622EE8C, 0xD1DD9491, 0xC0DD25A0, 0xF9E70AB6,
        0xF0C31573, 0x7058CE4E, 0x7188E606, 0x00E5AB33,
        0xD258B060, 0x72766564
    )
    private val SHA256_K = longArrayOf(
        0x428A2F98, 0x71374491, 0xB5C0FBCF, 0xE9B5DBA5,
        0x3956C25B, 0x59F111F1, 0x923F82A4, 0xAB1C5ED5,
        0xD807AA98, 0x12835B01, 0x243185BE, 0x550C7DC3,
        0x72BE5D74, 0x80DEB1FE, 0x9BDC06A7, 0xC19BF174,
        0xE49B69C1, 0xEFBE4786, 0x0FC19DC6, 0x240CA1CC,
        0x2DE92C6F, 0x4A7484AA, 0x5CB0A9DC, 0x76F988DA,
        0x983E5152, 0xA831C66D, 0xB00327C8, 0xBF597FC7,
        0xC6E00BF3, 0xD5A79147, 0x06CA6351, 0x14292967,
        0x27B70A85, 0x2E1B2138, 0x4D2C6DFC, 0x53380D13,
        0x650A7354, 0x766A0ABB, 0x81C2C92E, 0x92722C85,
        0xA2BFE8A1, 0xA81A664B, 0xC24B8B70, 0xC76C51A3,
        0xD192E819, 0xD6990624, 0xF40E3585, 0x106AA070,
        0x19A4C116, 0x1E376C08, 0x2748774C, 0x34B0BCB5,
        0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3,
        0x748F82EE, 0x78A5636F, 0x84C87814, 0x8CC70208,
        0x90BEFFFA, 0xA4506CEB, 0xBEF9A3F7, 0xC67178F2
    )
    private const val SHA256_ADJUSTMENT = 0xC9DC06A7L
    private val SHA256_BLOCK_K = SHA256_K.copyOf().also { it[14] = SHA256_ADJUSTMENT }
    private const val SIGMA0_ADJUSTMENT = 0x059C0B80L
    private const val SIGMA1_ADJUSTMENT = 0x000B92C0L

    private val CS64_COEFFICIENTS = arrayOf(
        longArrayOf(0xE82E91B1, 0xB32700D0),
        longArrayOf(0x44DE24C6, 0x88DFF51D),
        longArrayOf(0x3BEB65BC, 0x29514038),
        longArrayOf(0xC89C5933, 0xB328CBDF),
        longArrayOf(0x8D1EC211, 0xD405B4D5),
        longArrayOf(0x314EF5D5, 0x26E55F3C),
        longArrayOf(0xE92491B1, 0x607801C6),
        longArrayOf(0xF0A5B9D5, 0x82B2C1FB),
        longArrayOf(0x06064CF3, 0xFA51A3DA),
        longArrayOf(0xDA79FA60, 0x207CC464),
        longArrayOf(0xBED20560, 0x3C3C74F3),
        longArrayOf(0x89F9C9F8, 0xD2D14B61),
        longArrayOf(0x35FA38C6, 0xBB04A2C1),
        longArrayOf(0xCB49E3C6, 0xC5626167)
    )
    private const val CS64_FACTOR = 0x82893933L
    private const val CS64_ADJUSTMENT0 = 0xF2F90B1AL
    private const val CS64_ADJUSTMENT1 = 0x0B1A0000L

    private fun u32(v: Long): Long = v and MASK
    private fun rotr(v: Long, n: Int): Long = u32((v ushr n) or (v shl (32 - n)))
    private fun rol16(v: Long): Long = u32((v shl 16) or (v ushr 16))
    private fun sigma0(v: Long): Long = u32(rotr(v, 7) xor rotr(v, 18) xor (v ushr 3))
    private fun sigma1(v: Long): Long = u32(rotr(v, 17) xor rotr(v, 19) xor (v ushr 10))

    private fun expandSchedule(words: LongArray, firstWord: Int) {
        for (i in firstWord until 64) {
            words[i] = u32(sigma1(words[i - 2]) + words[i - 7] + sigma0(words[i - 15]) + words[i - 16])
        }
    }

    private fun sha256Rounds(state: LongArray, words: LongArray, firstRound: Int, k: LongArray): LongArray {
        var a = state[0]; var b = state[1]; var c = state[2]; var d = state[3]
        var e = state[4]; var f = state[5]; var g = state[6]; var h = state[7]
        for (i in firstRound until 64) {
            val s1 = u32(rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25))
            val ch = u32((e and f) xor (e.inv() and g))
            val t1 = u32(h + s1 + ch + k[i] + words[i])
            val s0 = u32(rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22))
            val maj = u32((a and b) xor (a and c) xor (b and c))
            val t2 = u32(s0 + maj)
            h = g; g = f; f = e
            e = u32(d + t1)
            d = c; c = b; b = a
            a = u32(t1 + t2)
        }
        return longArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun sha256Init(first7: ByteArray): LongArray {
        val words = LongArray(64)
        words[14] = ((first7[0].toLong() and 0xFF) shl 16) or
            ((first7[1].toLong() and 0xFF) shl 8) or (first7[2].toLong() and 0xFF)
        words[15] = ((first7[3].toLong() and 0xFF) shl 24) or
            ((first7[4].toLong() and 0xFF) shl 16) or
            ((first7[5].toLong() and 0xFF) shl 8) or (first7[6].toLong() and 0xFF)
        for (index in 16 until 30) {
            var value = SHA256_SCHEDULE[index - 16]
            if (index - 2 >= 14) {
                value += if (index == 16) sigma1(words[index - 2]) xor SIGMA1_ADJUSTMENT
                         else sigma1(words[index - 2])
            }
            if (index - 7 >= 14) value += words[index - 7]
            if (index - 15 >= 14) {
                value += if (index == 29) sigma0(words[index - 15]) xor SIGMA0_ADJUSTMENT
                         else sigma0(words[index - 15])
            }
            words[index] = u32(value)
        }
        words[30] = u32(
            sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
                SHA256_ADJUSTMENT - SHA256_K[14]
        )
        expandSchedule(words, 31)
        val working = sha256Rounds(SHA256_STATE, words, 14, SHA256_BLOCK_K)
        return LongArray(8) { u32(SHA256_INITIAL[it] + working[it]) }
    }

    private fun sha256Digest(data: ByteArray): ByteArray {
        val length = 57 + data.size
        val zeroCount = ((55 - length) % 64 + 64) % 64
        val padded = ByteArray(data.size - 7 + 1 + zeroCount + 8)
        System.arraycopy(data, 7, padded, 0, data.size - 7)
        var pos = data.size - 7
        padded[pos++] = 0x80.toByte()
        pos += zeroCount
        val bitLen = length.toLong() * 8
        for (i in 7 downTo 0) {
            padded[pos + (7 - i)] = (bitLen ushr (8 * i)).toByte()
        }
        var state = sha256Init(data.copyOfRange(0, 7))
        var offset = 0
        while (offset < padded.size) {
            val words = LongArray(64)
            for (w in 0 until 16) {
                val o = offset + w * 4
                words[w] = ((padded[o].toLong() and 0xFF) shl 24) or
                    ((padded[o + 1].toLong() and 0xFF) shl 16) or
                    ((padded[o + 2].toLong() and 0xFF) shl 8) or
                    (padded[o + 3].toLong() and 0xFF)
            }
            expandSchedule(words, 16)
            val working = sha256Rounds(state, words, 0, SHA256_K)
            state = LongArray(8) { u32(state[it] + working[it]) }
            offset += 64
        }
        val out = ByteArray(32)
        for (i in 0 until 8) {
            out[i * 4] = (state[i] ushr 24).toByte()
            out[i * 4 + 1] = (state[i] ushr 16).toByte()
            out[i * 4 + 2] = (state[i] ushr 8).toByte()
            out[i * 4 + 3] = state[i].toByte()
        }
        return out
    }

    private fun wordsLe4Even(data: ByteArray): List<Long> {
        val padLen = (4 - data.size % 4) % 4
        val padded = data.copyOf(data.size + padLen)
        val words = ArrayList<Long>()
        var i = 0
        while (i < padded.size) {
            words.add(
                (padded[i].toLong() and 0xFF) or
                    ((padded[i + 1].toLong() and 0xFF) shl 8) or
                    ((padded[i + 2].toLong() and 0xFF) shl 16) or
                    ((padded[i + 3].toLong() and 0xFF) shl 24)
            )
            i += 4
        }
        if (words.size % 2 == 1) words.add(0L)
        return words
    }

    private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<Long, Long> {
        fun le32(off: Int): Long =
            (digest[off].toLong() and 0xFF) or
                ((digest[off + 1].toLong() and 0xFF) shl 8) or
                ((digest[off + 2].toLong() and 0xFF) shl 16) or
                ((digest[off + 3].toLong() and 0xFF) shl 24)
        val keyA = le32(0) or 1L
        val keyB = le32(4) or 1L
        val factors = longArrayOf(u32(keyA * CS64_FACTOR), u32(keyB * CS64_FACTOR))
        val terms = ArrayList<Long>()
        val offsets = ArrayList<Long>()
        for ((index, coeff) in CS64_COEFFICIENTS.withIndex()) {
            terms.add(u32(coeff[0] * factors[index % 2]))
            offsets.add(coeff[1])
        }
        val input = ByteArray(data.size + 1)
        System.arraycopy(data, 0, input, 1, data.size)
        for ((index, word) in wordsLe4Even(input).withIndex()) {
            var term = word * (if (index % 2 == 0) keyA else keyB)
            var offset = rol16(word) * (if (index % 2 == 0) 0xEF0569FBL else 0xC31713DBL)
            if (index == 0) {
                term += CS64_ADJUSTMENT0 * factors[0]
                offset += CS64_ADJUSTMENT1
            }
            terms.add(u32(term))
            offsets.add(u32(offset))
        }
        var swapAcc = 0L
        var swapLast = 0L
        var state = 0L
        var acc = 0L
        var i = 0
        while (i < terms.size) {
            val x = terms[i]
            val y = terms[i + 1]
            var t = rol16(u32(offsets[i] + x))
            var q = u32(t * 0x76F50F34L)
            swapAcc = u32(swapAcc + u32(rol16(q) * 0xC3EFEA97L + q))
            t = rol16(u32(offsets[i + 1] + y))
            q = u32(t * 0x1881CE3CL)
            swapLast = u32(rol16(q) * 0x35BD1EC9L + q)
            swapAcc = u32(swapAcc + swapLast)

            state = u32(state * keyA + x)
            state = u32(rol16(state) * 0xCF98B111L)
            state = u32(rol16(state) * 0x87085B9FL)
            state = u32(rol16(state) * 0x12CEB96DL)
            state = u32(rol16(state) * 0x257E1D83L)
            acc = u32(acc + state)
            t = u32(state * keyB + y)
            t = u32(rol16(t) * 0xA27416F5L)
            t = u32(rol16(t) * 0xD38396FFL)
            state = u32(rol16(u32(rol16(t) * 0x7C932B89L)) * 0xBFA49F69L)
            acc = u32(acc + state)
            i += 2
        }
        return Pair(u32(swapLast xor state), u32(swapAcc xor acc))
    }

    private fun ByteArray.toHexUpper(): String =
        joinToString("") { "%02X".format(Locale.US, it.toInt() and 0xFF) }

    private fun secMsGec(): String {
        var ticks = System.currentTimeMillis() / 1000.0 + clockSkewSeconds + WIN_EPOCH
        ticks -= ticks % 300.0
        ticks *= 10_000_000.0
        val strToHash = String.format(Locale.US, "%.0f", ticks) + TOKEN
        val data = strToHash.toByteArray(StandardCharsets.US_ASCII)
        val digest = sha256Digest(data)
        val (r0, r1) = cs64Digest(data, digest)
        val cs64Bytes = ByteArray(8)
        for (i in 0 until 4) {
            cs64Bytes[i] = (r0 ushr (8 * i)).toByte()
            cs64Bytes[4 + i] = (r1 ushr (8 * i)).toByte()
        }
        return cs64Bytes.toHexUpper() + "-" + digest.toHexUpper()
    }

    private fun generateMuid(): String {
        val bytes = ByteArray(16)
        synchronized(secureRandom) { secureRandom.nextBytes(bytes) }
        return bytes.toHexUpper()
    }

    private fun updateClockSkew(dateHeader: String): Boolean = try {
        val serverMs = ZonedDateTime.parse(dateHeader, DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant().toEpochMilli()
        clockSkewSeconds += (serverMs - System.currentTimeMillis()) / 1000.0
        true
    } catch (_: Exception) {
        false
    }

    // ---------------- WebSocket synthesis ----------------

    private fun timestamp(): String {
        val fmt = SimpleDateFormat(
            "EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US
        )
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    private fun signed(v: Int): String = if (v > 0) "+$v" else v.toString()

    private class HandshakeException(val code: Int, val serverDate: String?) :
        RuntimeException("HTTP $code")

    /** Blocking; returns MP3 bytes. Call from a background thread. */
    fun synthesize(text: String, voice: String, ratePercent: Int, pitchHz: Int): ByteArray {
        require(text.isNotBlank()) { "စာသား ထည့်ပါ" }
        return try {
            synthesizeOnce(text, voice, ratePercent, pitchHz)
        } catch (e: HandshakeException) {
            if (e.code == 403 && e.serverDate != null && updateClockSkew(e.serverDate)) {
                synthesizeOnce(text, voice, ratePercent, pitchHz)
            } else {
                throw RuntimeException("ဆာဗာက ငြင်းပါတယ် (HTTP ${e.code}) — ခဏနေမှ ပြန်စမ်းပါ", e)
            }
        }
    }

    private fun synthesizeOnce(text: String, voice: String, ratePercent: Int, pitchHz: Int): ByteArray {
        val connectionId = UUID.randomUUID().toString().replace("-", "")
        val requestId = UUID.randomUUID().toString().replace("-", "")
        val url = WSS_URL.toHttpUrl().newBuilder()
            .addQueryParameter("TrustedClientToken", TOKEN)
            .addQueryParameter("Sec-MS-GEC", secMsGec())
            .addQueryParameter("Sec-MS-GEC-Version", SEC_MS_GEC_VERSION)
            .addQueryParameter("ConnectionId", connectionId)
            .build()

        val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        val audio = ByteArrayOutputStream()
        val latch = CountDownLatch(1)
        val error = AtomicReference<String?>(null)
        val handshake = AtomicReference<HandshakeException?>(null)
        val ts = timestamp()

        val request = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("Sec-WebSocket-Version", "13")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36" +
                    " (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0"
            )
            .header("Accept-Encoding", "gzip, deflate, br, zstd")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=${generateMuid()};")
            .build()

        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val config = "X-Timestamp:$ts\r\nContent-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":" +
                    "{\"sentenceBoundaryEnabled\":false,\"wordBoundaryEnabled\":false}," +
                    "\"outputFormat\":\"$OUTPUT_FORMAT\"}}}}"
                if (!webSocket.send(config)) {
                    error.set("config ပို့မရပါ"); latch.countDown(); return
                }
                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='my-MM'>" +
                    "<voice name='${escapeXml(voice)}'><prosody pitch='${signed(pitchHz)}Hz' rate='${signed(ratePercent)}%'>" +
                    "${escapeXml(text)}</prosody></voice></speak>"
                val msg = "X-RequestId:$requestId\r\nContent-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:${ts}Z\r\nPath:ssml\r\n\r\n$ssml"
                if (!webSocket.send(msg)) {
                    error.set("SSML ပို့မရပါ"); latch.countDown()
                }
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
                if (data.size < 2 + headerLen) return
                val header = String(data, 2, headerLen, StandardCharsets.UTF_8)
                val payloadSize = data.size - 2 - headerLen
                if (header.contains("Path:audio") && !header.contains("Path:audio.metadata") && payloadSize > 0) {
                    synchronized(audio) { audio.write(data, 2 + headerLen, payloadSize) }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code ?: -1
                if (code == 403) {
                    handshake.set(HandshakeException(403, response?.header("Date")))
                } else {
                    error.set(if (code > 0) "HTTP $code" else (t.message ?: "connection failed"))
                }
                response?.close()
                latch.countDown()
            }
        })

        try {
            if (!latch.await(90, TimeUnit.SECONDS)) {
                ws.cancel()
                throw RuntimeException("အချိန်ကြာလွန်းပါတယ် — အင်တာနက် စစ်ပါ")
            }
            handshake.get()?.let { throw it }
            error.get()?.let { throw RuntimeException(it) }
            val out = synchronized(audio) { audio.toByteArray() }
            if (out.isEmpty()) throw RuntimeException("အသံ မရပါ — စာသား သို့မဟုတ် အင်တာနက် စစ်ပါ")
            return out
        } finally {
            ws.cancel()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
