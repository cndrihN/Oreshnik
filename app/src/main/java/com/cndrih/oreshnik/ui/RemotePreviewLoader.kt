package com.cndrih.oreshnik.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Bounded, asynchronous image preview loader for untrusted web search result URLs. */
object RemotePreviewLoader {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val MAX_SIDE = 960
    private val main = Handler(Looper.getMainLooper())
    private val workers = Executors.newFixedThreadPool(2)
    private val memory = LruCache<String, Bitmap>(24)

    /** Release disposable remote-preview bitmaps when Android reports memory pressure. */
    fun clearMemoryCache() { memory.evictAll() }

    private fun blocked(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isSiteLocalAddress ||
            address.isLinkLocalAddress || address.isMulticastAddress) return true
        val bytes = address.address
        if (bytes.size == 4) {
            val a = bytes[0].toInt() and 255
            val b = bytes[1].toInt() and 255
            val c = bytes[2].toInt() and 255
            if (a == 0 || a == 10 || a == 127 || a >= 240) return true
            if (a == 100 && b in 64..127) return true
            if (a == 169 && b == 254) return true
            if (a == 172 && b in 16..31) return true
            if (a == 192 && b == 168) return true
            if (a == 192 && b == 0 && c == 0) return true
            if (a == 198 && b in 18..19) return true
        } else if (bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc) return true
        return false
    }

    private val publicDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val resolved = Dns.SYSTEM.lookup(hostname)
            if (resolved.isEmpty() || resolved.any(::blocked)) {
                throw UnknownHostException("Preview host resolves to a private or local address")
            }
            return resolved
        }
    }

    private val guard = Interceptor { chain ->
        val address = chain.connection()?.socket()?.inetAddress
        if (address != null && blocked(address)) throw IOException("Blocked private preview host")
        chain.proceed(chain.request())
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .dns(publicDns)
        .addNetworkInterceptor(guard)
        .followRedirects(true)
        .build()

    fun load(url: String, target: ImageView) {
        val parsed = url.toHttpUrlOrNull()
        if (parsed == null || parsed.scheme != "https" && parsed.scheme != "http") return
        val key = parsed.toString()
        target.tag = key
        memory.get(key)?.let {
            if (target.tag == key) target.setImageBitmap(it)
            return
        }
        workers.execute {
            val bitmap = runCatching { download(key) }.getOrNull()
            if (bitmap != null) memory.put(key, bitmap)
            main.post {
                if (target.tag == key && bitmap != null) {
                    target.setImageBitmap(bitmap)
                }
            }
        }
    }

    private fun download(url: String): Bitmap? {
        return client.newCall(
            Request.Builder()
                .url(url)
                .header("User-Agent", "Oreshnik-Android-Media-Preview/1.0")
                .header("Accept", "image/avif,image/webp,image/png,image/jpeg,image/*;q=0.8")
                .build()
        ).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body ?: return null
            if (body.contentLength() > MAX_BYTES) return null
            val output = ByteArrayOutputStream()
            body.byteStream().use { input ->
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_BYTES) return null
                    output.write(buffer, 0, count)
                }
            }
            val bytes = output.toByteArray()
            if (bytes.isEmpty()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
            BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 }
            )
        }
    }
}
