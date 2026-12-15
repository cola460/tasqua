package ru.family.videonatv

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class TvDevice(val name: String, val ip: String, val controlUrl: String, val renderingUrl: String = "")
data class TvPlayback(val state: String, val position: String, val duration: String)

object TvController {
    private const val SVC = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val DLNA_FLAGS =
        "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
    private const val MSEARCH = "M-SEARCH * HTTP/1.1\r\n" +
        "HOST: 239.255.255.250:1900\r\n" +
        "MAN: \"ssdp:discover\"\r\n" +
        "MX: 1\r\n" +
        "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n"

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    private data class LocalNet(val addr: Inet4Address, val prefix: Int)

    fun discover(context: Context?, timeoutMs: Long = 2000, allowScan: Boolean = true): TvDevice? {
        val lock = try {
            val wm = context?.applicationContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.createMulticastLock("tvcast-ssdp")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }
        try {
            val locations = LinkedHashSet<String>()
            val nets = collectLocalNets(context)

            // 1. Multicast SSDP: default socket + socket bound to each local interface (hotspot/Wi-Fi)
            multicastSearch(locations, null, 1200)
            for (net in nets.take(4)) {
                if (locations.isNotEmpty()) break
                multicastSearch(locations, net.addr, 900)
            }

            // 2. Fallback for Android hotspot/AP mode: scan local /24 subnets and probe found hosts directly
            if (locations.isEmpty() && allowScan) {
                unicastSubnetScan(nets, locations)
            }

            for (loc in locations) {
                try {
                    val tv = parseDescription(loc)
                    if (tv != null) return tv
                } catch (_: Exception) {
                }
            }
            return null
        } finally {
            try {
                if (lock?.isHeld == true) lock.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun collectLocalNets(context: Context?): List<LocalNet> {
        val map = LinkedHashMap<String, LocalNet>()
        fun add(addr: InetAddress, prefix: Int) {
            if (addr !is Inet4Address) return
            if (addr.isLoopbackAddress || addr.isLinkLocalAddress) return
            val host = addr.hostAddress ?: return
            val p = if (prefix in 8..32) prefix else 24
            if (!map.containsKey(host)) map[host] = LocalNet(addr, p)
        }
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                try {
                    for (ia in ni.interfaceAddresses) {
                        add(ia.address, ia.networkPrefixLength.toInt())
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        if (context != null) {
            try {
                val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val networks = cm?.allNetworks
                if (networks != null) {
                    for (n in networks) {
                        try {
                            val lp = cm.getLinkProperties(n) ?: continue
                            for (la in lp.linkAddresses) add(la.address, la.prefixLength)
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return map.values.toList()
    }

    private fun extractLocation(text: String): String? {
        return Regex("(?i)LOCATION:\\s*(\\S+)").find(text)?.groupValues?.get(1)?.trim()
    }

    private fun multicastSearch(locations: MutableSet<String>, bindAddr: Inet4Address?, timeoutMs: Long) {
        val sock = DatagramSocket(null)
        try {
            if (bindAddr != null) sock.bind(InetSocketAddress(bindAddr, 0))
            else sock.bind(InetSocketAddress(0))
            sock.soTimeout = 300
            val data = MSEARCH.toByteArray(Charsets.US_ASCII)
            val group = InetAddress.getByName("239.255.255.250")
            sock.send(DatagramPacket(data, data.size, group, 1900))
            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    sock.receive(p)
                    val text = String(p.data, 0, p.length, Charsets.ISO_8859_1)
                    extractLocation(text)?.let { locations.add(it) }
                } catch (_: SocketTimeoutException) {
                }
            }
        } catch (_: Exception) {
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun subnetsToScan(nets: List<LocalNet>): List<Pair<String, Inet4Address?>> {
        val result = LinkedHashMap<String, Inet4Address?>()
        for (net in nets) {
            val host = net.addr.hostAddress ?: continue
            if (!(net.addr.isSiteLocalAddress || host.startsWith("192.168.") ||
                        host.startsWith("10.") || host.startsWith("172."))) continue
            val b = net.addr.address
            val prefix24 = "${b[0].toInt() and 0xff}.${b[1].toInt() and 0xff}.${b[2].toInt() and 0xff}"
            if (!result.containsKey(prefix24) && result.size < 4) result[prefix24] = net.addr
        }
        if (result.isEmpty()) {
            // Typical Android hotspot subnets if the interface list is hidden by the OS
            for (s in listOf("192.168.43", "192.168.42", "192.168.137", "192.168.0", "192.168.1")) {
                result[s] = null
                if (result.size >= 3) break
            }
        }
        return result.map { it.key to it.value }
    }

    private fun isPortOpen(ip: String, port: Int, timeoutMs: Int = 140): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun unicastSsdp(ip: String, bindAddr: Inet4Address?): String? {
        val sock = DatagramSocket(null)
        try {
            if (bindAddr != null) sock.bind(InetSocketAddress(bindAddr, 0))
            else sock.bind(InetSocketAddress(0))
            sock.soTimeout = 900
            val data = MSEARCH.toByteArray(Charsets.US_ASCII)
            sock.send(DatagramPacket(data, data.size, InetAddress.getByName(ip), 1900))
            val buf = ByteArray(4096)
            val deadline = System.currentTimeMillis() + 950
            while (System.currentTimeMillis() < deadline) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    sock.receive(p)
                    val loc = extractLocation(String(p.data, 0, p.length, Charsets.ISO_8859_1))
                    if (loc != null) return loc
                } catch (_: SocketTimeoutException) {
                    break
                }
            }
        } catch (_: Exception) {
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
        return null
    }

    private fun unicastSubnetScan(nets: List<LocalNet>, locations: MutableSet<String>) {
        val targets = subnetsToScan(nets)
        if (targets.isEmpty()) return
        val openHosts = Collections.synchronizedList(ArrayList<Pair<String, Inet4Address?>>())
        val pool = Executors.newFixedThreadPool(48)
        try {
            val futures = ArrayList<java.util.concurrent.Future<*>>()
            for ((prefix, bind) in targets) {
                for (i in 1..254) {
                    val ip = "$prefix.$i"
                    futures.add(pool.submit {
                        if (isPortOpen(ip, 7676) || isPortOpen(ip, 8080, 100)) {
                            openHosts.add(ip to bind)
                        }
                    })
                }
            }
            for (f in futures) {
                try { f.get(2500, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
            }
            if (openHosts.isEmpty()) return
            val probeFutures = ArrayList<java.util.concurrent.Future<*>>()
            for ((ip, bind) in openHosts) {
                probeFutures.add(pool.submit {
                    val loc = unicastSsdp(ip, bind)
                    if (loc != null) synchronized(locations) { locations.add(loc) }
                })
            }
            for (f in probeFutures) {
                try { f.get(1600, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
            }
        } catch (_: Exception) {
        } finally {
            try { pool.shutdownNow() } catch (_: Exception) {}
        }
    }

    private fun parseDescription(location: String): TvDevice? {
        val xml = http.newCall(Request.Builder().url(location).build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body?.string() ?: return null
        }
        val name = Regex("<friendlyName>([^<]+)").find(xml)?.groupValues?.get(1)?.trim()
            ?.let { unescapeXml(it) } ?: "Телевизор"
        val base = URL(location)
        val re = Regex("<serviceType>([^<]+)</serviceType>.*?<controlURL>([^<]+)</controlURL>", RegexOption.DOT_MATCHES_ALL)
        var control: String? = null
        var rendering: String? = null
        for (m in re.findAll(xml)) {
            val st = m.groupValues[1]
            val cu = unescapeXml(m.groupValues[2].trim())
            val resolved = when {
                cu.startsWith("http://") || cu.startsWith("https://") -> cu
                cu.startsWith("/") -> "${base.protocol}://${base.authority}$cu"
                else -> URL(base, cu).toString()
            }
            if (st.contains("AVTransport") && control == null) control = resolved
            if (st.contains("RenderingControl") && rendering == null) rendering = resolved
        }
        if (control == null) return null
        return TvDevice(name, base.host, control, rendering ?: "")
    }

    private const val RC_SVC = "urn:schemas-upnp-org:service:RenderingControl:1"

    private fun rcSoap(ctrl: String, action: String, body: String): Pair<Int, String> {
        val env = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:$action xmlns:u=\"$RC_SVC\">$body</u:$action></s:Body></s:Envelope>"
        val req = Request.Builder()
            .url(ctrl)
            .post(env.toRequestBody("text/xml; charset=\"utf-8\"".toMediaType()))
            .header("SOAPACTION", "\"$RC_SVC#$action\"")
            .build()
        http.newCall(req).execute().use { resp ->
            return resp.code to (resp.body?.string() ?: "")
        }
    }

    fun getVolume(ctrl: String): Int? {
        if (ctrl.isBlank()) return null
        val (code, body) = rcSoap(ctrl, "GetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel>")
        if (code >= 400) return null
        return Regex("<CurrentVolume>(\\d+)<").find(body)?.groupValues?.get(1)?.toIntOrNull()
    }

    fun setVolume(ctrl: String, volume: Int) {
        if (ctrl.isBlank()) throw UserException("Громкость недоступна: телевизор не найден.")
        val v = volume.coerceIn(0, 100)
        val (code, _) = rcSoap(
            ctrl, "SetVolume",
            "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$v</DesiredVolume>"
        )
        if (code >= 400) throw UserException("Не удалось изменить громкость.")
    }

    fun getMute(ctrl: String): Boolean? {
        if (ctrl.isBlank()) return null
        val (code, body) = rcSoap(ctrl, "GetMute", "<InstanceID>0</InstanceID><Channel>Master</Channel>")
        if (code >= 400) return null
        return when (Regex("<CurrentMute>(\\d+)<").find(body)?.groupValues?.get(1)) {
            "1" -> true
            "0" -> false
            else -> null
        }
    }

    fun setMute(ctrl: String, mute: Boolean) {
        if (ctrl.isBlank()) throw UserException("Звук недоступен: телевизор не найден.")
        val (code, _) = rcSoap(
            ctrl, "SetMute",
            "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredMute>${if (mute) 1 else 0}</DesiredMute>"
        )
        if (code >= 400) throw UserException("Не удалось переключить звук.")
    }

    private fun soapRaw(ctrl: String, action: String, body: String): Pair<Int, String> {
        val env = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:$action xmlns:u=\"$SVC\">$body</u:$action></s:Body></s:Envelope>"
        val req = Request.Builder()
            .url(ctrl)
            .post(env.toRequestBody("text/xml; charset=\"utf-8\"".toMediaType()))
            .header("SOAPACTION", "\"$SVC#$action\"")
            .build()
        http.newCall(req).execute().use { resp ->
            return resp.code to (resp.body?.string() ?: "")
        }
    }

    private fun xmlEscape(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun unescapeXml(s: String): String = s
        .replace("&apos;", "'")
        .replace("&quot;", "\"")
        .replace("&gt;", ">")
        .replace("&lt;", "<")
        .replace("&amp;", "&")

    private fun didl(uri: String, title: String, size: Long): String {
        var resAttr = " protocolInfo=\"http-get:*:video/mp4:$DLNA_FLAGS\""
        if (size > 0) resAttr += " size=\"$size\""
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
            "<dc:title>${xmlEscape(title)}</dc:title>" +
            "<upnp:class>object.item.videoItem.movie</upnp:class>" +
            "<res$resAttr>${xmlEscape(uri)}</res></item></DIDL-Lite>"
    }

    fun stop(ctrl: String): Int {
        val (code, _) = soapRaw(ctrl, "Stop", "<InstanceID>0</InstanceID>")
        return code
    }

    fun pause(ctrl: String) {
        val (code, _) = soapRaw(ctrl, "Pause", "<InstanceID>0</InstanceID>")
        if (code >= 400) throw UserException("Телевизор не поставил видео на паузу.")
    }

    fun play(ctrl: String) {
        val (code, _) = soapRaw(ctrl, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>")
        if (code >= 400) throw UserException("Телевизор не запустил воспроизведение.")
    }

    fun seek(ctrl: String, time: String) {
        val (code, _) = soapRaw(
            ctrl, "Seek",
            "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>${xmlEscape(time)}</Target>"
        )
        if (code >= 400) throw UserException("Не удалось перемотать видео.")
    }

    fun setUriOnly(ctrl: String, uri: String, title: String, size: Long) {
        runCatching { stop(ctrl) }
        val meta = didl(uri, title, size)
        val body = "<InstanceID>0</InstanceID>" +
            "<CurrentURI>${xmlEscape(uri)}</CurrentURI>" +
            "<CurrentURIMetaData>${xmlEscape(meta)}</CurrentURIMetaData>"
        val (code, _) = soapRaw(ctrl, "SetAVTransportURI", body)
        if (code >= 400) throw UserException("Телевизор отклонил видео (код $code).")
    }

    fun setAvTransportUri(ctrl: String, uri: String, title: String, size: Long) {
        setUriOnly(ctrl, uri, title, size)
        play(ctrl)
    }

    fun getState(ctrl: String): TvPlayback {
        val (_, info) = soapRaw(ctrl, "GetTransportInfo", "<InstanceID>0</InstanceID>")
        val (_, posInfo) = soapRaw(ctrl, "GetPositionInfo", "<InstanceID>0</InstanceID>")
        val state = Regex("<CurrentTransportState>([^<]*)<").find(info)?.groupValues?.get(1) ?: "?"
        val pos = Regex("<RelTime>([^<]*)<").find(posInfo)?.groupValues?.get(1) ?: "?"
        val dur = Regex("<TrackDuration>([^<]*)<").find(posInfo)?.groupValues?.get(1) ?: "?"
        return TvPlayback(state, pos, dur)
    }

    fun waitForPlaying(ctrl: String, timeoutSeconds: Int = 20): Boolean {
        for (i in 0 until timeoutSeconds) {
            Thread.sleep(1000)
            val st = try { getState(ctrl) } catch (_: Exception) { continue }
            when (st.state) {
                "PLAYING" -> return true
                "PAUSED_PLAYBACK" -> {
                    try { play(ctrl) } catch (_: Exception) {}
                }
            }
        }
        return try { getState(ctrl).state == "PLAYING" } catch (_: Exception) { false }
    }

    fun timeToSeconds(t: String): Int {
        val parts = t.trim().split(":").mapNotNull { it.toIntOrNull() }
        return when (parts.size) {
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            2 -> parts[0] * 60 + parts[1]
            1 -> parts[0]
            else -> 0
        }
    }
}
