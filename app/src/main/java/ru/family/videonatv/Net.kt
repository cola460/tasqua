package ru.family.videonatv

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.util.Collections
import java.util.concurrent.TimeUnit

object Net {
    private val cookies = Collections.synchronizedMap(HashMap<String, MutableList<Cookie>>())

    private val jar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookiesList: List<Cookie>) {
            synchronized(cookies) {
                val list = cookies.getOrPut(url.host) { mutableListOf() }
                for (c in cookiesList) {
                    list.removeAll { it.name == c.name }
                    list.add(c)
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            synchronized(cookies) {
                val now = System.currentTimeMillis()
                return cookies[url.host]?.filter { it.expiresAt > now } ?: emptyList()
            }
        }
    }

    val client: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(jar)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
}
