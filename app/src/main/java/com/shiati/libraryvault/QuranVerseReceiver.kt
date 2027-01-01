package com.shiati.libraryvault

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

class QuranVerseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences("quran_prefs", Context.MODE_PRIVATE)
        val dbFile = java.io.File(context.filesDir, "quran.db")
        if (!dbFile.exists()) return
        val total = prefs.getInt("verse_total", 6236).coerceAtLeast(1)
        val idx = prefs.getInt("verse_index", 0)
        var title = "آية اليوم"
        var body = ""
        try {
            android.database.sqlite.SQLiteDatabase.openDatabase(dbFile.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT surah_id, ayah_number, text FROM ayahs ORDER BY surah_id, ayah_number LIMIT 1 OFFSET ?", arrayOf(idx.toString())).use { cursor ->
                    if (cursor.moveToFirst()) {
                        val sid = cursor.getInt(0)
                        val an = cursor.getInt(1)
                        body = cursor.getString(2).orEmpty()
                        val name = db.rawQuery("SELECT name FROM surahs WHERE id=?", arrayOf(sid.toString())).use { n ->
                            if (n.moveToFirst()) n.getString(0).orEmpty() else ""
                        }
                        title = "$name — آية $an"
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("QuranVerse", "تعذرت قراءة الآية", e)
            return
        }
        if (body.isEmpty()) return
        prefs.edit().putInt("verse_index", (idx + 1) % total).apply()

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel("quran_daily", "آية يومية", NotificationManager.IMPORTANCE_DEFAULT)
            nm.createNotificationChannel(ch)
        }
        val pi = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notif = NotificationCompat.Builder(context, "quran_daily")
            .setSmallIcon(android.R.drawable.star_on)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(1001, notif)
    }

    companion object {
        fun schedule(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, QuranVerseReceiver::class.java)
            val pi = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val interval = AlarmManager.INTERVAL_DAY
            val trigger = System.currentTimeMillis() + 60_000
            am.setInexactRepeating(AlarmManager.RTC_WAKEUP, trigger, interval, pi)
        }
        fun cancel(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, QuranVerseReceiver::class.java)
            val pi = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            am.cancel(pi)
        }
    }
}
