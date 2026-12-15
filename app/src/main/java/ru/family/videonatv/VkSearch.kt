package ru.family.videonatv

import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

data class VkSearchResult(
    val videoId: String,
    val title: String,
    val owner: String,
    val durationSeconds: Int,
    val width: Int,
    val height: Int,
    val thumbUrl: String,
    val views: Long = 0
) {
    val quality: String
        get() = when {
            width >= 3000 -> "4K"
            width >= 1800 -> "1080p"
            width >= 1200 -> "720p"
            width >= 800 -> "480p"
            width >= 600 -> "360p"
            width > 0 -> "${width}p"
            else -> ""
        }
}

object VkSearch {
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36"
    private const val CLIENT_SECRET = "o557NLIkAErNhakXrQ7A"
    private const val CLIENT_ID = "52461373"

    @Volatile private var cachedToken: String? = null
    @Volatile private var tokenExpiresAt: Long = 0L

    private fun getToken(force: Boolean = false): String {
        val now = System.currentTimeMillis() / 1000
        val cur = cachedToken
        if (!force && cur != null && tokenExpiresAt > now + 60) return cur
        val form = FormBody.Builder()
            .add("client_secret", CLIENT_SECRET)
            .add("client_id", CLIENT_ID)
            .add("scopes", "audio_anonymous,video_anonymous,photos_anonymous,profile_anonymous")
            .add("isApiOauthAnonymEnabled", "false")
            .add("version", "1")
            .add("app_id", "6287487")
            .build()
        val req = Request.Builder()
            .url("https://login.vk.ru/?act=get_anonym_token")
            .post(form)
            .header("User-Agent", UA)
            .header("Origin", "https://vkvideo.ru")
            .header("Referer", "https://vkvideo.ru/")
            .header("Accept", "*/*")
            .build()
        Net.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw UserException("Не удалось подключиться к ВКонтакте (код ${resp.code}).")
            }
            val text = resp.body?.string().orEmpty()
            val root = try { JSONObject(text) } catch (_: Exception) {
                throw UserException("ВКонтакте вернул неожиданный ответ.")
            }
            val data = root.optJSONObject("data")
                ?: throw UserException("ВКонтакте не выдал доступ для поиска.")
            val token = data.optString("access_token", "")
            if (token.isBlank()) throw UserException("ВКонтакте не выдал доступ для поиска.")
            cachedToken = token
            tokenExpiresAt = data.optLong("expires", now + 3600)
            return token
        }
    }

    private fun requestSearch(token: String, query: String): JSONObject {
        val form = FormBody.Builder()
            .add("screen_ref", "search_video_service")
            .add("input_method", "typed")
            .add("q", query)
            .add("access_token", token)
            .build()
        val req = Request.Builder()
            .url("https://api.vkvideo.ru/method/catalog.getVideoSearchWeb2?v=5.291&client_id=$CLIENT_ID&vk_platform=vkvideo")
            .post(form)
            .header("User-Agent", UA)
            .header("Origin", "https://vkvideo.ru")
            .header("Referer", "https://vkvideo.ru/")
            .header("Accept", "*/*")
            .build()
        Net.client.newCall(req).execute().use { resp ->
            if (resp.code == 429) {
                throw UserException("ВКонтакте временно ограничил запросы. Попробуйте через минуту.")
            }
            if (!resp.isSuccessful) {
                throw UserException("Поиск не сработал (код ${resp.code}).")
            }
            val text = resp.body?.string().orEmpty()
            return try { JSONObject(text) } catch (_: Exception) {
                throw UserException("ВКонтакте вернул неожиданный ответ.")
            }
        }
    }

    fun search(query: String): List<VkSearchResult> {
        val q = query.trim()
        if (q.isBlank()) throw UserException("Введите название фильма.")
        var root: JSONObject? = null
        var attempt = 0
        while (attempt < 2) {
            val token = getToken(force = attempt > 0)
            val obj = requestSearch(token, q)
            val err = obj.optJSONObject("error")
            if (err != null) {
                val code = err.optInt("error_code", 0)
                if (code == 15 && attempt == 0) {
                    attempt++
                    continue
                }
                val msg = err.optString("error_msg", "ошибка")
                throw UserException("Поиск ВКонтакте не сработал: $msg")
            }
            root = obj
            break
        }
        val resp = root?.optJSONObject("response")
            ?: throw UserException("Поиск ничего не вернул. Попробуйте ещё раз.")
        val groups = HashMap<Long, String>()
        resp.optJSONArray("groups")?.let { arr ->
            for (i in 0 until arr.length()) {
                val g = arr.optJSONObject(i) ?: continue
                groups[g.optLong("id", 0)] = g.optString("name", "")
            }
        }
        val out = ArrayList<VkSearchResult>()
        val seen = HashSet<String>()
        val arr = resp.optJSONArray("catalog_videos") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val v = item.optJSONObject("video") ?: continue
            val owner = v.optLong("owner_id", 0L)
            val id = v.optLong("id", 0L)
            if (id == 0L) continue
            val vid = "${owner}_${id}"
            if (!seen.add(vid)) continue
            val w = v.optInt("width", 0)
            val h = v.optInt("height", 0)
            val dur = v.optInt("duration", 0)
            if (h > w && h > 0 && dur < 120) continue
            val title = v.optString("title", "").replace(Regex("\\s+"), " ").trim()
                .ifBlank { "Без названия" }
            val ownerName = groups[abs(owner)] ?: ""
            val thumb = pickThumb(v)
            out.add(
                VkSearchResult(
                    videoId = vid, title = title, owner = ownerName,
                    durationSeconds = dur, width = w, height = h, thumbUrl = thumb,
                    views = v.optLong("views", 0L)
                )
            )
        }
        return out
    }

    private fun pickThumb(v: JSONObject): String {
        fun bestFrom(arr: JSONArray?): String {
            if (arr == null) return ""
            var bestUrl = ""
            var bestScore = Int.MAX_VALUE
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url", "")
                if (url.isBlank()) continue
                val w = o.optInt("width", 0)
                val h = o.optInt("height", 0)
                if (w > 0 && h > w) continue
                val score = if (w in 280..640) abs(w - 480) else 1000 + abs(w - 480)
                if (score < bestScore) {
                    bestScore = score
                    bestUrl = url
                }
            }
            return bestUrl
        }
        val fromImage = bestFrom(v.optJSONArray("image"))
        if (fromImage.isNotBlank()) return fromImage
        return bestFrom(v.optJSONArray("first_frame"))
    }
}
