package com.shiati.libraryvault

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

object TafsirDownloader {
    const val DB_URL = "https://huggingface.co/datasets/tafsircenter/tafsir-mcp-data/resolve/main/quran.db"
    const val DB_SHA256 = "10e61f615ab5e6a3440e8ecc8ba1dc2273d12cd9048752760fe53a44d191cc27"
    const val DB_SIZE_MB = 214

    private val busy = AtomicBoolean(false)

    fun dbFile(context: Context): File = File(context.filesDir, "tafsir_full.db")
    private fun partFile(context: Context) = File(context.filesDir, "tafsir_full.db.part")
    /** يُكتب بعد نجاح التحقق فقط. */
    private fun marker(context: Context) = File(context.filesDir, "tafsir_full.db.ok")

    fun isDownloaded(context: Context): Boolean {
        val f = dbFile(context)
        val m = marker(context)
        return f.exists() && m.exists() && m.readText() == f.length().toString()
    }

    fun download(context: Context, onProgress: (Int, Long, Long) -> Unit, onDone: (Boolean, String) -> Unit) {
        if (!busy.compareAndSet(false, true)) {
            onDone(false, "التنزيل جارٍ بالفعل")
            return
        }
        Thread {
            var error: String? = null
            try {
                fetch(context, onProgress)
            } catch (e: Exception) {
                error = e.message ?: "error"
            } finally {
                busy.set(false)
            }
            onDone(error == null, error ?: "OK")
        }.start()
    }

    private fun fetch(context: Context, onProgress: (Int, Long, Long) -> Unit) {
        val target = dbFile(context)
        val part = partFile(context)
        if (target.exists()) {
            if (sha256(target) == DB_SHA256) {
                marker(context).writeText(target.length().toString())
                return
            }
            // ملف ناقص من النسخة السابقة: نستأنف منه
            marker(context).delete()
            if (part.exists() || !target.renameTo(part)) target.delete()
        }

        val existing = if (part.exists()) part.length() else 0L
        val conn = URL(DB_URL).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            if (existing > 0) conn.setRequestProperty("Range", "bytes=$existing-")
            val code = conn.responseCode
            if (code != 416) { // 416 = لا شيء متبقٍ، ننتقل للتحقق
                if (code != 200 && code != 206) throw IOException("HTTP $code")
                val resume = code == 206
                var downloaded = if (resume) existing else 0L
                val length = conn.contentLengthLong
                val total = if (length >= 0) downloaded + length else -1L
                var lastPct = -1
                conn.inputStream.use { input ->
                    FileOutputStream(part, resume).use { output ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            val pct = if (total > 0) (downloaded * 100 / total).toInt() else 0
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct, downloaded, total)
                            }
                        }
                    }
                }
                // انقطاع: نُبقي الملف الجزئي للاستئناف
                if (total > 0 && downloaded < total) throw IOException("انقطع التنزيل، أعد المحاولة")
            }
        } finally {
            conn.disconnect()
        }

        if (sha256(part) != DB_SHA256) {
            part.delete()
            throw IOException("SHA256 mismatch")
        }
        if (!part.renameTo(target)) throw IOException("تعذر حفظ الملف")
        marker(context).writeText(target.length().toString())
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { s ->
            val b = ByteArray(65536)
            while (true) {
                val r = s.read(b)
                if (r < 0) break
                digest.update(b, 0, r)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
