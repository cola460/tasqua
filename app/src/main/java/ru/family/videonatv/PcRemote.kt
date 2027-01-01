package ru.family.videonatv

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

data class PcDevice(
    val host: String,
    val port: Int,
    val key: String,
    val name: String
)

data class PcRemoteInfo(
    val title: String,
    val state: String,
    val position: String,
    val positionSec: Int,
    val duration: Int,
    val volume: Int?,
    val muted: Boolean,
    val audioIndex: Int,
    val audioLabel: String,
    val subtitleIndex: Int,
    val subtitleLabel: String,
    val tvName: String
)

object PcRemote {
    private const val DISCOVERY_PORT = 48765
    private const val DISCOVER_MSG = "TASQUA_PC_DISCOVER"

    private val http = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(3000, TimeUnit.MILLISECONDS)
        .writeTimeout(3000, TimeUnit.MILLISECONDS)
        .callTimeout(4000, TimeUnit.MILLISECONDS)
        .build()

    private fun parseInfo(text: String): PcRemoteInfo? {
        return try {
            val o = JSONObject(text)
            if (o.has("error")) return null
            val audioIdx = o.optInt("audio_index", 0)
            val subIdx = o.optInt("subtitle_index", 0)
            var audioLabel = ""
            var subLabel = ""
            val audios = o.optJSONArray("audio_tracks")
            if (audios != null) {
                for (i in 0 until audios.length()) {
                    val a = audios.optJSONObject(i) ?: continue
                    if (a.optInt("index", -1) == audioIdx) {
                        audioLabel = a.optString("label", "").replace(Regex("^\\[\\d+]\\s*"), "")
                        break
                    }
                }
            }
            val subs = o.optJSONArray("subtitle_tracks")
            if (subs != null) {
                for (i in 0 until subs.length()) {
                    val s = subs.optJSONObject(i) ?: continue
                    if (s.optInt("index", -1) == subIdx) {
                        subLabel = s.optString("label", "").replace(Regex("^\\[\\d+]\\s*"), "")
                        break
                    }
                }
            }
            PcRemoteInfo(
                title = o.optString("title", ""),
                state = o.optString("state", "STOPPED"),
                position = o.optString("position", "0:00:00"),
                positionSec = o.optInt("position_sec", 0).coerceAtLeast(0),
                duration = o.optDouble("duration", 0.0).toInt().coerceAtLeast(0),
                volume = if (o.isNull("volume")) null else o.optInt("volume", 0),
                muted = o.optBoolean("muted", false),
                audioIndex = audioIdx,
                audioLabel = audioLabel,
                subtitleIndex = subIdx,
                subtitleLabel = subLabel,
                tvName = o.optString("tv_name", "")
            )
        } catch (_: Exception) {
            null
        }
    }

    fun getState(dev: PcDevice): PcRemoteInfo? {
        return try {
            val req = Request.Builder()
                .url("http://${dev.host}:${dev.port}/api/state?key=${dev.key}")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                parseInfo(resp.body?.string() ?: return null)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun command(dev: PcDevice, action: String, value: Any? = null): PcRemoteInfo? {
        return try {
            val bodyObj = JSONObject().put("action", action)
            if (value != null) bodyObj.put("value", value)
            val body = bodyObj.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder()
                .url("http://${dev.host}:${dev.port}/api/command?key=${dev.key}")
                .post(body)
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                parseInfo(resp.body?.string() ?: return null)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val out = LinkedHashSet<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                try {
                    for (ia in ni.interfaceAddresses) {
                        val b = ia.broadcast
                        if (b is Inet4Address) b.hostAddress?.let { out.add(it) }
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        out.add("255.255.255.255")
        return out.mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
    }

    fun discover(ctx: Context, timeoutMs: Int = 1600): PcDevice? {
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket()
            sock.broadcast = true
            sock.soTimeout = 250
            val msg = DISCOVER_MSG.toByteArray()
            for (addr in broadcastAddresses()) {
                try {
                    sock.send(DatagramPacket(msg, msg.size, addr, DISCOVERY_PORT))
                } catch (_: Exception) {
                }
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val buf = ByteArray(2048)
                val p = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(p)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val text = String(p.data, 0, p.length, Charsets.UTF_8)
                val o = runCatching { JSONObject(text) }.getOrNull() ?: continue
                val port = o.optInt("port", 8765)
                val key = o.optString("key", "")
                if (key.isBlank()) continue
                val host = p.address?.hostAddress ?: continue
                return PcDevice(host, port, key, o.optString("name", "Tasqua PC"))
            }
        } catch (_: Exception) {
        } finally {
            try { sock?.close() } catch (_: Exception) {}
        }
        return null
    }
}
