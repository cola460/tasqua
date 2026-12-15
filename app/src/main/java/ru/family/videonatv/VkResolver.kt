package ru.family.videonatv

import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.nio.charset.Charset

data class RemoteVideo(
    val title: String,
    val url: String,
    val headers: Map<String, String>,
    val durationSeconds: Int
)

object VkResolver {
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36"

    fun extractVideoId(link: String): String? {
        val s = link.trim()
        if (Regex("^-?\\d+_\\d+$").matches(s)) return s
        Regex("(?:video|clip)(-?\\d+_\\d+)").find(s)?.let { return it.groupValues[1] }
        if (s.contains("video_ext.php")) {
            val oid = Regex("[?&]oid=(-?\\d+)").find(s)?.groupValues?.get(1)
            val id = Regex("[?&]id=(\\d+)").find(s)?.groupValues?.get(1)
            if (oid != null && id != null) return "${oid}_${id}"
        }
        return null
    }

    fun resolve(link: String): RemoteVideo {
        val videoId = extractVideoId(link) ?: throw UserException(
            "Это не похоже на ссылку на видео ВКонтакте. Скопируйте ссылку на видео и нажмите «Вставить»."
        )
        val form = FormBody.Builder()
            .add("act", "show")
            .add("al", "1")
            .add("video", videoId)
            .build()
        val req = Request.Builder()
            .url("https://vk.com/al_video.php")
            .post(form)
            .header("Referer", "https://vk.com/al_video.php")
            .header("X-Requested-With", "XMLHttpRequest")
            .header("User-Agent", UA)
            .header("Accept", "*/*")
            .header("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8")
            .build()
        Net.client.newCall(req).execute().use { resp ->
            if (resp.code == 429) {
                throw UserException("ВКонтакте временно ограничил запросы. Попробуйте через минуту.")
            }
            if (!resp.isSuccessful) {
                throw UserException("Не удалось открыть ссылку ВКонтакте (код ${resp.code}).")
            }
            val bytes = resp.body?.bytes() ?: throw UserException("Пустой ответ от ВКонтакте.")
            val ct = resp.header("Content-Type") ?: ""
            val cs = Regex("charset=([\\w-]+)", RegexOption.IGNORE_CASE).find(ct)?.groupValues?.get(1)
            val charset = try {
                if (cs != null) Charset.forName(cs) else Charset.forName("windows-1251")
            } catch (_: Exception) {
                Charset.forName("windows-1251")
            }
            val text = String(bytes, charset)
            val root = try { JSONObject(text) } catch (e: JSONException) {
                throw UserException("ВКонтакте вернул неожиданный ответ. Попробуйте ещё раз.")
            }
            val payload = root.optJSONArray("payload")
                ?: throw UserException("Не удалось разобрать ответ ВКонтакте.")
            val code = payload.optInt(0, -1)
            val data = payload.optJSONArray(1)
                ?: throw UserException("Не удалось разобрать ответ ВКонтакте.")
            if (code != 0) {
                if (code == 3) {
                    throw UserException("Это видео доступно только после входа в аккаунт ВКонтакте.")
                }
                var msg = ""
                for (i in 0 until data.length()) {
                    val str = data.optString(i, "")
                    if (str.isNotBlank() && !str.startsWith("<")) { msg = str; break }
                }
                msg = msg.replace(Regex("<[^>]+>"), "").trim()
                if (msg.isBlank()) msg = "Видео недоступно или удалено."
                throw UserException("ВКонтакте не отдал видео: $msg")
            }
            var opts: JSONObject? = null
            for (i in 0 until data.length()) {
                val o = data.optJSONObject(i)
                if (o != null && o.has("player")) { opts = o; break }
            }
            if (opts == null) opts = data.optJSONObject(data.length() - 1)
            val player = opts?.optJSONObject("player")
            val params = player?.optJSONArray("params")?.optJSONObject(0)
                ?: throw UserException("Видео недоступно или удалено.")
            val mv = opts.optJSONObject("mvData")
            val title = params.optString("md_title", "").ifBlank { mv?.optString("title", "").orEmpty() }
                .ifBlank { "Видео ВКонтакте" }
            val duration = params.optInt("duration", mv?.optInt("duration", 0) ?: 0)

            val preferred = listOf(
                "url720", "url1080", "url480", "url360", "url240", "url144",
                "extra_data", "live_mp4", "postlive_mp4"
            )
            var chosen: String? = null
            for (k in preferred) {
                val u = params.optString(k, "")
                if (u.startsWith("http") || u.startsWith("//")) { chosen = u; break }
            }
            if (chosen == null) {
                val keys = params.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k.startsWith("url") || k.startsWith("cache")) {
                        val u = params.optString(k, "")
                        if (u.startsWith("http") || u.startsWith("//")) { chosen = u; break }
                    }
                }
            }
            if (chosen == null) {
                throw UserException("У этого видео нет потока, который можно показать на телевизоре.")
            }
            val url = if (chosen.startsWith("//")) "https:$chosen" else chosen
            val headers = mapOf(
                "User-Agent" to UA,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "ru-RU,ru;q=0.9,en;q=0.8",
                "Referer" to "https://vk.com/",
                "Sec-Fetch-Mode" to "navigate"
            )
            return RemoteVideo(title, url, headers, duration)
        }
    }
}
