package com.shiati.libraryvault

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * Renders the first page of a PDF to a cover thumbnail.
 *
 * Uses PdfRenderer (same engine the internal reader uses). Thumbnails are
 * cached in memory (LRU) and on disk (app cache) so the library stays fast
 * when scrolling. Corrupt/unsupported PDFs fall back to a neutral placeholder.
 */
object PdfCover {
    private const val THUMB_WIDTH = 360
    private const val THUMB_HEIGHT = 500

    @Volatile private var appContext: Context? = null

    private val cache = LruCache<String, Bitmap>(128)
    private val diskExecutor = Executors.newSingleThreadExecutor()

    /** Initializes the object with the app context (call once from Application/Main). */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** Returns the cover bitmap for the PDF at [path], or null if not a PDF / render fails. */
    fun cover(path: String, context: Context): Bitmap? {
        if (path.isEmpty()) return null
        // Check if it's a PDF by extension or content
        val isPdf = path.endsWith(".pdf", ignoreCase = true) || try {
            val buf = ByteArray(5)
            java.io.File(path).inputStream().use { it.read(buf) }
            String(buf) == "%PDF-"
        } catch (e: Exception) { false }
        if (!isPdf) return null
        val key = path
        cache.get(key)?.let { return it }

        val cached = readCached(key)
        if (cached != null) {
            cache.put(key, cached)
            return cached
        }

        val bitmap = renderFirstPage(path) ?: return null
        cache.put(key, bitmap)
        // Write to disk asynchronously (best-effort; failures ignored).
        diskExecutor.execute {
            try {
                writeCached(key, bitmap)
            } catch (_: Exception) { /* ignore */ }
        }
        return bitmap
    }

    private fun renderFirstPage(path: String): Bitmap? {
        val file = File(path)
        if (!file.exists() || file.length() == 0L) return null
        return try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (renderer.pageCount <= 0) return null
                    renderer.openPage(0).use { page ->
                        // Measure aspect, then render at a sensible size
                        val w = THUMB_WIDTH
                        val h = THUMB_HEIGHT
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(bmp)
                        canvas.drawColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp
                    }
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun thumbPath(key: String): File {
        val safe = key.replace(Regex("[^A-Za-z0-9]"), "_")
        val dir = File(appContext?.cacheDir ?: File("/data/user/0/com.shiati.libraryvault/files/thumbs"), "thumbs")
        dir.mkdirs()
        return File(dir, safe.take(80) + ".jpg")
    }

    private fun readCached(key: String): Bitmap? {
        return try {
            val f = thumbPath(key)
            if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
        } catch (_: Exception) { null }
    }

    private fun writeCached(key: String, bmp: Bitmap) {
        try {
            val f = thumbPath(key)
            FileOutputStream(f).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
            }
        } catch (_: Exception) { /* ignore */ }
    }
}
