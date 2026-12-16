package ru.family.videonatv

import okhttp3.Headers
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class ProxyServer(
    private val remoteUrl: String,
    private val remoteHeaders: Map<String, String>,
    private val port: Int = 8765,
    private val path: String = "/video.mp4",
    private val allowedIp: String? = null
) {
    @Volatile private var running = false
    @Volatile var totalSize: Long = 0L
        private set
    private var serverSocket: ServerSocket? = null

    fun probe() {
        val hb = Headers.Builder()
        remoteHeaders.forEach { (k, v) -> if (!k.equals("Range", true)) hb.add(k, v) }
        hb.add("Range", "bytes=0-1")
        val req = Request.Builder().url(remoteUrl).headers(hb.build()).build()
        Net.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw UserException("Сервер ВКонтакте не отдал видео (код ${resp.code}).")
            }
            val cr = resp.header("Content-Range") ?: ""
            if (cr.contains("/")) {
                totalSize = cr.substringAfterLast("/").toLongOrNull() ?: 0L
            } else {
                totalSize = resp.header("Content-Length")?.toLongOrNull() ?: 0L
            }
            if (totalSize <= 0L) throw UserException("Не удалось определить размер видео.")
        }
    }

    fun start() {
        if (running) return
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", port))
        } catch (e: Exception) {
            try { ss.close() } catch (_: Exception) {}
            throw e
        }
        serverSocket = ss
        running = true
        thread(name = "ProxyAccept", isDaemon = true) {
            while (running && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    thread(name = "ProxyClient", isDaemon = true) { handleClient(client) }
                } catch (_: Exception) {
                    if (!running || ss.isClosed) break
                }
            }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    fun isRunning(): Boolean = running

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                if (out.size() == 0) return null
                return out.toString("ISO-8859-1")
            }
            if (b == '\n'.code) {
                return out.toString("ISO-8859-1").trimEnd('\r')
            }
            out.write(b)
            if (out.size() > 16384) return out.toString("ISO-8859-1")
        }
    }

    private fun allowed(sock: Socket): Boolean {
        val ip = sock.inetAddress?.hostAddress ?: return false
        if (ip == "127.0.0.1" || ip == "::1") return true
        if (!allowedIp.isNullOrBlank()) return ip == allowedIp
        return true
    }

    private fun handleClient(sock: Socket) {
        try {
            if (!allowed(sock)) return
            sock.soTimeout = 15000
            val inp = sock.getInputStream()
            val out = sock.getOutputStream()
            val requestLine = readLine(inp) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val reqPath = parts[1].substringBefore("?")
            if (reqPath != path) {
                out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(inp) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }
            if (method == "HEAD") {
                val head = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: video/mp4\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "Content-Length: $totalSize\r\n" +
                    "transferMode.dlna.org: Streaming\r\n" +
                    "contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(head.toByteArray(Charsets.ISO_8859_1))
                out.flush()
                return
            }
            if (method != "GET") {
                out.write("HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }
            val range = headers["range"]
            val hb = Headers.Builder()
            remoteHeaders.forEach { (k, v) -> if (!k.equals("Range", true)) hb.add(k, v) }
            if (!range.isNullOrBlank()) hb.add("Range", range)
            val req = Request.Builder().url(remoteUrl).headers(hb.build()).build()
            val call = Net.client.newCall(req)
            var resp: okhttp3.Response? = null
            try {
                resp = call.execute()
                val code = resp.code
                val body = resp.body
                if (!resp.isSuccessful || body == null) {
                    out.write("HTTP/1.1 ${code} Error\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val status = if (code == 206) 206 else 200
                val sb = StringBuilder()
                sb.append("HTTP/1.1 ").append(status).append(if (status == 206) " Partial Content" else " OK").append("\r\n")
                sb.append("Content-Type: video/mp4\r\n")
                sb.append("Accept-Ranges: bytes\r\n")
                resp.header("Content-Length")?.let { sb.append("Content-Length: ").append(it).append("\r\n") }
                resp.header("Content-Range")?.let { sb.append("Content-Range: ").append(it).append("\r\n") }
                sb.append("transferMode.dlna.org: Streaming\r\n")
                sb.append("contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n")
                sb.append("Connection: close\r\n\r\n")
                out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                out.flush()
                body.byteStream().use { ins ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            } catch (_: Exception) {
                try { call.cancel() } catch (_: Exception) {}
            } finally {
                try { resp?.close() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }
}

fun localIpFor(tvIp: String): String {
    try {
        Socket().use { s ->
            s.connect(InetSocketAddress(tvIp, 7676), 1500)
            val ip = s.localAddress?.hostAddress
            if (!ip.isNullOrBlank()) return ip
        }
    } catch (_: Exception) {
    }
    try {
        val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
        for (iface in ifaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in iface.inetAddresses) {
                if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                    val ip = addr.hostAddress ?: continue
                    if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) return ip
                }
            }
        }
    } catch (_: Exception) {
    }
    return "127.0.0.1"
}
