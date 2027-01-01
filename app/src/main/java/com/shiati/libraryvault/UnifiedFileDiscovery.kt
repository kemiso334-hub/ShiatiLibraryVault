package com.shiati.libraryvault

import android.os.Environment
import java.io.File

/**
 * Unified file discovery for the library.
 *
 * Scans the storage sources Android allows, using the same traversal rules
 * as the Shiati PDF / Shiati Doc file list screens: recursive walk
 * (depth <= 8), skip system top-level folders, skip dot files, dedup by
 * canonical path. A file is picked up when its extension is supported
 * (PDF, DOC, DOCX, TXT, MD, RTF, CSV, HTML and the other office formats
 * the library already opens) or when it is a PDF by magic bytes.
 */
object UnifiedFileDiscovery {

    val supportedExts: Set<String> = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
        "odt", "ods", "odp", "rtf", "txt", "md", "csv", "html"
    )

    private val skippedTopDirs = setOf(
        "Android", "DCIM", "Pictures", "Movies", "Music", "Podcasts",
        "Ringtones", "Alarms", "Notifications", "Sounds", "Audiobooks",
        "magazine", "pictorial", "parallel_intl", "storage"
    )

    /** Lowercase extension of [name] ("" when there is none). */
    fun extensionOf(name: String): String {
        val clean = name.substringBefore('?')
        val dot = clean.lastIndexOf('.')
        val slash = clean.lastIndexOf('/')
        return if (dot > slash && dot >= 0) clean.substring(dot + 1).lowercase() else ""
    }

    fun isSupportedFile(f: File): Boolean {
        val ext = extensionOf(f.name)
        if (ext in supportedExts) return true
        if (ext.isEmpty()) {
            return try {
                val buf = ByteArray(5)
                f.inputStream().use { it.read(buf) }
                String(buf) == "%PDF-"
            } catch (e: Exception) { false }
        }
        return false
    }

    /** Scans all supported files under the accessible storage roots. */
    fun scanSupportedFiles(): List<File> {
        val out = ArrayList<File>()
        val seenFiles = HashSet<String>()
        val seenDirs = HashSet<String>()
        val root = Environment.getExternalStorageDirectory()
        scanDir(root, 0, out, seenFiles, seenDirs)
        return out
    }

    private fun scanDir(
        dir: File?,
        depth: Int,
        out: MutableList<File>,
        seenFiles: MutableSet<String>,
        seenDirs: MutableSet<String>
    ) {
        if (dir == null || depth > 8) return
        val canon = try { dir.canonicalPath } catch (e: Exception) { dir.absolutePath }
        if (!seenDirs.add(canon)) return
        val files = dir.listFiles() ?: return
        for (f in files) {
            val name = f.name
            if (f.isDirectory()) {
                if (depth == 0 && name in skippedTopDirs) continue
                if (name.startsWith(".")) continue
                scanDir(f, depth + 1, out, seenFiles, seenDirs)
            } else if (isSupportedFile(f) && seenFiles.add(f.absolutePath)) {
                out.add(f)
            }
        }
    }

    /** Builds a [Book] from a discovered file: title is the file name
     *  without extension, format is the extension. */
    fun toBook(f: File): Book {
        val ext = extensionOf(f.name)
        val title = f.name.substringBeforeLast('.')
        return Book(
            title = title,
            author = "",
            category = "",
            path = f.absolutePath,
            format = ext.ifEmpty { "pdf" }, // بلا امتداد = PDF حسب الترويسة
            size = f.length(),
            addedAt = System.currentTimeMillis()
        )
    }
}
