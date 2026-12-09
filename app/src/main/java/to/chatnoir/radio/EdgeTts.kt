package to.chatnoir.radio

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Microsoft Edge の読み上げサービス（edge-tts と同じプロトコル）で音声合成する。
 * 話者はアカリ=ja-JP-NanamiNeural（女性）、ダイチ=ja-JP-KeitaNeural（男性）。
 * 合成は1セグメントごとに WebSocket 接続を開き、MP3 をファイルに保存する。
 * 失敗した場合は呼び出し側が端末TTSにフォールバックする。
 *
 * Sec-MS-GEC トークンは edge-tts 7.4.2 の drm.py（v2方式）を移植したもので、
 * Python 実装との出力一致を検証済み。時刻ずれで 403 になった場合は
 * サーバーの Date ヘッダーからずれを補正して1回だけ再試行する。
 */
class EdgeTts {

    @Volatile
    var lastError: String? = null
        private set

    /** ネットワーク型なので常時利用可能。実際の失敗は synthesize() で判定する。 */
    val isReady: Boolean
        get() = true

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    /** 1セグメント分の音声を MP3 ファイルに合成する。成功したら true。 */
    fun synthesize(text: String, speaker: Int, outFile: File): Boolean {
        val voice = if (speaker == ScriptBuilder.HOST_F) VOICE_FEMALE else VOICE_MALE
        var attempt = 0
        while (attempt < 2) {
            attempt++
            val result = synthesizeOnce(text, voice)
            if (result.audio != null && result.audio.isNotEmpty()) {
                try {
                    outFile.writeBytes(result.audio)
                    return true
                } catch (e: Exception) {
                    lastError = "音声ファイルの保存に失敗: ${e.message}"
                    return false
                }
            }
            // 403 のときはサーバー時刻とのずれを補正して1回だけ再試行する
            if (result.httpCode == 403 && result.serverDateMillis != null) {
                val skew = (result.serverDateMillis - System.currentTimeMillis()) / 1000.0
                EdgeGec.skewSeconds = skew
                continue
            }
            lastError = result.error ?: "音声合成に失敗しました"
            return false
        }
        lastError = "音声合成に失敗しました（時刻補正後も403）"
        return false
    }

    private class AttemptResult(
        val audio: ByteArray?,
        val httpCode: Int?,
        val serverDateMillis: Long?,
        val error: String?
    )

    private fun synthesizeOnce(text: String, voice: String): AttemptResult {
        val connId = UUID.randomUUID().toString().replace("-", "")
        val gec = EdgeGec.generate(System.currentTimeMillis() / 1000.0)
        val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=$TRUSTED_CLIENT_TOKEN" +
            "&ConnectionId=$connId" +
            "&Sec-MS-GEC=$gec" +
            "&Sec-MS-GEC-Version=$GEC_VERSION"
        val muid = UUID.randomUUID().toString().replace("-", "").uppercase(Locale.US)
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Accept-Encoding", "gzip, deflate, br, zstd")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=$muid")
            .build()

        val audio = ByteArrayOutputStream()
        val done = CountDownLatch(1)
        var httpCode: Int? = null
        var serverDate: Long? = null
        var error: String? = null
        var turnEnded = false

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val config = "X-Timestamp:${dateToString()}\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{" +
                    "\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\"" +
                    "},\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n"
                webSocket.send(config)
                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                    "<voice name='$voice'>" +
                    "<prosody pitch='+0Hz' rate='+0%' volume='+0%'>" +
                    escapeXml(text) +
                    "</prosody></voice></speak>"
                val requestId = UUID.randomUUID().toString().replace("-", "")
                val msg = "X-RequestId:$requestId\r\n" +
                    "Content-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:${dateToString()}Z\r\n" +
                    "Path:ssml\r\n\r\n" + ssml
                webSocket.send(msg)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    turnEnded = true
                    webSocket.close(1000, null)
                    done.countDown()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val data = bytes.toByteArray()
                if (data.size < 2) return
                val headerLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                if (headerLen + 2 > data.size) return
                val header = String(data, 2, headerLen, Charsets.UTF_8)
                if (header.contains("Path:audio")) {
                    audio.write(data, 2 + headerLen, data.size - 2 - headerLen)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                error = "${t.javaClass.simpleName}: ${t.message}"
                if (response != null) {
                    httpCode = response.code
                    serverDate = parseHttpDate(response.header("Date"))
                }
                done.countDown()
            }
        }

        client.newWebSocket(request, listener)
        val finished = try {
            done.await(45, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            false
        }
        if (!finished) {
            return AttemptResult(null, null, null, "音声合成がタイムアウトしました")
        }
        if (!turnEnded) {
            return AttemptResult(null, httpCode, serverDate, error ?: "音声合成が完了しませんでした")
        }
        return AttemptResult(audio.toByteArray(), null, null, null)
    }

    fun release() {
        // 共有クライアントは使い続けるので特別な解放はしない
    }

    companion object {
        private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        private const val GEC_VERSION = "2-143.0.3650.75"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0"
        private const val VOICE_FEMALE = "ja-JP-NanamiNeural"
        private const val VOICE_MALE = "ja-JP-KeitaNeural"

        private fun dateToString(): String {
            val f = SimpleDateFormat(
                "EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'",
                Locale.US
            )
            f.timeZone = TimeZone.getTimeZone("UTC")
            return f.format(Date())
        }

        private fun parseHttpDate(value: String?): Long? {
            if (value == null) return null
            return try {
                val f = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
                f.timeZone = TimeZone.getTimeZone("GMT")
                f.parse(value)?.time
            } catch (e: Exception) {
                null
            }
        }

        private fun escapeXml(s: String): String =
            s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}

/**
 * edge-tts 7.4.2 の drm.py が生成する Sec-MS-GEC（v2）の移植。
 * カスタム SHA-256 と CS64 の組み合わせ。Python 実装との一致を検証済み。
 */
object EdgeGec {

    @Volatile
    var skewSeconds: Double = 0.0

    private val SHA256_INITIAL = intArrayOf(
        0x6A09E667, 0xBB67AE85.toInt(), 0x3C6EF372, 0xA54FF53A.toInt(),
        0x510E527F, 0x9B05688C.toInt(), 0x1F83D9AB, 0x5BE0CD19
    )
    private val SHA256_STATE = intArrayOf(
        0xFD9FBEA2.toInt(), 0x91243CE7.toInt(), 0xBE499094.toInt(), 0xCD2E1E0A.toInt(),
        0x6C006F49, 0x04BD35AB, 0xFEB0A7E4.toInt(), 0x03EFFBD2
    )
    private val SHA256_SCHEDULE = intArrayOf(
        0xEB24BF9E.toInt(), 0x1558691F, 0xA0C09EE2.toInt(), 0x0CFA32BA,
        0xA622EE8C.toInt(), 0xD1DD9491.toInt(), 0xC0DD25A0.toInt(), 0xF9E70AB6.toInt(),
        0xF0C31573.toInt(), 0x7058CE4E, 0x7188E606, 0x00E5AB33,
        0xD258B060.toInt(), 0x72766564
    )
    private val K = intArrayOf(
        0x428A2F98.toInt(), 0x71374491, 0xB5C0FBCF.toInt(), 0xE9B5DBA5.toInt(), 0x3956C25B, 0x59F111F1, 0x923F82A4.toInt(), 0xAB1C5ED5.toInt(),
        0xD807AA98.toInt(), 0x12835B01, 0x243185BE, 0x550C7DC3, 0x72BE5D74, 0x80DEB1FE.toInt(), 0x9BDC06A7.toInt(), 0xC19BF174.toInt(),
        0xE49B69C1.toInt(), 0xEFBE4786.toInt(), 0x0FC19DC6, 0x240CA1CC, 0x2DE92C6F, 0x4A7484AA, 0x5CB0A9DC, 0x76F988DA.toInt(),
        0x983E5152.toInt(), 0xA831C66D.toInt(), 0xB00327C8.toInt(), 0xBF597FC7.toInt(), 0xC6E00BF3.toInt(), 0xD5A79147.toInt(), 0x06CA6351, 0x14292967,
        0x27B70A85, 0x2E1B2138, 0x4D2C6DFC, 0x53380D13, 0x650A7354, 0x766A0ABB, 0x81C2C92E.toInt(), 0x92722C85.toInt(),
        0xA2BFE8A1.toInt(), 0xA81A664B.toInt(), 0xC24B8B70.toInt(), 0xC76C51A3.toInt(), 0xD192E819.toInt(), 0xD6990624.toInt(), 0xF40E3585.toInt(), 0x106AA070,
        0x19A4C116, 0x1E376C08, 0x2748774C, 0x34B0BCB5, 0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3,
        0x748F82EE.toInt(), 0x78A5636F, 0x84C87814.toInt(), 0x8CC70208.toInt(), 0x90BEFFFA.toInt(), 0xA4506CEB.toInt(), 0xBEF9A3F7.toInt(), 0xC67178F2.toInt()
    )
    private const val SHA256_ADJUSTMENT = 0xC9DC06A7.toInt()
    private const val SIGMA0_ADJ = 0x059C0B80
    private const val SIGMA1_ADJ = 0x000B92C0

    private val CS64_COEFFICIENTS = arrayOf(
        intArrayOf(0xE82E91B1.toInt(), 0xB32700D0.toInt()), intArrayOf(0x44DE24C6, 0x88DFF51D.toInt()),
        intArrayOf(0x3BEB65BC, 0x29514038), intArrayOf(0xC89C5933.toInt(), 0xB328CBDF.toInt()),
        intArrayOf(0x8D1EC211.toInt(), 0xD405B4D5.toInt()), intArrayOf(0x314EF5D5, 0x26E55F3C),
        intArrayOf(0xE92491B1.toInt(), 0x607801C6), intArrayOf(0xF0A5B9D5.toInt(), 0x82B2C1FB.toInt()),
        intArrayOf(0x06064CF3, 0xFA51A3DA.toInt()), intArrayOf(0xDA79FA60.toInt(), 0x207CC464),
        intArrayOf(0xBED20560.toInt(), 0x3C3C74F3), intArrayOf(0x89F9C9F8.toInt(), 0xD2D14B61.toInt()),
        intArrayOf(0x35FA38C6, 0xBB04A2C1.toInt()), intArrayOf(0xCB49E3C6.toInt(), 0xC5626167.toInt())
    )
    private const val CS64_FACTOR = 0x82893933.toInt()
    private const val CS64_ADJ0 = 0xF2F90B1A.toInt()
    private const val CS64_ADJ1 = 0x0B1A0000

    private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"

    private fun rol16(v: Int): Int = (v shl 16) or (v ushr 16)

    private fun sigma0(v: Int): Int =
        (v ushr 7) xor (v shl 25) xor (v ushr 18) xor (v shl 14) xor (v ushr 3)

    private fun sigma1(v: Int): Int =
        (v ushr 17) xor (v shl 15) xor (v ushr 19) xor (v shl 13) xor (v ushr 10)

    private fun rotr(v: Int, n: Int): Int = (v ushr n) or (v shl (32 - n))

    private fun rounds(state: IntArray, words: IntArray, firstRound: Int, constants: IntArray): IntArray {
        var a = state[0]; var b = state[1]; var c = state[2]; var d = state[3]
        var e = state[4]; var f = state[5]; var g = state[6]; var h = state[7]
        for (i in firstRound until 64) {
            val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
            val ch = (e and f) xor (e.inv() and g)
            val t1 = h + s1 + ch + constants[i] + words[i]
            val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val t2 = s0 + maj
            h = g; g = f; f = e; e = d + t1
            d = c; c = b; b = a; a = t1 + t2
        }
        return intArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun expand(words: IntArray, firstWord: Int) {
        for (i in firstWord until 64) {
            words[i] = sigma1(words[i - 2]) + words[i - 7] + sigma0(words[i - 15]) + words[i - 16]
        }
    }

    private fun be32(data: ByteArray, off: Int, len: Int): Int {
        var v = 0
        for (i in 0 until len) v = (v shl 8) or (data[off + i].toInt() and 0xFF)
        return v
    }

    private fun sha256Init(data7: ByteArray): IntArray {
        val words = IntArray(64)
        words[14] = be32(data7, 0, 3)
        words[15] = be32(data7, 3, 4)
        for (index in 16 until 30) {
            var value = SHA256_SCHEDULE[index - 16]
            value += if (index == 16) sigma1(words[index - 2]) xor SIGMA1_ADJ else sigma1(words[index - 2])
            if (index - 7 >= 14) value += words[index - 7]
            if (index - 15 >= 14) {
                value += if (index == 29) sigma0(words[index - 15]) xor SIGMA0_ADJ else sigma0(words[index - 15])
            }
            words[index] = value
        }
        words[30] = sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
            SHA256_ADJUSTMENT - K[14]
        expand(words, 31)
        val blockConstants = K.copyOf()
        blockConstants[14] = SHA256_ADJUSTMENT
        val working = rounds(SHA256_STATE, words, 14, blockConstants)
        return IntArray(8) { SHA256_INITIAL[it] + working[it] }
    }

    private fun sha256Digest(data: ByteArray): ByteArray {
        val length = 57 + data.size
        val restLen = data.size - 7
        val padZeros = Math.floorMod(55 - length, 64)
        val padded = ByteArray(restLen + 1 + padZeros + 8)
        System.arraycopy(data, 7, padded, 0, restLen)
        padded[restLen] = 0x80.toByte()
        val bitLen = length.toLong() * 8
        for (i in 0 until 8) {
            padded[padded.size - 1 - i] = (bitLen ushr (8 * i)).toByte()
        }
        var state = sha256Init(data.copyOfRange(0, 7))
        val words = IntArray(64)
        var off = 0
        while (off < padded.size) {
            for (i in 0 until 16) words[i] = be32(padded, off + i * 4, 4)
            expand(words, 16)
            val working = rounds(state, words, 0, K)
            state = IntArray(8) { state[it] + working[it] }
            off += 64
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

    private fun le32(data: ByteArray, off: Int): Int =
        (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8) or
            ((data[off + 2].toInt() and 0xFF) shl 16) or ((data[off + 3].toInt() and 0xFF) shl 24)

    private fun cs64Digest(data: ByteArray, digest: ByteArray): IntArray {
        val keyA = le32(digest, 0) or 1
        val keyB = le32(digest, 4) or 1
        val factors = intArrayOf(keyA * CS64_FACTOR, keyB * CS64_FACTOR)
        val terms = mutableListOf<Int>()
        val offsets = mutableListOf<Int>()
        for (i in CS64_COEFFICIENTS.indices) {
            terms.add(CS64_COEFFICIENTS[i][0] * factors[i % 2])
            offsets.add(CS64_COEFFICIENTS[i][1])
        }
        // _words_le4_even(b"\x00" + data)
        val withZero = ByteArray(data.size + 1)
        System.arraycopy(data, 0, withZero, 1, data.size)
        val paddedLen = withZero.size + Math.floorMod(-withZero.size, 4)
        val words = mutableListOf<Int>()
        var off = 0
        while (off < paddedLen) {
            var v = 0
            for (i in 0 until 4) {
                val b = if (off + i < withZero.size) withZero[off + i].toInt() and 0xFF else 0
                v = v or (b shl (8 * i))
            }
            words.add(v)
            off += 4
        }
        if (words.size % 2 == 1) words.add(0)
        for (index in words.indices) {
            val word = words[index]
            var term = word * (if (index % 2 == 0) keyA else keyB)
            var offset = rol16(word) * (if (index % 2 == 0) 0xEF0569FB.toInt() else 0xC31713DB.toInt())
            if (index == 0) {
                term += CS64_ADJ0 * factors[0]
                offset += CS64_ADJ1
            }
            terms.add(term)
            offsets.add(offset)
        }
        var swapAcc = 0
        var swapLast = 0
        var state = 0
        var acc = 0
        var index = 0
        while (index < terms.size) {
            val x = terms[index]
            val y = terms[index + 1]
            var t = rol16(offsets[index] + x)
            var q = t * 0x76F50F34
            swapAcc += rol16(q) * 0xC3EFEA97.toInt() + q
            t = rol16(offsets[index + 1] + y)
            q = t * 0x1881CE3C
            swapLast = rol16(q) * 0x35BD1EC9 + q
            swapAcc += swapLast

            state = state * keyA + x
            state = rol16(state) * 0xCF98B111.toInt()
            state = rol16(state) * 0x87085B9F.toInt()
            state = rol16(state) * 0x12CEB96D
            state = rol16(state) * 0x257E1D83
            acc += state
            t = state * keyB + y
            t = rol16(t) * 0xA27416F5.toInt()
            t = rol16(t) * 0xD38396FF.toInt()
            state = rol16(rol16(t) * 0x7C932B89) * 0xBFA49F69.toInt()
            acc += state
            index += 2
        }
        return intArrayOf(swapLast xor state, swapAcc xor acc)
    }

    private fun hexUpper(bytes: ByteArray): String {
        val sb = StringBuilder()
        for (b in bytes) sb.append(String.format("%02X", b))
        return sb.toString()
    }

    fun generate(unixTimestampSeconds: Double): String {
        var ticks = unixTimestampSeconds + skewSeconds
        ticks += 11644473600.0
        ticks -= ticks % 300
        ticks *= 1e9 / 100
        val strToHash = String.format(Locale.US, "%.0f", ticks) + TRUSTED_CLIENT_TOKEN
        val data = strToHash.toByteArray(Charsets.US_ASCII)
        val digest = sha256Digest(data)
        val cs = cs64Digest(data, digest)
        val csBytes = ByteArray(8)
        for (i in 0 until 2) {
            csBytes[i * 4] = cs[i].toByte()
            csBytes[i * 4 + 1] = (cs[i] ushr 8).toByte()
            csBytes[i * 4 + 2] = (cs[i] ushr 16).toByte()
            csBytes[i * 4 + 3] = (cs[i] ushr 24).toByte()
        }
        return hexUpper(csBytes) + "-" + hexUpper(digest)
    }
}
