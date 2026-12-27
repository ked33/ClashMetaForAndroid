package com.github.kr328.clash.design.proxy

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import android.util.Xml
import android.widget.ImageView
import androidx.core.graphics.PathParser
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import com.github.kr328.clash.core.model.DashboardQuery
import com.github.kr328.clash.core.model.DashboardResult
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Only visible group icons are requested. Never retain raw URLs, data URIs or full-size images. */
internal class DashboardIcons(
    private val scope: CoroutineScope,
    private val query: suspend (DashboardQuery) -> DashboardResult,
    private val tint: Int,
) {
    private val slots = Semaphore(2)
    private val cache = object : LruCache<String, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val jobs = mutableSetOf<Job>()

    fun load(view: ImageView, name: String): Job {
        val size = view.context.dp(40).coerceIn(1, 192)
        val job = scope.launch(Dispatchers.Main) {
            try {
                val bitmap = cache.get(name) ?: slots.withPermit {
                    val value = query(DashboardQuery("icon", name)).icon
                    withContext(Dispatchers.IO) { decode(value, size) }?.also { cache.put(name, it) }
                }
                if (isActive) view.setImageBitmap(bitmap)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // An unsupported or unavailable icon must not break the group.
                view.setImageDrawable(null)
            } finally {
                jobs.remove(coroutineContext.job)
            }
        }
        jobs.add(job)
        return job
    }

    fun stop(clear: Boolean = false) {
        jobs.toList().forEach { it.cancel() }
        jobs.clear()
        if (clear) cache.evictAll()
    }

    private suspend fun decode(value: String, size: Int): Bitmap? {
        val bytes = when {
            value.startsWith("data:image/") && value.contains(',') -> {
                val data = value.substringAfter(',')
                if (value.substringBefore(',').endsWith(";base64")) Base64.decode(data, Base64.DEFAULT)
                else Uri.decode(data).toByteArray()
            }
            value.startsWith("https://") -> download(URL(value))
            else -> return null
        }
        val opts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            inSampleSize = 1
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val side = maxOf(opts.outHeight, opts.outWidth)
        if (side <= 0) return vector(bytes, size)
        if (side > 8192) return null
        while (side / opts.inSampleSize > size * 2) opts.inSampleSize *= 2
        opts.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private suspend fun download(url: URL): ByteArray {
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 4000
            connection.readTimeout = 4000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            require(connection.responseCode == 200 && connection.contentLength <= 262144)
            return connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(output.size() + n <= 262144)
                    output.write(buffer, 0, n)
                }
                output.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }

    // Render plain SVG path icons without a WebView or external resource resolution.
    private fun vector(data: ByteArray, size: Int): Bitmap? {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(data.inputStream(), "UTF-8")
        if (parser.nextTag() != XmlPullParser.START_TAG || parser.name != "svg") return null
        val box = parser.getAttributeValue(null, "viewBox")?.trim()
            ?.split(Regex("[,\\s]+"))?.map { it.toFloat() } ?: return null
        require(box.size == 4 && box.all { it.isFinite() } && box[2] > 0 && box[3] > 0)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val scale = size / maxOf(box[2], box[3])
        canvas.translate((size - box[2] * scale) / 2, (size - box[3] * scale) / 2)
        canvas.scale(scale, scale)
        canvas.translate(-box[0], -box[1])
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        var paths = 0
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG || parser.name != "path") continue
            val path = parser.getAttributeValue(null, "d") ?: continue
            paths++
            require(path.length <= 32768 && paths <= 128)
            val fill = parser.getAttributeValue(null, "fill")
            if (fill == "none") continue
            paint.color = if (fill?.startsWith("#") == true) Color.parseColor(fill) else tint
            PathParser.createPathFromPathData(path)?.let { canvas.drawPath(it, paint) }
        }
        return bitmap.takeIf { paths > 0 }
    }
}
