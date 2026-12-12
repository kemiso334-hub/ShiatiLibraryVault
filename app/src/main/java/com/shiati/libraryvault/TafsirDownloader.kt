package com.shiati.libraryvault

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

object TafsirDownloader {
    const val DB_URL = "https://huggingface.co/datasets/tafsircenter/tafsir-mcp-data/resolve/main/quran.db"
    const val DB_SHA256 = "10e61f615ab5e6a3440e8ecc8ba1dc2273d12cd9048752760fe53a44d191cc27"
    const val DB_SIZE_MB = 214

    fun dbFile(context: Context): File = File(context.filesDir, "tafsir_full.db")

    fun isDownloaded(context: Context): Boolean {
        val f = dbFile(context)
        return f.exists() && f.length() > 100_000_000
    }

    fun download(context: Context, onProgress: (Int, Long, Long) -> Unit, onDone: (Boolean, String) -> Unit) {
        Thread {
            try {
                val target = dbFile(context)
                val existing = if (target.exists()) target.length() else 0L
                val conn = URL(DB_URL).openConnection() as HttpURLConnection
                if (existing > 0) conn.setRequestProperty("Range", "bytes=$existing-")
                conn.connect()
                val code = conn.responseCode
                val total = if (code == 206) existing + conn.contentLengthLong else conn.contentLengthLong
                val input = conn.inputStream
                val output = FileOutputStream(target, existing > 0 && code == 206)
                val buf = ByteArray(65536)
                var downloaded = if (existing > 0 && code == 206) existing else 0L
                var n: Int
                while (input.read(buf).also { n = it } != -1) {
                    output.write(buf, 0, n)
                    downloaded += n
                    val pct = if (total > 0) ((downloaded * 100) / total).toInt() else 0
                    onProgress(pct, downloaded, total)
                }
                output.flush(); output.close(); input.close()
                // verify sha256
                val digest = MessageDigest.getInstance("SHA-256")
                target.inputStream().use { s ->
                    val b = ByteArray(65536)
                    var r: Int
                    while (s.read(b).also { r = it } != -1) digest.update(b, 0, r)
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (actual != DB_SHA256) {
                    target.delete()
                    onDone(false, "SHA256 mismatch")
                } else {
                    onDone(true, "OK")
                }
            } catch (e: Exception) {
                onDone(false, e.message ?: "error")
            }
        }.start()
    }
}
