package com.cndrih.oreshnik.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Tiny dependency-free website icon (favicon) loader used next to web search steps and sources.
 *
 * Icons are fetched by host name only (never the full page URL) from a public favicon service, cached in memory and
 * on disk (cacheDir/favicons), and de-duplicated so many rows for the same site cause a single request.
 * A view keeps showing its placeholder when the icon cannot be loaded (offline, blocked, unknown host).
 */
object FaviconLoader {
    private val memory = LruCache<String, Bitmap>(96)

    /** Release disposable bitmap entries when Android reports memory pressure. */
    fun clearMemoryCache() { memory.evictAll() }
    private val failed = HashSet<String>()
    private val waiting = HashMap<String, MutableList<(Bitmap?) -> Unit>>()
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(3)
    private val hostRe = Regex("^[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?$")
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS)
        .build()

    /** Host of a URL ("https://www.example.com/a" -> "www.example.com"), or null when it has none. */
    fun hostOf(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val host = runCatching { Uri.parse(withScheme).host }.getOrNull()?.lowercase() ?: return null
        return host.removePrefix("www.").takeIf { hostRe.matches(it) && it.contains('.') }
    }

    /** Shows the icon for [host] in [target]. The caller sets the placeholder; it is replaced only if the icon loads. */
    fun load(host: String, target: ImageView) {
        target.tag = host
        memory.get(host)?.let { show(target, host, it); return }
        if (host in failed) return
        val appContext = target.context.applicationContext
        val first = waiting[host] == null
        waiting.getOrPut(host) { mutableListOf() }.add { bitmap -> bitmap?.let { show(target, host, it) } }
        if (!first) return
        pool.execute {
            val bitmap = readDisk(appContext, host) ?: download(host)?.also { writeDisk(appContext, host, it) }
            main.post {
                if (bitmap != null) memory.put(host, bitmap) else failed.add(host)
                waiting.remove(host)?.forEach { it(bitmap) }
            }
        }
    }

    private fun show(target: ImageView, host: String, bitmap: Bitmap) {
        // Rows can be reused; only paint the icon if the view still wants this host.
        if (target.tag == host) {
            target.imageTintList = null
            target.setImageBitmap(bitmap)
        }
    }

    private fun cacheFile(context: Context, host: String) = File(File(context.cacheDir, "favicons").apply { mkdirs() }, "$host.png")

    private fun readDisk(context: Context, host: String): Bitmap? = runCatching {
        val file = cacheFile(context, host)
        if (file.exists() && System.currentTimeMillis() - file.lastModified() < 14L * 24 * 3600 * 1000) BitmapFactory.decodeFile(file.path) else null
    }.getOrNull()

    private fun writeDisk(context: Context, host: String, bitmap: Bitmap) {
        runCatching { cacheFile(context, host).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }

    private fun download(host: String): Bitmap? {
        val sources = listOf(
            "https://www.google.com/s2/favicons?domain=$host&sz=64",
            "https://icons.duckduckgo.com/ip3/$host.ico"
        )
        for (url in sources) {
            val bitmap = runCatching {
                http.newCall(Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android 14)").build()).execute().use { r ->
                    if (!r.isSuccessful) return@use null
                    val bytes = r.body?.bytes()?.takeIf { it.isNotEmpty() && it.size < 200_000 } ?: return@use null
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
            }.getOrNull()
            if (bitmap != null && bitmap.width >= 8) return bitmap
        }
        return null
    }
}
