package com.shiati.libraryvault

import android.content.Context
import java.io.File

object TafsirStore {
    private fun db(context: Context): android.database.sqlite.SQLiteDatabase? {
        val f = TafsirDownloader.dbFile(context)
        if (!TafsirDownloader.isDownloaded(context)) return null
        return try {
            android.database.sqlite.SQLiteDatabase.openDatabase(f.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY)
        } catch (e: Exception) {
            null
        }
    }

    data class TafsirEntry(val name: String, val text: String)

    fun getTafsirs(context: Context, surah: Int, ayah: Int): List<TafsirEntry> {
        val db = db(context) ?: return emptyList()
        val result = mutableListOf<TafsirEntry>()
        val sources = listOf(
            "tafsir_tabary" to "الطبري",
            "tafsir_katheer" to "ابن كثير",
            "tafsir_baghawy" to "البغوي",
            "tafsir_saadi" to "السعدي",
            "tafsir_moyassar" to "الميسر"
        )
        for ((table, name) in sources) {
            try {
                val c = db.rawQuery("SELECT tafsir FROM $table WHERE sura=? AND aya=?", arrayOf(surah.toString(), ayah.toString()))
                if (c.moveToFirst()) {
                    val text = c.getString(0)
                    if (!text.isNullOrBlank()) result.add(TafsirEntry(name, text))
                }
                c.close()
            } catch (_: Exception) {}
        }
        // Mukhtasar
        try {
            val c = db.rawQuery("SELECT Mukhtasarar FROM QuranTafseer WHERE surahNo=? AND ayahNo=?", arrayOf(surah.toString(), ayah.toString()))
            if (c.moveToFirst()) {
                val text = c.getString(0)
                if (!text.isNullOrBlank()) result.add(TafsirEntry("المختصر", text))
            }
            c.close()
        } catch (_: Exception) {}
        db.close()
        return result
    }

    fun getWordAnalysis(context: Context, surah: Int, ayah: Int): List<String> {
        val db = db(context) ?: return emptyList()
        val result = mutableListOf<String>()
        try {
            val c = db.rawQuery("SELECT wordNo, word, irabMushakkal, meaning, sarf, root FROM word_content_rasm JOIN word_content_irab USING(surahNo,ayahNo,wordNo) JOIN word_content_meaning USING(surahNo,ayahNo,wordNo) JOIN word_content_sarf USING(surahNo,ayahNo,wordNo) JOIN word_statistics USING(surahNo,ayahNo,wordNo) WHERE surahNo=? AND ayahNo=? ORDER BY wordNo", arrayOf(surah.toString(), ayah.toString()))
            while (c.moveToNext()) {
                val w = c.getString(1); val irab = c.getString(2); val meaning = c.getString(3); val sarf = c.getString(4); val root = c.getString(5)
                result.add("$w | إعراب: $irab | معنى: $meaning | صرف: $sarf | جذر: $root")
            }
            c.close()
        } catch (_: Exception) {}
        db.close()
        return result
    }

    fun getAsbab(context: Context, surah: Int, ayah: Int): String? {
        val db = db(context) ?: return null
        var res: String? = null
        try {
            val c = db.rawQuery("SELECT nozoolInfo FROM ayah_content_nozool WHERE surahNo=? AND ayahNo=?", arrayOf(surah.toString(), ayah.toString()))
            if (c.moveToFirst()) res = c.getString(0)
            c.close()
        } catch (_: Exception) {}
        db.close()
        return res
    }
}
