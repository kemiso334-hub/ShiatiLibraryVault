package com.shiati.libraryvault

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

data class Book(
    val id: Long = 0,
    val title: String,
    val author: String = "",
    val category: String = "",
    val path: String,
    val format: String,
    val size: Long = 0,
    val addedAt: Long = 0
)

/** What a unified export/import scope means. */
sealed class Scope {
    /** Everything matching the current filter/sort. */
    object All : Scope()
    /** Only the ids ticked in selection mode. */
    data class Selected(val ids: List<Long>) : Scope()
    /** The first [count] entries of the current filter/sort. */
    data class FirstN(val count: Int) : Scope()
}

/**
 * SQLite storage for the library.
 *
 * Replaces the old SharedPreferences StringSet (which rewrote the whole
 * set on every change and could not scale). All queries are SQL-side
 * with LIMIT/OFFSET paging, so browsing/searching stays smooth with
 * tens of thousands of books. Callers must invoke the methods from a
 * background thread (the helper itself is thread-safe, but blocking
 * queries belong off the UI thread).
 */
class LibraryStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE books (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "title TEXT NOT NULL," +
                "author TEXT NOT NULL DEFAULT ''," +
                "category TEXT NOT NULL DEFAULT ''," +
                "path TEXT NOT NULL UNIQUE," +
                "format TEXT NOT NULL DEFAULT ''," +
                "size INTEGER NOT NULL DEFAULT 0," +
                "added_at INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL("CREATE INDEX idx_books_title ON books(title)")
        db.execSQL("CREATE INDEX idx_books_author ON books(author)")
        db.execSQL("CREATE INDEX idx_books_category ON books(category)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 is the first SQLite schema; nothing to migrate yet.
    }

    /**
     * One-time migration from the legacy SharedPreferences StringSet
     * ("title|author|category|path|format" entries). Runs once, in a
     * transaction, then removes the old key. Never deletes book data:
     * if the DB already has rows the prefs key is still cleared only
     * after its entries were inserted (duplicates ignored by path).
     */
    fun migrateLegacyPrefsIfNeeded(prefs: android.content.SharedPreferences) {
        val saved = prefs.getStringSet("books", null) ?: return
        if (saved.isEmpty()) {
            prefs.edit().remove("books").apply()
            return
        }
        val now = System.currentTimeMillis()
        val books = saved.mapNotNull { entry ->
            val parts = entry.split("|")
            if (parts.size >= 5) Book(
                title = parts[0], author = parts[1], category = parts[2],
                path = parts[3], format = parts[4], addedAt = now
            ) else null
        }
        insertBooks(books)
        prefs.edit().remove("books").apply()
    }

    private fun where(query: String, category: String, args: MutableList<String>): String {
        val clauses = mutableListOf<String>()
        if (query.isNotBlank()) {
            // Search across file name (path), book name (title), folder (path),
            // author and extension/type. Case-insensitive substring match,
            // correct for Arabic and English.
            val fields = listOf("title", "author", "path", "format")
            val ors = fields.map { "(instr(lower(${it}), lower(?)) > 0)" }
            clauses.add("(" + ors.joinToString(" OR ") + ")")
            for (f in fields) args.add(query)
        }
        if (category.isNotBlank() && category != "الكل") {
            clauses.add("category = ?")
            args.add(category)
        }
        return if (clauses.isEmpty()) "" else " WHERE " + clauses.joinToString(" AND ")
    }

    private fun orderBy(sort: Int): String = when (sort) {
        1 -> "title DESC"
        2 -> "added_at DESC, id DESC"
        3 -> "added_at ASC, id ASC"
        4 -> "size DESC"
        5 -> "size ASC"
        else -> "title ASC"
    }

    private fun row(c: android.database.Cursor): Book = Book(
        id = c.getLong(0), title = c.getString(1) ?: "",
        author = c.getString(2) ?: "", category = c.getString(3) ?: "",
        path = c.getString(4) ?: "", format = c.getString(5) ?: "",
        size = c.getLong(6), addedAt = c.getLong(7)
    )

    private val columns = "id,title,author,category,path,format,size,added_at"

    fun count(query: String, category: String): Int {
        val args = mutableListOf<String>()
        val w = where(query, category, args)
        writableDatabase.rawQuery("SELECT COUNT(*) FROM books$w", args.toTypedArray()).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun page(query: String, category: String, sort: Int, offset: Int, limit: Int): List<Book> {
        val args = mutableListOf<String>()
        val w = where(query, category, args)
        val sql = "SELECT $columns FROM books$w ORDER BY ${orderBy(sort)} LIMIT ? OFFSET ?"
        args.add(limit.toString()); args.add(offset.toString())
        val out = ArrayList<Book>(limit)
        writableDatabase.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) out.add(row(c))
        }
        return out
    }

    /** Ids of every book matching the current filter, in sort order. */
    fun idsMatching(query: String, category: String, sort: Int): List<Long> {
        val args = mutableListOf<String>()
        val w = where(query, category, args)
        val out = mutableListOf<Long>()
        var offset = 0
        while (true) {
            val qArgs = args.toMutableList()
            qArgs.add("500"); qArgs.add(offset.toString())
            val sql = "SELECT id FROM books$w ORDER BY ${orderBy(sort)} LIMIT ? OFFSET ?"
            var chunk = 0
            writableDatabase.rawQuery(sql, qArgs.toTypedArray()).use { c ->
                while (c.moveToNext()) { out.add(c.getLong(0)); chunk++ }
            }
            if (chunk < 500) break
            offset += chunk
        }
        return out
    }

    fun categories(): List<String> {
        val out = mutableListOf<String>()
        writableDatabase.rawQuery(
            "SELECT DISTINCT category FROM books WHERE category <> '' ORDER BY category", null
        ).use { c ->
            while (c.moveToNext()) c.getString(0)?.let { if (it.isNotEmpty()) out.add(it) }
        }
        return out
    }

    fun insertBooks(newBooks: List<Book>): Int {
        if (newBooks.isEmpty()) return 0
        val db = writableDatabase
        var inserted = 0
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            for (b in newBooks) {
                val v = ContentValues().apply {
                    put("title", b.title); put("author", b.author); put("category", b.category)
                    put("path", b.path); put("format", b.format)
                    put("size", b.size); put("added_at", if (b.addedAt > 0) b.addedAt else now)
                }
                val id = db.insertWithOnConflict("books", null, v, SQLiteDatabase.CONFLICT_IGNORE)
                if (id >= 0) inserted++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return inserted
    }

    fun deleteIds(ids: Collection<Long>): Int {
        if (ids.isEmpty()) return 0
        val db = writableDatabase
        var deleted = 0
        db.beginTransaction()
        try {
            for (chunk in ids.chunked(500)) {
                val marks = chunk.joinToString(",") { "?" }
                val args = chunk.map { it.toString() }.toTypedArray()
                deleted += db.delete("books", "id IN ($marks)", args)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return deleted
    }

    fun updatePath(id: Long, path: String, format: String) {
        val v = ContentValues().apply { put("path", path); put("format", format) }
        writableDatabase.update("books", v, "id = ?", arrayOf(id.toString()))
    }

    fun bookById(id: Long): Book? {
        writableDatabase.rawQuery("SELECT $columns FROM books WHERE id = ?", arrayOf(id.toString())).use { c ->
            return if (c.moveToFirst()) row(c) else null
        }
    }

    /** كل المسارات المسجلة حالياً في المكتبة (تُستخدم لتجنب التكرار عند المسح التلقائي). */
    fun allPaths(): Set<String> {
        val out = mutableSetOf<String>()
        writableDatabase.rawQuery("SELECT path FROM books", null).use { c ->
            while (c.moveToNext()) c.getString(0)?.let { out.add(it) }
        }
        return out
    }

    /** حذف السجلات المحلية (غير content://) التي لم تعد موجودة ضمن keepPaths
     *  (الملف حُذف أو نُقل). صفوف content:// تُحتفظ دائماً. */
    fun deleteMissingPaths(keepPaths: Set<String>): Int {
        val db = writableDatabase
        val ids = mutableListOf<Long>()
        db.rawQuery("SELECT id, path FROM books WHERE path NOT LIKE 'content://%'", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val p = c.getString(1) ?: ""
                if (p !in keepPaths) {
                    // لا يُحذف السجل إلا إذا اختفى الملف فعلاً (كتب filesDir خارج نطاق المسح)
                    val local = if (p.startsWith("file://")) android.net.Uri.parse(p).path.orEmpty() else p
                    if (!File(local).exists()) ids.add(id)
                }
            }
        }
        return deleteIds(ids)
    }

    /** معرّفات السجلات المكررة فعلاً (الحجم والبصمة متطابقان)، مع إبقاء الأقدم. */
    fun findDuplicates(hashOf: (Book) -> String?): List<Long> {
        val candidates = mutableListOf<Book>()
        writableDatabase.rawQuery(
            "SELECT $columns FROM books WHERE size IN " +
                "(SELECT size FROM books WHERE size > 0 GROUP BY size HAVING COUNT(*) > 1) ORDER BY id",
            null
        ).use { c -> while (c.moveToNext()) candidates.add(row(c)) }
        val seen = HashSet<String>()
        return candidates.filter { b ->
            val hash = hashOf(b)
            hash != null && !seen.add("${b.size}:$hash")
        }.map { it.id }
    }

    // ---------- Scoped streaming (export) ----------

    private fun scopeWhere(scope: Scope, query: String, category: String,
                           args: MutableList<String>): String? {
        return when (scope) {
            is Scope.All -> where(query, category, args)
            is Scope.FirstN -> where(query, category, args)
            is Scope.Selected -> {
                if (scope.ids.isEmpty()) " WHERE 1=0" else null // handled chunked by caller
            }
        }
    }

    fun countScope(scope: Scope, query: String, category: String): Int = when (scope) {
        is Scope.All -> count(query, category)
        is Scope.FirstN -> minOf(scope.count, count(query, category))
        is Scope.Selected -> {
            var total = 0
            for (chunk in scope.ids.chunked(500)) {
                val marks = chunk.joinToString(",") { "?" }
                writableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM books WHERE id IN ($marks)",
                    chunk.map { it.toString() }.toTypedArray()
                ).use { c -> if (c.moveToFirst()) total += c.getInt(0) }
            }
            total
        }
    }

    /** Page through a scope in chunks without holding it all in memory. */
    fun pageScope(scope: Scope, query: String, category: String, sort: Int,
                  offset: Int, limit: Int): List<Book> = when (scope) {
        is Scope.Selected -> {
            if (scope.ids.isEmpty() || offset >= scope.ids.size) emptyList()
            else {
                val slice = scope.ids.subList(offset, minOf(scope.ids.size, offset + limit))
                val out = ArrayList<Book>(slice.size)
                writableDatabase.rawQuery(
                    "SELECT $columns FROM books WHERE id IN (${slice.joinToString(",") { "?" }})",
                    slice.map { it.toString() }.toTypedArray()
                ).use { c -> while (c.moveToNext()) out.add(row(c)) }
                // Preserve caller order (selection order) where possible.
                val byId = out.associateBy { it.id }
                slice.mapNotNull { byId[it] }
            }
        }
        else -> {
            val lim = if (scope is Scope.FirstN) {
                val remain = scope.count - offset
                if (remain <= 0) return emptyList()
                minOf(limit, remain)
            } else limit
            page(query, category, sort, offset, lim)
        }
    }

    /**
     * Write a standalone export database (same table/columns the old
     * exporter produced, plus id/size/added_at) containing only the
     * scoped books. Streams in chunks; returns books written.
     */
    fun writeExportDb(dest: File, scope: Scope, query: String, category: String, sort: Int): Int {
        if (dest.exists()) dest.delete()
        val outDb = SQLiteDatabase.openOrCreateDatabase(dest.path, null)
        var written = 0
        try {
            outDb.execSQL(
                "CREATE TABLE books (id INTEGER PRIMARY KEY, title TEXT, author TEXT," +
                    " category TEXT, path TEXT, format TEXT, size INTEGER, added_at INTEGER)"
            )
            outDb.beginTransaction()
            try {
                val stmt = outDb.compileStatement(
                    "INSERT INTO books VALUES (?,?,?,?,?,?,?,?)"
                )
                var offset = 0
                while (true) {
                    val chunk = pageScope(scope, query, category, sort, offset, 500)
                    if (chunk.isEmpty()) break
                    for (b in chunk) {
                        stmt.bindLong(1, b.id)
                        stmt.bindString(2, b.title); stmt.bindString(3, b.author)
                        stmt.bindString(4, b.category); stmt.bindString(5, b.path)
                        stmt.bindString(6, b.format); stmt.bindLong(7, b.size)
                        stmt.bindLong(8, b.addedAt)
                        stmt.executeInsert()
                        written++
                    }
                    offset += chunk.size
                    if (chunk.size < 500) break
                }
                outDb.setTransactionSuccessful()
            } finally {
                outDb.endTransaction()
            }
        } finally {
            outDb.close()
        }
        return written
    }

    companion object {
        const val DB_NAME = "shiati_library.db"
        const val DB_VERSION = 1
    }
}
