package ru.family.videonatv

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object SamsungRemote {
    private const val APP_ID = "12345"
    private const val USER_ID = "654321"
    private const val DEVICE_ID = "7e509404-9d7c-46b4-8f6a-e2a9668ad184"

    private const val PUBLIC_KEY_HEX =
        "2cb12bb2cbf7cec713c0fff7b59ae68a96784ae517f41d259a45d20556177c0ffe951ca60" +
        "ec03a990c9412619d1bee30adc7773088c5721664cffcedacf6d251cb4b76e2fd7aef09b3" +
        "ae9f9496ac8d94ed2b262eee37291c8b237e880cc7c021fb1be0881f3d0bffa4234d3b8e6" +
        "a61530c00473ce169c025f47fcc001d9b8051"
    private const val PRIVATE_KEY_HEX =
        "2fd6334713816fae018cdee4656c5033a8d6b00e8eaea07b3624999242e96247112dcd019" +
        "c4191f4643c3ce1605002b2e506e7f1d1ef8d9b8044e46d37c0d5263216a87cd783aa1854" +
        "90436c4a0cb2c524e15bc1bfeae703bcbc4b74a0540202e8d79cadaae85c6f9c218bc1107" +
        "d1f5b4b9bd87160e782f4e436eeb17485ab4d"
    private const val WB_KEY_HEX = "abbb120c09e7114243d1fa0102163b27"
    private const val TRANS_KEY_HEX = "6c9474469ddf7578f3e5ad8a4c703d99"
    private const val PRIME_HEX =
        "b361eb0ab01c3439f2c16ffda7b05e3e320701ebee3e249123c3586765fd5bf6c1dfa88bb" +
        "6bb5da3fde74737cd88b6a26c5ca31d81d18e3515533d08df619317063224cf0943a2f29a" +
        "5fe60c1c31ddf28334ed76a6478a1122fb24c4a94c8711617ddfe90cf02e643cd82d4748d" +
        "6d4a7ca2f47d88563aa2baf6482e124acd7dd"

    private const val KNOWN_TV_MAC = "bc:8c:cd:79:ac:98"
    private const val PREFS = "tvcast"
    private const val KEY_TOKEN = "samsung_token"

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val textType = "text/plain; charset=utf-8".toMediaType()

    // ---------- hex / crypto ----------

    private fun hexToBytes(s: String): ByteArray {
        val clean = s.trim()
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = ((Character.digit(clean[i * 2], 16) shl 4) or Character.digit(clean[i * 2 + 1], 16)).toByte()
        }
        return out
    }

    private fun bytesToHex(b: ByteArray, upper: Boolean = false): String {
        val fmt = if (upper) "%02X" else "%02x"
        return b.joinToString("") { String.format(fmt, it.toInt() and 0xff) }
    }

    private fun sha1(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-1")
        for (p in parts) md.update(p)
        return md.digest()
    }

    private fun aesEcb(encrypt: Boolean, key: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/ECB/NoPadding")
        c.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return c.doFinal(data)
    }

    private fun aesCbcZeroIv(encrypt: Boolean, key: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/CBC/NoPadding")
        c.init(
            if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            IvParameterSpec(ByteArray(16))
        )
        return c.doFinal(data)
    }

    private fun aesEcbPkcs5(encrypt: Boolean, key: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/ECB/PKCS5Padding")
        c.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return c.doFinal(data)
    }

    private val SBOX_HEX =
        "637c777bf26b6fc53001672bfed7ab76" + "ca82c97dfa5947f0add4a2af9ca472c0" +
        "b7fd9326363ff7cc34a5e5f171d83115" + "04c723c31896059a071280e2eb27b275" +
        "09832c1a1b6e5aa0523bd6b329e32f84" + "53d100ed20fcb15b6acbbe394a4c58cf" +
        "d0efaafb434d338545f9027f503c9fa8" + "51a3408f929d38f5bcb6da2110fff3d2" +
        "cd0c13ec5f974417c4a77e3d645d1973" + "60814fdc222a908846eeb814de5e0bdb" +
        "e0323a0a4906245cc2d3ac629195e479" + "e7c8376d8dd54ea96c56f4ea657aae08" +
        "ba78252e1ca6b4c6e8dd741f4bbd8b8a" + "703eb5664803f60e613557b986c11d9e" +
        "e1f8981169d98e949b1e87e9ce5528df" + "8ca1890dbfe6426841992d0fb054bb16"
    private val SBOX: IntArray by lazy {
        val b = hexToBytes(SBOX_HEX)
        IntArray(256) { b[it].toInt() and 0xff }
    }

    private fun gmul(a0: Int, b0: Int): Int {
        var a = a0 and 0xff
        var b = b0 and 0xff
        var p = 0
        repeat(8) {
            if ((b and 1) != 0) p = p xor a
            val hi = a and 0x80
            a = (a shl 1) and 0xff
            if (hi != 0) a = a xor 0x1b
            b = b shr 1
        }
        return p
    }

    // Samsung's modified Rijndael transform: AES-128 with only 3 rounds (as in SmartCrypto/PySmartCrypto).
    private fun samyGoKeyTransform(input: ByteArray): ByteArray {
        val key = hexToBytes(TRANS_KEY_HEX)
        val w = Array(16) { ByteArray(4) }
        for (i in 0 until 4) for (j in 0 until 4) w[i][j] = key[i * 4 + j]
        var rcon = 1
        for (i in 4 until 16) {
            var t = w[i - 1].copyOf()
            if (i % 4 == 0) {
                val t0 = t[1]; t[1] = t[2]; t[2] = t[3]; t[3] = t0
                for (j in 0 until 4) t[j] = SBOX[t[j].toInt() and 0xff].toByte()
                t[0] = ((t[0].toInt() and 0xff) xor rcon).toByte()
                rcon = gmul(rcon, 2)
            }
            for (j in 0 until 4) w[i][j] = ((w[i - 4][j].toInt() and 0xff) xor (t[j].toInt() and 0xff)).toByte()
        }
        val rk = Array(4) { r -> ByteArray(16) { idx -> w[r * 4 + idx / 4][idx % 4] } }
        fun subShift(src: ByteArray): ByteArray {
            val out = ByteArray(16)
            for (r in 0 until 4) for (c in 0 until 4) {
                out[r + 4 * c] = SBOX[src[r + 4 * ((c + r) % 4)].toInt() and 0xff].toByte()
            }
            return out
        }
        fun mixCols(src: ByteArray): ByteArray {
            val out = ByteArray(16)
            for (c in 0 until 4) {
                val a0 = src[4 * c].toInt() and 0xff
                val a1 = src[4 * c + 1].toInt() and 0xff
                val a2 = src[4 * c + 2].toInt() and 0xff
                val a3 = src[4 * c + 3].toInt() and 0xff
                out[4 * c] = (gmul(a0, 2) xor gmul(a1, 3) xor a2 xor a3).toByte()
                out[4 * c + 1] = (a0 xor gmul(a1, 2) xor gmul(a2, 3) xor a3).toByte()
                out[4 * c + 2] = (a0 xor a1 xor gmul(a2, 2) xor gmul(a3, 3)).toByte()
                out[4 * c + 3] = (gmul(a0, 3) xor a1 xor a2 xor gmul(a3, 2)).toByte()
            }
            return out
        }
        var st = ByteArray(16) { ((input[it].toInt() and 0xff) xor (rk[0][it].toInt() and 0xff)).toByte() }
        for (r in 1..2) {
            var t = subShift(st)
            t = mixCols(t)
            for (i in 0 until 16) st[i] = ((t[i].toInt() and 0xff) xor (rk[r][i].toInt() and 0xff)).toByte()
        }
        st = subShift(st)
        for (i in 0 until 16) st[i] = ((st[i].toInt() and 0xff) xor (rk[3][i].toInt() and 0xff)).toByte()
        return st
    }

    private fun int32be(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xff).toByte(), ((v ushr 16) and 0xff).toByte(),
        ((v ushr 8) and 0xff).toByte(), (v and 0xff).toByte()
    )

    private fun readInt32be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xff) shl 24) or ((b[off + 1].toInt() and 0xff) shl 16) or
            ((b[off + 2].toInt() and 0xff) shl 8) or (b[off + 3].toInt() and 0xff)

    private fun bigIntToMinimalBytes(v: BigInteger): ByteArray {
        var h = v.toString(16)
        if (h.length % 2 == 1) h = "0$h"
        return hexToBytes(h)
    }

    private data class ServerHello(val serverHello: ByteArray, val hash: ByteArray, val aesKey: ByteArray)
    private data class ClientHelloResult(val ctx: ByteArray, val skPrime: ByteArray)

    private fun generateServerHello(userId: String, pin: String): ServerHello {
        val pinHash = sha1(pin.toByteArray(Charsets.UTF_8))
        val aesKey = pinHash.copyOfRange(0, 16)
        val encrypted = aesCbcZeroIv(true, aesKey, hexToBytes(PUBLIC_KEY_HEX))
        val swapped = aesEcb(true, hexToBytes(WB_KEY_HEX), encrypted)
        val userIdBytes = userId.toByteArray(Charsets.UTF_8)
        val data = int32be(userIdBytes.size) + userIdBytes + swapped
        val hash = sha1(data)
        val serverHello = byteArrayOf(1, 2) + ByteArray(5) + int32be(userIdBytes.size + 132) + data + ByteArray(5)
        return ServerHello(serverHello, hash, aesKey)
    }

    private fun parseClientHello(clientHelloHex: String, dataHash: ByteArray, aesKey: ByteArray): ClientHelloResult? {
        val data = try { hexToBytes(clientHelloHex) } catch (_: Exception) { return null }
        if (data.size < 15) return null
        val userIdLen = readInt32be(data, 11)
        if (userIdLen < 0 || userIdLen > 256 || data.size < 15 + userIdLen + 128 + 20 + 5) return null
        val dest = data.copyOfRange(15, 15 + userIdLen + 132) + dataHash
        val userId = data.copyOfRange(15, 15 + userIdLen)
        val pEncWBGx = data.copyOfRange(15 + userIdLen, 15 + userIdLen + 128)
        val pEncGx = aesEcb(false, hexToBytes(WB_KEY_HEX), pEncWBGx)
        val pGx = try { aesCbcZeroIv(false, aesKey, pEncGx) } catch (_: Exception) { return null }
        val bnPGx = BigInteger(1, pGx)
        val bnPrime = BigInteger(1, hexToBytes(PRIME_HEX))
        val bnPrivate = BigInteger(1, hexToBytes(PRIVATE_KEY_HEX))
        val secretInt = bnPGx.modPow(bnPrivate, bnPrime)
        val secret = bigIntToMinimalBytes(secretInt)
        val start = 15 + userIdLen + 128
        val stop = start + 20
        val dataHash2 = data.copyOfRange(start, stop)
        val dataHash3 = sha1(userId + secret)
        if (!dataHash2.contentEquals(dataHash3)) return null
        val flagPos = userIdLen + 15 + 128 + 20
        if (data[flagPos].toInt() != 0 || readInt32be(data, flagPos + 1) != 0) return null
        val finalBuffer = userId + USER_ID.toByteArray(Charsets.UTF_8) + pGx + hexToBytes(PUBLIC_KEY_HEX) + secret
        val skPrime = sha1(finalBuffer)
        val skPrimeHash = sha1(skPrime + byteArrayOf(0))
        val ctx = samyGoKeyTransform(skPrimeHash.copyOfRange(0, 16))
        return ClientHelloResult(ctx, skPrime)
    }

    private fun generateServerAck(skPrime: ByteArray): String =
        "0103000000000000000014" + bytesToHex(sha1(skPrime + byteArrayOf(1)), upper = true) + "0000000000"

    private fun expectedClientAck(skPrime: ByteArray): String =
        "0104000000000000000014" + bytesToHex(sha1(skPrime + byteArrayOf(2)), upper = true) + "0000000000"

    // ---------- HTTP helpers ----------

    private fun httpExecute(req: Request): Pair<Int, String> {
        Net.client.newCall(req).execute().use { resp: Response ->
            return resp.code to (resp.body?.string() ?: "")
        }
    }

    private fun parseAuthData(body: String): JSONObject {
        val root = JSONObject(body)
        val v = root.opt("auth_data") ?: root.opt("auth_Data") ?: root.opt("auth_Data")
            ?: throw UserException("Телевизор вернул неожиданный ответ.")
        return when (v) {
            is JSONObject -> v
            is String -> JSONObject(v)
            else -> throw UserException("Телевизор вернул неожиданный ответ.")
        }
    }

    fun showPinPage(ip: String) {
        val req = Request.Builder()
            .url("http://$ip:8080/ws/apps/CloudPINPage")
            .post("pin4".toRequestBody(textType))
            .build()
        runCatching { httpExecute(req) }
    }

    fun closePinPage(ip: String) {
        val req = Request.Builder()
            .url("http://$ip:8080/ws/apps/CloudPINPage/run")
            .delete()
            .build()
        runCatching { httpExecute(req) }
    }

    fun pair(ip: String, pin: String): String {
        val base = "http://$ip:8080/ws/pairing?step="
        val suffix = "&app_id=$APP_ID&device_id=$DEVICE_ID"
        httpExecute(Request.Builder().url("${base}0$suffix&type=1").build())
        val hello = generateServerHello(USER_ID, pin)
        val payload1 = JSONObject().put(
            "auth_Data",
            JSONObject()
                .put("auth_type", "SPC")
                .put("GeneratorServerHello", bytesToHex(hello.serverHello, upper = true))
        )
        val (c1, r1) = httpExecute(
            Request.Builder().url("${base}1$suffix")
                .post(payload1.toString().toRequestBody(jsonType)).build()
        )
        if (c1 >= 400) throw UserException("Телевизор не принял подключение (код $c1).")
        val auth1 = parseAuthData(r1)
        val clientHello = auth1.optString("GeneratorClientHello", "")
        val requestId = "0"
        val parsed = parseClientHello(clientHello, hello.hash, hello.aesKey)
            ?: throw UserException("Неверный PIN. Проверьте цифры на экране телевизора.")
        val payload2 = JSONObject().put(
            "auth_Data",
            JSONObject()
                .put("auth_type", "SPC")
                .put("request_id", requestId)
                .put("ServerAckMsg", generateServerAck(parsed.skPrime))
        )
        val (c2, r2) = httpExecute(
            Request.Builder().url("${base}2$suffix")
                .post(payload2.toString().toRequestBody(jsonType)).build()
        )
        if (c2 >= 400) throw UserException("Телевизор не подтвердил подключение (код $c2).")
        val auth2 = parseAuthData(r2)
        val clientAck = auth2.optString("ClientAckMsg", "")
        val sessionId = auth2.opt("session_id")?.toString()
            ?: throw UserException("Телевизор не передал идентификатор сессии.")
        if (!clientAck.equals(expectedClientAck(parsed.skPrime), ignoreCase = true)) {
            throw UserException("Не удалось проверить ответ телевизора.")
        }
        closePinPage(ip)
        return bytesToHex(parsed.ctx, upper = false) + ":" + sessionId
    }

    // ---------- websocket remote ----------

    private fun parseToken(token: String): Pair<String, Any> {
        val idx = token.lastIndexOf(':')
        if (idx <= 0) throw IllegalArgumentException("bad token")
        val ctx = token.substring(0, idx)
        val sidStr = token.substring(idx + 1)
        val sid: Any = sidStr.toLongOrNull() ?: sidStr
        return ctx to sid
    }

    private fun generatePacket(ctxHex: String, sessionId: Any, keyPress: String): String {
        // Matches Python json.dumps() formatting used by Samsung SmartCrypto:
        val plain = "{\"method\": \"POST\", \"body\": {\"plugin\": \"RemoteControl\", " +
            "\"param1\": \"uuid:12345\", \"param2\": \"Click\", \"param3\": \"$keyPress\", " +
            "\"param4\": false, \"api\": \"SendRemoteKey\", \"version\": \"1.000\"}}"
        val encrypted = aesEcbPkcs5(true, hexToBytes(ctxHex), plain.toByteArray(Charsets.UTF_8))
        val ints = encrypted.joinToString(",") { (it.toInt() and 0xff).toString() }
        val sidOut = sessionId.toString().let { if (it.toLongOrNull() != null) it else "\"$it\"" }
        return "5::/com.samsung.companion:{\"name\":\"callCommon\",\"args\":[{\"Session_Id\":$sidOut,\"body\":\"[$ints]\"}]}"
    }

    fun hasToken(context: Context): Boolean =
        !(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TOKEN, "") ?: "").isBlank()

    fun sendKey(ip: String, token: String, keyPress: String) {
        val (ctxHex, sessionId) = parseToken(token)
        val sidUrl = "http://$ip:8000/socket.io/1/?t=${System.currentTimeMillis()}"
        val (code, body) = httpExecute(Request.Builder().url(sidUrl).build())
        if (code >= 400) throw UserException("Телевизор не отвечает на команды (код $code).")
        val sid = body.substringBefore(":")
        if (sid.isBlank()) throw UserException("Телевизор не выдал сессию для команд.")
        val packet = generatePacket(ctxHex, sessionId, keyPress)
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .build()
        val opened = CountDownLatch(1)
        var failed = false
        val ws = client.newWebSocket(
            Request.Builder().url("ws://$ip:8000/socket.io/1/websocket/$sid").build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened.countDown()
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    failed = true
                    opened.countDown()
                }
            }
        )
        try {
            if (!opened.await(6, TimeUnit.SECONDS) || failed) {
                throw UserException("Не удалось подключиться к телевизору для отправки команды.")
            }
            ws.send("1::/com.samsung.companion")
            Thread.sleep(350)
            ws.send(packet)
            Thread.sleep(600)
            ws.close(1000, null)
        } catch (e: UserException) {
            throw e
        } catch (e: Exception) {
            throw UserException("Не удалось отправить команду телевизору.")
        } finally {
            runCatching { ws.cancel() }
        }
    }

    // ---------- Wake-on-LAN ----------

    fun findMac(ip: String, context: Context? = null): String {
        if (ip.isNotBlank()) {
            try {
                val f = File("/proc/net/arp")
                if (f.exists()) {
                    for (line in f.readLines()) {
                        val parts = line.trim().split(Regex("\\s+"))
                        if (parts.size >= 4 && parts[0] == ip) {
                            val mac = parts[3]
                            if (Regex("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}").matches(mac) &&
                                mac != "00:00:00:00:00:00"
                            ) {
                                context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                                    ?.edit()?.putString("tv_mac", mac)?.apply()
                                return mac
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        val stored = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getString("tv_mac", "")
        if (!stored.isNullOrBlank()) return stored
        return KNOWN_TV_MAC
    }

    fun wakeOnLan(ip: String, mac: String) {
        val macBytes = mac.split(":", "-").map { it.toInt(16).toByte() }.toByteArray()
        if (macBytes.size != 6) throw UserException("Неверный MAC-адрес телевизора.")
        val packet = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        var pos = 6
        repeat(16) {
            for (b in macBytes) packet[pos++] = b
        }
        val targets = ArrayList<String>()
        if (ip.isNotBlank()) {
            targets.add(ip)
            val parts = ip.split(".")
            if (parts.size == 4) targets.add("${parts[0]}.${parts[1]}.${parts[2]}.255")
        }
        targets.add("255.255.255.255")
        DatagramSocket().use { sock ->
            sock.broadcast = true
            for (round in 0 until 5) {
                for (t in targets) {
                    for (port in listOf(9, 7)) {
                        runCatching {
                            val addr = InetAddress.getByName(t)
                            sock.send(DatagramPacket(packet, packet.size, addr, port))
                        }
                    }
                }
                if (round < 4) Thread.sleep(120)
            }
        }
    }
}
