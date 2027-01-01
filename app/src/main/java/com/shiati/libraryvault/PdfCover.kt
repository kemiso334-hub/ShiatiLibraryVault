package com.shiati.libraryvault

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Renders the first page of a PDF (local path, file:// or content://) to a
 * cover thumbnail, cached in memory (bounded by bytes) and on disk.
 */
object PdfCover {
    private const val MAX_WIDTH = 360
    private const val MAX_HEIGHT = 500

    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    fun init(context: Context) {
        // الكاش القديم كان يخلط أغلفة الكتب العربية
        val old = File(context.applicationContext.cacheDir, "thumbs")
        Thread { old.deleteRecursively() }.start()
    }

    /** Call from a background thread. Null if the file cannot be rendered. */
    fun cover(path: String, context: Context): Bitmap? {
        if (path.isEmpty()) return null
        return try {
            val uri = if (path.startsWith("content://") || path.startsWith("file://")) Uri.parse(path)
                      else Uri.fromFile(File(path))
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
            pfd.use {
                val modified = if (uri.scheme == "file") File(uri.path.orEmpty()).lastModified() else 0L
                val key = sha256("$path|${it.statSize}|$modified")
                cache.get(key)?.let { hit -> return hit }

                val file = File(File(context.cacheDir, "thumbs2").apply { mkdirs() }, "$key.jpg")
                val bitmap = (if (file.exists()) BitmapFactory.decodeFile(file.path) else null)
                    ?: render(PdfRenderer(it))?.also { bmp ->
                        FileOutputStream(file).use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 80, out) }
                    }
                if (bitmap != null) cache.put(key, bitmap)
                bitmap
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun render(renderer: PdfRenderer): Bitmap? {
        renderer.use { r ->
            if (r.pageCount <= 0) return null
            r.openPage(0).use { page ->
                // الحفاظ على أبعاد الصفحة
                val scale = minOf(MAX_WIDTH.toFloat() / page.width, MAX_HEIGHT.toFloat() / page.height)
                val bmp = Bitmap.createBitmap(
                    (page.width * scale).toInt().coerceAtLeast(1),
                    (page.height * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888
                )
                bmp.eraseColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                return bmp
            }
        }
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }
}
