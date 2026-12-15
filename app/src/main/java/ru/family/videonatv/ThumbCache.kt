package ru.family.videonatv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

object ThumbCache {
    private val mem = object : LruCache<String, Bitmap>(12 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    @Volatile private var client: OkHttpClient? = null
    private val semaphore = Semaphore(4)

    private fun client(ctx: Context): OkHttpClient {
        client?.let { return it }
        synchronized(this) {
            client?.let { return it }
            val c = OkHttpClient.Builder()
                .cache(Cache(File(ctx.applicationContext.cacheDir, "thumbs"), 24L * 1024 * 1024))
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
            client = c
            return c
        }
    }

    fun load(ctx: Context, url: String): Bitmap? {
        if (url.isBlank()) return null
        mem.get(url)?.let { return it }
        semaphore.acquireUninterruptibly()
        try {
            mem.get(url)?.let { return it }
            val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
            client(ctx).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                val reqW = 320
                val reqH = 200
                while (bounds.outWidth / (sample * 2) >= reqW && bounds.outHeight / (sample * 2) >= reqH) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
                mem.put(url, bmp)
                return bmp
            }
        } catch (_: Exception) {
            return null
        } finally {
            semaphore.release()
        }
    }
}
