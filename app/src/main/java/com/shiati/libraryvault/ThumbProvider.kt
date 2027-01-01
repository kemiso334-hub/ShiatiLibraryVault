package com.shiati.libraryvault

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Cover thumbnail generation for non-PDF books:
 * - Office formats (DOC/DOCX/XLS/XLSX/PPT/PPTX/ODT/ODS/ODP): a
 *   type placeholder card (same approach as the Shiati Doc file list).
 * - TXT/MD/RTF/CSV/HTML: a text preview rendered from the first lines.
 * - Other/unreadable: null (the caller shows a type icon).
 *
 * Thumbnails are cached (office thumbnails by extension, text previews
 * by file path) so recycling rows does not regenerate them.
 */
object ThumbProvider {

    private val officeCache = ConcurrentHashMap<String, Bitmap>()

    private val textCache = android.util.LruCache<String, Bitmap>(40)

    fun officeThumb(ext: String): Bitmap {
        officeCache[ext]?.let { return it }
        val bg = when (ext) {
            "doc", "docx" -> Color.parseColor("#0B6B44")
            "xls", "xlsx" -> Color.parseColor("#217346")
            "ppt", "pptx" -> Color.parseColor("#D24726")
            "odt" -> Color.parseColor("#5B7553")
            "ods" -> Color.parseColor("#455A64")
            "odp" -> Color.parseColor("#5B7553")
            else -> Color.parseColor("#455A64")
        }
        val tw = 360
        val th = 500
        val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        bgPaint.color = bg
        canvas.drawRoundRect(RectF(20f, 20f, tw - 20f, th - 20f), 14f, 14f, bgPaint)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        textPaint.color = Color.WHITE
        textPaint.textSize = 44f
        textPaint.textAlign = android.graphics.Paint.Align.CENTER
        canvas.drawText(ext.uppercase(), tw / 2f, th / 2f, textPaint)
        officeCache[ext] = bmp
        return bmp
    }

    fun textThumb(file: File): Bitmap? = textThumb(file.absolutePath) { file.inputStream() }

    fun textThumb(key: String, open: () -> InputStream?): Bitmap? {
        textCache.get(key)?.let { return it }
        val bmp = buildTextThumb(open) ?: return null
        textCache.put(key, bmp)
        return bmp
    }

    private fun buildTextThumb(open: () -> InputStream?): Bitmap? {
        return try {
            val chars = CharArray(2048)
            var n = 0
            val stream = open() ?: return null
            stream.bufferedReader().use { reader ->
                while (n < chars.size) {
                    val r = reader.read(chars, n, chars.size - n)
                    if (r < 0) break
                    n += r
                }
            }
            val sb = String(chars, 0, n)
            val lines = sb.split("\n").filter { it.isNotBlank() }.take(12)
            if (lines.isEmpty()) return null
            val width = 360
            val lineHeight = 26
            val height = lines.size * lineHeight + 60
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            textPaint.color = Color.parseColor("#14231B")
            textPaint.textSize = 16f
            lines.forEachIndexed { i, l ->
                val flat = l.replace("\r", "").trim()
                val shown = if (flat.length > 60) flat.substring(0, 60) + "…" else flat
                canvas.drawText(shown, 20f, 40f + i * lineHeight, textPaint)
            }
            bmp
        } catch (e: Exception) {
            null
        }
    }
}
