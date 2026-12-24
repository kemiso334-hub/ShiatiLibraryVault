package com.shiati.libraryvault

import android.app.ProgressDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL as NetURL
import org.json.JSONArray
import org.json.JSONObject
import com.shiati.libraryvault.vault.VaultEntry
import com.shiati.libraryvault.vault.VaultReader
import com.shiati.libraryvault.vault.VaultWriter
import java.util.concurrent.Executors

/**
 * Shiati Library — book shelf backed by SQLite (LibraryStore).
 *
 * Scalability: books live in SQLite; the list is a RecyclerView that
 * pages through SQL results (60 at a time) as you scroll, so browsing,
 * searching and sorting stay smooth with 20k+ books. All DB/file work
 * runs on a single background executor.
 *
 * Opening: there is no internal reader. PDF books are handed to our
 * Shiati PDF app when installed, DOCX to Shiati Doc, everything else
 * to the system chooser (e.g. Honor Docs).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var store: LibraryStore
    private lateinit var prefs: android.content.SharedPreferences
    private val io = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var searchBox: EditText
    private lateinit var sortSpinner: Spinner
    private lateinit var filterRow: LinearLayout
    private lateinit var recycler: RecyclerView
    private lateinit var countText: TextView
    private lateinit var selectionRow: LinearLayout
    private lateinit var btnSelectMode: Button
    private lateinit var btnDeleteSelected: Button
    private lateinit var btnReaderMode: Button
    private lateinit var adapter: BookAdapter

    // true = open books inside the library (built-in readers below),
    // false = open externally in Shiati PDF / Shiati Doc. Persisted, so
    // the choice can be flipped any time without reinstalling.
    private var readerInternal = true

    private var query = ""
    private var category = "الكل"
    private var sort = 0
    private var currentTotal = 0

    private var selectionMode = false
    private val selectedIds = LinkedHashSet<Long>()
    private var pendingRelinkId: Long? = null
    private var importPersistFlags = 0
    private var progressDialog: ProgressDialog? = null

    // Entries prepared for .fvault export (set before picking the output location)
    private var pendingVaultEntries: java.util.ArrayList<VaultEntry>? = null
    private var pendingOriginalBooks: List<Book>? = null

    private val searchRunnable = Runnable {
        query = searchBox.text.toString().trim()
        resetList()
    }

    private val sortLabels = arrayOf(
        "العنوان (أ-ي)", "العنوان (ي-أ)", "الأحدث إضافة",
        "الأقدم إضافة", "الأكبر حجماً", "الأصغر حجماً"
    )

    // MIME types allowed for individual file import (PDF, DOC, DOCX only)
    private val allowedImportMimes = arrayOf(
        "application/pdf",
        "application/msword",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    )

    private val allMimes = arrayOf(
        "application/pdf", "application/msword",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.ms-excel",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.ms-powerpoint",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/vnd.oasis.opendocument.text",
        "application/vnd.oasis.opendocument.spreadsheet",
        "application/vnd.oasis.opendocument.presentation",
        "application/rtf", "text/plain"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("shiati_prefs", Context.MODE_PRIVATE)
        readerInternal = prefs.getBoolean("reader_internal", true)
        store = LibraryStore(this)
        PdfCover.init(applicationContext)
        setContentView(buildUi())
        io.execute {
            store.migrateLegacyPrefsIfNeeded(prefs)
            val cats = store.categories()
            runOnUiThread {
                buildCategoryChips(cats)
                resetList()
            }
        }
        // فحص إذن إدارة الملفات قبل المسح التلقائي (مطلوب في Android 11+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            showStoragePermissionNeeded()
        } else {
            // مسح تلقائي صامت للملفات الجديدة عند فتح التطبيق (PDF/DOC/DOCX في التخزين المشترك)
            scanAndImportLocalPdfs(silent = true)
        }
    }

    override fun onDestroy() {
        hideProgress()
        io.shutdownNow()
        try { store.close() } catch (ignored: Exception) {}
        super.onDestroy()
    }

    // ---------------- UI ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun accentBg(color: Int, radiusDp: Int = 14): GradientDrawable {
        val g = GradientDrawable()
        g.cornerRadius = dp(radiusDp).toFloat()
        g.setColor(color)
        return g
    }

    private fun plainBg(): GradientDrawable {
        val g = GradientDrawable()
        g.cornerRadius = dp(14).toFloat()
        g.setColor(Color.WHITE)
        g.setStroke(dp(1), Color.parseColor("#D8EADD"))
        return g
    }

    private fun actionButton(text: String, bg: GradientDrawable, textColor: Int): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 15f
        b.setTextColor(textColor)
        b.background = bg
        b.setPadding(dp(8), dp(10), dp(8), dp(10))
        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        lp.setMargins(dp(4), 0, dp(4), 0)
        b.layoutParams = lp
        return b
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(8))
            setBackgroundColor(Color.parseColor("#F3F8F4"))
        }

        root.addView(TextView(this).apply {
            text = "مكتبة شيعتي"
            textSize = 26f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#0B6B44"))
            setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
        })

        searchBox = EditText(this).apply {
            hint = "بحث: عنوان أو مؤلف"
            setSingleLine(true)
            setBackground(plainBg())
            setPadding(dp(12), dp(10), dp(12), dp(10))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, dp(10), 0, 0)
            layoutParams = lp
        }
        searchBox.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                mainHandler.removeCallbacks(searchRunnable)
                mainHandler.postDelayed(searchRunnable, 300)
            }
        })
        root.addView(searchBox)

        // Sort row
        val sortRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sortLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        sortLp.setMargins(0, dp(6), 0, 0)
        sortRow.layoutParams = sortLp
        sortRow.addView(TextView(this).apply {
            text = "ترتيب:"
            textSize = 14f
        })
        sortSpinner = Spinner(this)
        val spinAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, sortLabels)
        spinAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        sortSpinner.adapter = spinAdapter
        sortSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (sort != pos) { sort = pos; resetList() }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        sortRow.addView(sortSpinner)
        root.addView(sortRow)

        // Category chips
        val filterScroll = HorizontalScrollView(this)
        filterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        filterScroll.addView(filterRow)
        root.addView(filterScroll)

        // Main action buttons: unified import / export + selection mode
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val actLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        actLp.setMargins(0, dp(8), 0, 0)
        actions.layoutParams = actLp

        val btnImport = actionButton("⬇ استيراد", accentBg(Color.parseColor("#0B6B44")), Color.WHITE)
        btnImport.setOnClickListener { showImportDialog() }
        actions.addView(btnImport)

        val btnExport = actionButton("⬆ تصدير", accentBg(Color.parseColor("#064E32")), Color.WHITE)
        btnExport.setOnClickListener { showExportDialog() }
        actions.addView(btnExport)

        val btnShared = actionButton("🌐 مشتركة", accentBg(Color.parseColor("#0B6B44")), Color.WHITE)
        btnShared.setOnClickListener { showSharedLibraryDialog() }
        actions.addView(btnShared)

        val btnRefresh = actionButton("🔄 تحديث", accentBg(Color.parseColor("#0B6B44")), Color.WHITE)
        btnRefresh.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
                showStoragePermissionNeeded()
            } else {
                showProgress("جارٍ مسح الهاتف للبحث عن ملفات PDF...")
                scanAndImportLocalPdfs(silent = false)
            }
        }
        actions.addView(btnRefresh)

        btnSelectMode = actionButton("تحديد وحذف", plainBg(), Color.parseColor("#14231B"))
        btnSelectMode.setOnClickListener { toggleSelectionMode() }
        actions.addView(btnSelectMode)
        root.addView(actions)

        btnReaderMode = Button(this).apply {
            textSize = 13f
            background = plainBg()
            setPadding(dp(8), dp(8), dp(8), dp(8))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, dp(6), 0, 0)
            layoutParams = lp
            setOnClickListener {
                readerInternal = !readerInternal
                // commit() (synchronous) so the chosen mode survives even
                // if the app is killed right after toggling.
                prefs.edit().putBoolean("reader_internal", readerInternal).commit()
                updateReaderModeUi()
                Toast.makeText(
                    this@MainActivity,
                    if (readerInternal) "الفتح الآن داخل المكتبة" else "الفتح الآن في شيعتي PDF وDOC",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        root.addView(btnReaderMode)
        updateReaderModeUi()

        // Selection actions (only in selection mode)
        selectionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        val selLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        selLp.setMargins(0, dp(6), 0, 0)
        selectionRow.layoutParams = selLp
        val btnSelectAll = actionButton("تحديد الكل", plainBg(), Color.parseColor("#14231B"))
        btnSelectAll.setOnClickListener { selectAllMatching() }
        selectionRow.addView(btnSelectAll)
        val btnClearSel = actionButton("إلغاء التحديد", plainBg(), Color.parseColor("#14231B"))
        btnClearSel.setOnClickListener {
            selectedIds.clear()
            adapter.notifyDataSetChanged()
            updateSelectionUi()
        }
        selectionRow.addView(btnClearSel)
        btnDeleteSelected = actionButton("حذف المحدد (0)", accentBg(Color.parseColor("#C62828")), Color.WHITE)
        btnDeleteSelected.setOnClickListener { confirmDeleteSelected() }
        selectionRow.addView(btnDeleteSelected)
        root.addView(selectionRow)

        countText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#64796B"))
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(countText)

        adapter = BookAdapter()
        recycler = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MainActivity, 3)
            this.adapter = this@MainActivity.adapter
            setHasFixedSize(true)
            itemAnimator = null
            setItemViewCacheSize(24)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(recycler)
        return root
    }

    private fun buildCategoryChips(cats: List<String>) {
        filterRow.removeAllViews()
        val all = listOf("الكل") + cats
        if (category !in all) category = "الكل"
        for (c in all) {
            val selected = c == category
            val chip = Button(this).apply {
                text = c
                textSize = 13f
                setTextColor(if (selected) Color.WHITE else Color.parseColor("#14231B"))
                background = if (selected) accentBg(Color.parseColor("#0B6B44"), 16) else plainBg()
                setPadding(dp(14), dp(6), dp(14), dp(6))
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, dp(6), 0)
                layoutParams = lp
                setOnClickListener {
                    category = c
                    buildCategoryChips(all.drop(1))
                    resetList()
                }
            }
            filterRow.addView(chip)
        }
    }

    private fun refreshCategories() {
        io.execute {
            val cats = store.categories()
            runOnUiThread { buildCategoryChips(cats) }
        }
    }

    private fun updateCountUi() {
        var s = "المعروض ${adapter.items.size} من ${adapter.total} كتاب"
        if (selectionMode) s += " • محدد ${selectedIds.size}"
        countText.text = s
    }

    private fun updateSelectionUi() {
        btnDeleteSelected.text = "حذف المحدد (${selectedIds.size})"
        updateCountUi()
    }

    private fun updateReaderModeUi() {
        if (!::btnReaderMode.isInitialized) return
        btnReaderMode.text = if (readerInternal)
            "وضع الفتح: داخل المكتبة (اضغط للتبديل إلى الخارجي)"
        else
            "وضع الفتح: خارجي — شيعتي PDF وDOC (اضغط للتبديل إلى الداخلي)"
    }

    private fun toggleSelectionMode() {
        selectionMode = !selectionMode
        if (!selectionMode) selectedIds.clear()
        selectionRow.visibility = if (selectionMode) View.VISIBLE else View.GONE
        btnSelectMode.text = if (selectionMode) "إنهاء التحديد" else "تحديد وحذف"
        adapter.notifyDataSetChanged()
        updateSelectionUi()
    }

    private fun selectAllMatching() {
        val q = query; val cat = category; val s = sort
        io.execute {
            val ids = store.idsMatching(q, cat, s)
            runOnUiThread {
                selectedIds.clear()
                selectedIds.addAll(ids)
                adapter.notifyDataSetChanged()
                updateSelectionUi()
                Toast.makeText(this, "تم تحديد ${ids.size} كتاب", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ---------------- Paged list ----------------

    private fun resetList() {
        val gen = adapter.beginReset()
        val q = query; val cat = category; val s = sort
        io.execute {
            val total = store.count(q, cat)
            val first = store.page(q, cat, s, 0, PAGE_SIZE)
            runOnUiThread {
                if (gen == adapter.generation) {
                    currentTotal = total
                    adapter.setFirstPage(first, total)
                }
            }
        }
    }

    private fun loadNextPage(gen: Int) {
        val q = query; val cat = category; val s = sort
        val offset = adapter.items.size
        io.execute {
            val next = store.page(q, cat, s, offset, PAGE_SIZE)
            runOnUiThread {
                if (gen == adapter.generation) adapter.appendPage(next)
                else adapter.loading = false
            }
        }
    }

    inner class BookAdapter : RecyclerView.Adapter<BookAdapter.VH>() {
        val items = mutableListOf<Book>()
        var total = 0
        var loading = false
        var generation = 0

        fun beginReset(): Int {
            generation++
            items.clear()
            total = 0
            loading = false
            notifyDataSetChanged()
            return generation
        }

        fun setFirstPage(data: List<Book>, totalCount: Int) {
            items.clear()
            items.addAll(data)
            total = totalCount
            loading = false
            notifyDataSetChanged()
            updateCountUi()
        }

        fun appendPage(data: List<Book>) {
            loading = false
            if (data.isEmpty()) return
            val start = items.size
            items.addAll(data)
            notifyItemRangeInserted(start, data.size)
            updateCountUi()
        }

        fun removeById(id: Long) {
            val idx = items.indexOfFirst { it.id == id }
            if (idx >= 0) {
                items.removeAt(idx)
                total--
                notifyItemRemoved(idx)
                updateCountUi()
            }
        }

        fun updateBook(updated: Book) {
            val idx = items.indexOfFirst { it.id == updated.id }
            if (idx >= 0) {
                items[idx] = updated
                notifyItemChanged(idx)
            }
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            // 3D card: elevation shadow + rounded corners + gradient background
            val card = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = cardBg(is3d = true)
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val lp = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(dp(4), dp(4), dp(4), dp(4))
            card.layoutParams = lp

            val checkBox = CheckBox(this@MainActivity).apply {
                visibility = View.GONE
            }

            // Cover area (PDF first page) with a subtle 3D tilt/shadow on the image
            val cover = FrameLayout(this@MainActivity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(100), dp(130))
                background = coverFrame()
                elevation = 6f
                addView(ImageView(this@MainActivity).apply {
                    id = android.R.id.icon
                    scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                })
            }
            card.addView(cover)

            val texts = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, 0)
                gravity = Gravity.CENTER_HORIZONTAL
            }
            card.addView(texts)

            val title = TextView(this@MainActivity).apply {
                textSize = 12f
                setTextColor(Color.parseColor("#14231B"))
                setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }
            texts.addView(title)

            val author = TextView(this@MainActivity).apply {
                textSize = 10f
                setTextColor(Color.parseColor("#42564A"))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }
            texts.addView(author)

            val meta = TextView(this@MainActivity).apply {
                textSize = 9f
                setTextColor(Color.parseColor("#64796B"))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }
            texts.addView(meta)

            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(4), 0, 0)
            }
            fun smallBtn(label: String): Button {
                val b = Button(this@MainActivity)
                b.text = label
                b.textSize = 9f
                b.background = plainBg()
                b.setTextColor(Color.parseColor("#0B6B44"))
                b.setPadding(dp(2), dp(2), dp(2), dp(2))
                val blp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                blp.setMargins(0, 0, dp(2), 0)
                b.layoutParams = blp
                return b
            }
            val btnOpen = smallBtn("فتح")
            btnOpen.background = accentBg(Color.parseColor("#0B6B44"))
            btnOpen.setTextColor(Color.WHITE)
            val btnShare = smallBtn("تصدير")
            val btnDelete = smallBtn("حذف")
            row.addView(btnOpen); row.addView(btnShare); row.addView(btnDelete)
            texts.addView(row)
            return VH(card, checkBox, cover, title, author, meta, btnOpen, btnShare, btnDelete)
        }

        override fun onBindViewHolder(h: VH, position: Int) {
            val b = items[position]
            val coverIv = h.cover.findViewById<android.widget.ImageView>(android.R.id.icon)
            // Clear previous cover to avoid showing stale image during recycling
            coverIv.setImageDrawable(null)
            coverIv.tag = b.id
            val coverPath = b.path
            if (coverPath.isNotBlank() && coverPath.lowercase().endsWith(".pdf")) {
                Thread {
                    val bmp = PdfCover.cover(coverPath, this@MainActivity)
                    mainHandler.post {
                        // Only set if this view still represents the same book
                        if (coverIv.tag == b.id && bmp != null) {
                            coverIv.setImageBitmap(bmp)
                        }
                    }
                }.start()
            }

            h.title.text = if (b.title.isBlank()) "(بدون عنوان)" else b.title
            if (b.author.isNotEmpty()) {
                h.author.visibility = View.VISIBLE
                h.author.text = "المؤلف: ${b.author}"
            } else h.author.visibility = View.GONE

            val parts = mutableListOf<String>()
            if (b.category.isNotEmpty()) parts.add("القسم: ${b.category}")
            if (b.format.isNotEmpty()) parts.add(b.format.uppercase())
            formatSize(b.size)?.let { parts.add(it) }
            h.meta.text = parts.joinToString(" • ")

            h.checkBox.visibility = if (selectionMode) View.VISIBLE else View.GONE
            h.checkBox.setOnCheckedChangeListener(null)
            h.checkBox.isChecked = selectedIds.contains(b.id)
            h.checkBox.setOnCheckedChangeListener { _, checked ->
                if (checked) selectedIds.add(b.id) else selectedIds.remove(b.id)
                updateSelectionUi()
            }
            h.card.setOnClickListener {
                if (selectionMode) {
                    h.checkBox.isChecked = !h.checkBox.isChecked
                } else {
                    openBook(b)
                }
            }
            h.btnOpen.setOnClickListener { openBook(b) }
            h.btnShare.setOnClickListener { shareSingleBook(b) }
            h.btnDelete.setOnClickListener { confirmDeleteOne(b) }

            if (position >= items.size - 6 && !loading && items.size < total) {
                loading = true
                loadNextPage(generation)
            }
        }

        inner class VH(
            val card: LinearLayout,
            val checkBox: CheckBox,
            val cover: FrameLayout,
            val title: TextView,
            val author: TextView,
            val meta: TextView,
            val btnOpen: Button,
            val btnShare: Button,
            val btnDelete: Button
        ) : RecyclerView.ViewHolder(card)
    }

    private fun formatSize(size: Long): String? {
        if (size <= 0) return null
        return when {
            size < 1024 -> "$size B"
            size < 1024 * 1024 -> "${size / 1024} KB"
            else -> "${size / (1024 * 1024)} MB"
        }
    }

    /** Rounded rect background with shadow + gradient for a 3D-looking book card. */
    private fun cardBg(is3d: Boolean): android.graphics.drawable.GradientDrawable {
        val bg = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(Color.parseColor("#F7FAF8"))
        }
        return bg
    }

    /** Rounded translucent frame behind the cover to give it a 3D "book" feel. */
    private fun coverFrame(): android.graphics.drawable.GradientDrawable {
        val d = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            setColor(Color.parseColor("#DDE7DF"))
            setStroke(dp(2), Color.parseColor("#B9C8BD"))
        }
        return d
    }

    // ---------------- Open / share (external readers) ----------------

    private fun mimeForBook(b: Book): String {
        return when (b.format.lowercase()) {
            "pdf" -> "application/pdf"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "odt" -> "application/vnd.oasis.opendocument.text"
            "ods" -> "application/vnd.oasis.opendocument.spreadsheet"
            "odp" -> "application/vnd.oasis.opendocument.presentation"
            "rtf" -> "application/rtf"
            "txt" -> "text/plain"
            else -> {
                val ext = extensionOf(b.path).lowercase()
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            }
        }
    }

    private fun extensionOf(path: String): String {
        val clean = path.substringBefore('?')
        val dot = clean.lastIndexOf('.')
        val slash = clean.lastIndexOf('/')
        return if (dot > slash && dot >= 0) clean.substring(dot + 1) else ""
    }

    private fun grantableUri(b: Book): Uri {
        return when {
            b.path.startsWith("content://") -> Uri.parse(b.path)
            b.path.startsWith("file://") -> FileProvider.getUriForFile(
                this, FILE_PROVIDER_AUTHORITY, File(Uri.parse(b.path).path ?: b.path)
            )
            else -> FileProvider.getUriForFile(this, FILE_PROVIDER_AUTHORITY, File(b.path))
        }
    }

    private fun localFileOf(b: Book): File? = when {
        b.path.startsWith("content://") -> null
        b.path.startsWith("file://") -> Uri.parse(b.path).path?.let { File(it) }
        else -> File(b.path)
    }

    private fun openBook(b: Book) {
        // Verify access first; expired SAF grants offer re-linking and the
        // book record is always preserved.
        if (b.path.startsWith("content://")) {
            try {
                contentResolver.openFileDescriptor(Uri.parse(b.path), "r")?.close()
            } catch (e: SecurityException) {
                showRelinkDialog(b); return
            } catch (e: Exception) {
                Toast.makeText(this, "لا يمكن الوصول إلى الملف: ${e.message}", Toast.LENGTH_LONG).show()
                return
            }
        } else {
            val f = localFileOf(b)
            if (f == null || !f.exists()) {
                showRelinkDialog(b); return
            }
        }

        val fmt = b.format.lowercase()
        if (readerInternal && (fmt == "pdf" || fmt == "docx")) {
            val intent = Intent(
                this,
                if (fmt == "pdf") PdfViewerActivity::class.java else DocViewerActivity::class.java
            )
            intent.putExtra("pdf_path", b.path)
            intent.putExtra("pdf_name", b.title)
            try {
                startActivity(intent)
                return
            } catch (e: Exception) {
                // fall through to external opening below
            }
        }

        val uri = try {
            grantableUri(b)
        } catch (e: Exception) {
            Toast.makeText(this, "فشل فتح الملف: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        val mime = mimeForBook(b)

        // External mode (readerInternal == false) OR internal reader failed:
        // Try ONLY the specific external packages (Shiati PDF / Shiati Doc).
        // Do NOT fall back to system chooser to avoid accidentally opening
        // the internal reader again via its manifest intent filters.
        val externalPkg = when (fmt) {
            "pdf" -> "com.karrar.shiatipdf"
            "docx" -> "com.karrar.shiatidoc"
            else -> null
        }

        if (externalPkg != null) {
            if (tryView(uri, mime, externalPkg)) return
            // External app not installed — tell the user explicitly.
            val appName = if (fmt == "pdf") "شيعتي PDF" else "مستند شيعتي"
            Toast.makeText(
                this,
                "التطبيق \"$appName\" غير مثبت. ثبّته من المتجر أو فعّل \"وضع الفتح: داخل المكتبة\" من الزر أعلاه.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        // For other formats (doc, xls, ppt, odt, rtf, txt...): try any external handler.
        if (tryView(uri, mime, null)) return
        Toast.makeText(
            this,
            "لا يوجد تطبيق لفتح هذا النوع من الملفات (ثبّت مستندات Honor أو تطبيق آخر يدعم هذا التنسيق)",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun tryView(uri: Uri, mime: String, pkg: String?): Boolean {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addCategory(Intent.CATEGORY_DEFAULT)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (pkg != null) setPackage(pkg)
        }
        return try {
            startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            false
        } catch (e: Exception) {
            false
        }
    }

    private fun shareSingleBook(b: Book) {
        try {
            val uri = grantableUri(b)
            val mime = mimeForBook(b).let { if (it == "*/*") "*/*" else it }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, b.title)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "تصدير ${b.title}"))
        } catch (e: Exception) {
            Toast.makeText(this, "فشل التصدير: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showRelinkDialog(b: Book) {
        android.app.AlertDialog.Builder(this)
            .setTitle("انتهت صلاحية الوصول إلى الملف")
            .setMessage("فقدت المكتبة الوصول إلى ملف \"${b.title}\". بيانات الكتاب محفوظة كما هي — يمكنك إعادة تحديد الملف لربطه بالكتاب من جديد.")
            .setPositiveButton("إعادة تحديد الملف") { _, _ ->
                pendingRelinkId = b.id
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, allMimes)
                }
                startActivityForResult(intent, 1003)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    // ---------------- Delete ----------------

    private fun confirmDeleteOne(b: Book) {
        android.app.AlertDialog.Builder(this)
            .setTitle("حذف")
            .setMessage("حذف \"${b.title}\" من المكتبة؟ (الملف الأصلي على الجهاز لن يُحذف)")
            .setPositiveButton("نعم") { _, _ ->
                io.execute {
                    val id = b.id
                    store.deleteIds(listOf(id))
                    runOnUiThread {
                        selectedIds.remove(id)
                        adapter.removeById(id)
                        updateSelectionUi()
                    }
                }
            }
            .setNegativeButton("لا", null)
            .show()
    }

    private fun confirmDeleteSelected() {
        if (selectedIds.isEmpty()) {
            Toast.makeText(this, "لم يتم تحديد أي كتاب", Toast.LENGTH_SHORT).show()
            return
        }
        val ids = selectedIds.toList()
        android.app.AlertDialog.Builder(this)
            .setTitle("حذف")
            .setMessage("حذف ${ids.size} كتاب من المكتبة؟ (الملفات الأصلية على الجهاز لن تُحذف)")
            .setPositiveButton("نعم") { _, _ ->
                showProgress("جارٍ الحذف...")
                io.execute {
                    val n = store.deleteIds(ids)
                    runOnUiThread {
                        hideProgress()
                        selectedIds.removeAll(ids.toSet())
                        Toast.makeText(this, "تم حذف $n كتاب", Toast.LENGTH_SHORT).show()
                        resetList()
                        refreshCategories()
                    }
                }
            }
            .setNegativeButton("لا", null)
            .show()
    }

    // ---------------- Unified export (FolderVault .fvault) ----------------

    private fun showExportDialog() {
        if (currentTotal <= 0) {
            Toast.makeText(this, "لا توجد كتب للتصدير", Toast.LENGTH_SHORT).show()
            return
        }
        val types = arrayOf("ملف نسخة احتياطية (.fvault)", "الملفات الأصلية (PDF / DOC / DOCX)")
        android.app.AlertDialog.Builder(this)
            .setTitle("تصدير — اختر الصيغة")
            .setItems(types) { _, which -> showExportScopeDialog(which) }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showExportScopeDialog(type: Int) {
        val items = arrayOf(
            "الكل ($currentTotal كتاب)",
            "المحدد فقط (${selectedIds.size})",
            "عدد معين من الكتب..."
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("تصدير — اختر النطاق")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> doExport(type, Scope.All)
                    1 -> {
                        if (selectedIds.isEmpty()) {
                            Toast.makeText(this, "لم يتم تحديد كتب — فعّل «تحديد وحذف» وحدد الكتب أولاً", Toast.LENGTH_LONG).show()
                        } else {
                            doExport(type, Scope.Selected(selectedIds.toList()))
                        }
                    }
                    else -> showNumberInputDialog(
                        title = "عدد الكتب للتصدير",
                        message = "سيتم تصدير أول هذا العدد حسب الترتيب والفلتر الحالي (المتاح: $currentTotal)",
                        max = currentTotal
                    ) { n -> doExport(type, Scope.FirstN(n)) }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showNumberInputDialog(title: String, message: String, max: Int, onOk: (Int) -> Unit) {
        val input = EditText(this).apply {
            hint = "العدد (1 - $max)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setView(input)
            .setPositiveButton("متابعة") { _, _ ->
                val n = input.text.toString().trim().toIntOrNull()
                if (n == null || n < 1 || n > max) {
                    Toast.makeText(this, "أدخل عدداً بين 1 و $max", Toast.LENGTH_SHORT).show()
                } else {
                    onOk(n)
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun doExport(type: Int, scope: Scope) {
        if (type == 1) { doExportOriginals(scope); return }
        showProgressBar("جارٍ تجهيز الملفات للنسخ الاحتياطي...")
        val q = query; val cat = category; val s = sort
        val expected = expectedCount(scope)
        io.execute {
            try {
                val entries = ArrayList<VaultEntry>()
                val usedVaultNames = HashSet<String>()
                var offset = 0
                while (true) {
                    val chunk = store.pageScope(scope, q, cat, s, offset, 500)
                    if (chunk.isEmpty()) break
                    for (b in chunk) {
                        val ext = b.format.lowercase()
                        if (ext != "pdf" && ext != "doc" && ext != "docx") continue
                        val shaSize = computeBookSha256(b) ?: continue
                        val srcUri = bookSourceUri(b)
                        var name = uniqueVaultEntryName(b)
                        if (!usedVaultNames.add(name)) {
                            var i = 2
                            val dot = name.lastIndexOf('.')
                            val stem = if (dot >= 0) name.substring(0, dot) else name
                            val suffix = if (dot >= 0) name.substring(dot) else ""
                            do { name = "${stem}_$i$suffix"; i++ } while (!usedVaultNames.add(name))
                        }
                        entries.add(VaultEntry(false, name, shaSize.second, shaSize.first, b.addedAt, srcUri))
                    }
                    offset += chunk.size
                    val prepared = entries.size
                    runOnUiThread {
                        updateCountProgress(prepared, expected, "جارٍ تجهيز الملفات للنسخة الاحتياطية... $prepared ملف")
                    }
                    if (chunk.size < 500) break
                }
                if (entries.isEmpty()) {
                    runOnUiThread {
                        hideProgress()
                        Toast.makeText(this, "لا توجد ملفات مدعومة (PDF/DOC/DOCX) في هذا النطاق", Toast.LENGTH_LONG).show()
                    }
                    return@execute
                }
                runOnUiThread {
                    hideProgress()
                    pendingVaultEntries = entries
                    Toast.makeText(this, "تم تجهيز ${entries.size} ملف — اختر مكان النسخة الاحتياطية", Toast.LENGTH_LONG).show()
                    pickCreateVaultLocation()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    hideProgress()
                    Toast.makeText(this, "فشل تجهيز التصدير: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun pickCreateVaultLocation() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
        intent.addCategory(Intent.CATEGORY_OPENABLE)
        intent.setType("application/x-fvault")
        intent.putExtra(Intent.EXTRA_TITLE, "backup-" + System.currentTimeMillis() + ".fvault")
        startActivityForResult(intent, REQUEST_CREATE_VAULT)
    }

    private fun writeVaultToUri(uri: Uri) {
        val entries = pendingVaultEntries ?: return
        showProgressBar("جارٍ كتابة النسخة الاحتياطية...")
        io.execute {
            try {
                val out = contentResolver.openOutputStream(uri, "w")
                if (out == null) throw Exception("لا يمكن فتح مخرج الكتابة")
                try {
                    VaultWriter.writeVault(contentResolver, out, entries, object : VaultWriter.ProgressListener {
                        override fun onProgress(doneBytes: Long, totalBytes: Long, currentFile: String?) {
                            runOnUiThread {
                                updateByteProgress(doneBytes, totalBytes, "جارٍ كتابة النسخة الاحتياطية...", currentFile)
                            }
                        }
                    })
                } finally {
                    try { out.close() } catch (ignored: Exception) {}
                }
                runOnUiThread {
                    hideProgress()
                    Toast.makeText(this, "تم إنشاء نسخة احتياطية (.fvault) بنجاح", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    hideProgress()
                    Toast.makeText(this, "فشل إنشاء النسخة: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun computeBookSha256(b: Book): android.util.Pair<ByteArray, Long>? {
        return try {
            val input = openBookStream(b) ?: return null
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65536)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                total += n
            }
            input.close()
            android.util.Pair(md.digest(), total)
        } catch (e: Exception) {
            null
        }
    }

    private fun bookSourceUri(b: Book): Uri? {
        return when {
            b.path.startsWith("content://") || b.path.startsWith("file://") -> Uri.parse(b.path)
            else -> {
                val f = File(b.path)
                if (f.exists()) Uri.fromFile(f) else null
            }
        }
    }

    private fun openBookStream(b: Book): InputStream? {
        return try {
            when {
                b.path.startsWith("content://") -> contentResolver.openInputStream(Uri.parse(b.path))
                b.path.startsWith("file://") -> FileInputStream(File(Uri.parse(b.path).path ?: ""))
                else -> File(b.path).let { if (it.exists()) FileInputStream(it) else null }
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun uniqueVaultEntryName(b: Book): String {
        var base = b.title.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        if (base.isEmpty()) base = "book"
        if (base.length > 80) base = base.substring(0, 80)
        val ext = b.format.lowercase().ifEmpty { extensionOf(b.path).lowercase() }
        return if (ext.isEmpty()) base else "$base.$ext"
    }

    // ---------------- Export original files (PDF/DOC/DOCX) ----------------

    private fun doExportOriginals(scope: Scope) {
        showProgressBar("جارٍ تجهيز الملفات الأصلية...")
        val q = query; val cat = category; val srt = sort
        val expected = expectedCount(scope)
        io.execute {
            try {
                val books = ArrayList<Book>()
                var offset = 0
                while (true) {
                    val chunk = store.pageScope(scope, q, cat, srt, offset, 500)
                    if (chunk.isEmpty()) break
                    for (b in chunk) {
                        val ext = b.format.lowercase()
                        if (ext != "pdf" && ext != "doc" && ext != "docx") continue
                        val probe = openBookStream(b) ?: continue
                        try { probe.close() } catch (ignored: Exception) {}
                        books.add(b)
                    }
                    offset += chunk.size
                    val prepared = books.size
                    runOnUiThread {
                        updateCountProgress(prepared, expected, "جارٍ تجهيز الملفات الأصلية... $prepared ملف")
                    }
                    if (chunk.size < 500) break
                }
                if (books.isEmpty()) {
                    runOnUiThread {
                        hideProgress()
                        Toast.makeText(this, "لا توجد ملفات مدعومة (PDF/DOC/DOCX) قابلة للقراءة في هذا النطاق", Toast.LENGTH_LONG).show()
                    }
                    return@execute
                }
                runOnUiThread {
                    hideProgress()
                    pendingOriginalBooks = books
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    intent.addCategory(Intent.CATEGORY_DEFAULT)
                    startActivityForResult(intent, REQUEST_EXPORT_ORIGINALS)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    hideProgress()
                    Toast.makeText(this, "فشل تجهيز التصدير: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun mimeForExt(ext: String): String = when (ext.lowercase()) {
        "pdf" -> "application/pdf"
        "doc" -> "application/msword"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        else -> "application/octet-stream"
    }

    private fun exportOriginalsToTree(treeUri: Uri) {
        val books = pendingOriginalBooks ?: return
        showProgressBar("جارٍ تصدير ${books.size} ملف...")
        io.execute {
            var ok = 0
            var failed = 0
            var processed = 0
            try {
                val parentDocId = DocumentsContract.getTreeDocumentId(treeUri)
                val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
                val usedNames = HashSet<String>()
                try {
                    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
                    contentResolver.query(childrenUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                        while (c.moveToNext()) c.getString(0)?.let { usedNames.add(it) }
                    }
                } catch (ignored: Exception) {}
                for (b in books) {
                    processed++
                    if (processed % 10 == 0 || processed == books.size) {
                        val p = processed; val o = ok; val f = failed; val tot = books.size
                        runOnUiThread {
                            updateCountProgress(p, tot, "تصدير $p من $tot ملف — ناجح $o فاشل $f")
                        }
                    }
                    val ext = b.format.lowercase()
                    var name = uniqueVaultEntryName(b)
                    if (!usedNames.add(name)) {
                        var i = 2
                        val dot = name.lastIndexOf('.')
                        val stem = if (dot >= 0) name.substring(0, dot) else name
                        val suffix = if (dot >= 0) name.substring(dot) else ""
                        do { name = "${stem}_$i$suffix"; i++ } while (!usedNames.add(name))
                    }
                    var destUri: Uri? = null
                    try {
                        destUri = DocumentsContract.createDocument(contentResolver, parentDocUri, mimeForExt(ext), name)
                    } catch (ignored: Exception) {}
                    if (destUri == null) { failed++; continue }
                    var copied = false
                    try {
                        val input = openBookStream(b)
                        if (input == null) throw Exception("لا يمكن قراءة الملف")
                        val out = contentResolver.openOutputStream(destUri, "w") ?: throw Exception("لا يمكن الكتابة")
                        try { input.use { inp -> out.use { o -> inp.copyTo(o) } }; copied = true }
                        catch (ex: Exception) { try { out.close() } catch (ignored: Exception) {} ; throw ex }
                    } catch (ignored: Exception) {}
                    if (copied) ok++ else {
                        failed++
                        try { contentResolver.delete(destUri, null, null) } catch (ignored: Exception) {}
                    }
                }
            } catch (e: Exception) {
                failed++
            }
            val okF = ok; val failF = failed
            runOnUiThread {
                hideProgress()
                Toast.makeText(this, if (failF > 0) "تم تصدير $okF ملف (فشل $failF)" else "تم تصدير $okF ملف بنجاح", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------------- Unified import (.fvault) ----------------

    private fun showImportDialog() {
        val types = arrayOf(
            "ملفات كتب / مستندات (PDF, DOC, DOCX)",
            "ملف نسخة احتياطية (.fvault)"
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("استيراد — اختر المصدر")
            .setItems(types) { _, which ->
                if (which == 0) {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, allowedImportMimes)
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    startActivityForResult(intent, 1001)
                } else {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        // صيغة .fvault غير معلنة لدى معظم موفرات التخزين؛
                        // نعرض كل الملفات ون تحقق من الترويسة في الكود (كما في FolderVault)
                        type = "*/*"
                    }
                    startActivityForResult(intent, 1002)
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun queryColumn(uri: Uri, column: String): String? {
        var result: String? = null
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(column)
                    if (idx >= 0) result = c.getString(idx)
                }
            }
        } catch (ignored: Exception) {}
        return result
    }

    private fun querySize(uri: Uri): Long {
        val s = queryColumn(uri, OpenableColumns.SIZE)
        return s?.toLongOrNull() ?: 0L
    }

    private fun importFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val flags = importPersistFlags
        showProgressBar("جارٍ استيراد ${uris.size} ملف...")
        io.execute {
            var inserted = 0
            var skipped = 0
            var processedCount = 0
            val batch = mutableListOf<Book>()
            fun flush() {
                if (batch.isNotEmpty()) {
                    inserted += store.insertBooks(batch)
                    batch.clear()
                }
            }
            for (uri in uris) {
                processedCount++
                if (processedCount % 50 == 0 || processedCount == uris.size) {
                    val pc = processedCount; val ins0 = inserted; val skp0 = skipped; val tot0 = uris.size
                    runOnUiThread {
                        updateCountProgress(pc, tot0, "استيراد $pc من $tot0 ملف — أُضيف $ins0 (تخطي $skp0)")
                    }
                }
                try {
                    if (flags != 0) {
                        try { contentResolver.takePersistableUriPermission(uri, flags) } catch (ignored: Exception) {}
                    }
                    var name = queryColumn(uri, OpenableColumns.DISPLAY_NAME)
                        ?: uri.lastPathSegment ?: "كتاب"
                    var ext = extensionOf(name).lowercase()
                    if (ext.isEmpty()) {
                        ext = when (contentResolver.getType(uri)) {
                            "application/pdf" -> "pdf"
                            "application/msword" -> "doc"
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
                            else -> ""
                        }
                    }
                    if (ext !in setOf("pdf", "doc", "docx")) { skipped++; continue }
                    batch.add(
                        Book(
                            title = name, author = "", category = "",
                            path = uri.toString(), format = ext,
                            size = querySize(uri), addedAt = System.currentTimeMillis()
                        )
                    )
                    if (batch.size >= 500) flush()
                } catch (e: Exception) {
                    skipped++
                }
            }
            flush()
            val ins = inserted; val skp = skipped
            runOnUiThread {
                hideProgress()
                Toast.makeText(
                    this,
                    if (skp > 0) "تم استيراد $ins كتاب (تخطي $skp)" else "تم استيراد $ins كتاب بنجاح",
                    Toast.LENGTH_LONG
                ).show()
                resetList()
                refreshCategories()
            }
        }
    }

    private fun importVaultFlow(uri: Uri) {
        // استعادة سريعة بتمريرة واحدة: لا قراءة تحقق مسبقة كاملة (كانت تقرأ النسخة
        // مرتين وتضاعف زمنها على النسخ الكبيرة 10-100GB). التحقق من بصمة كل ملف
        // يتم أثناء كتابته في restoreAll.
        showProgressBar("جارٍ استعادة النسخة الاحتياطية...")
        io.execute {
            try {
                importVaultRestore(uri)
            } catch (e: Exception) {
                runOnUiThread {
                    hideProgress()
                    Toast.makeText(this, "فشل الاستعادة: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun importVaultRestore(uri: Uri) {
        val targetDir = File(filesDir, "Books/restored_" + System.currentTimeMillis())
        targetDir.mkdirs()
        val factory = object : VaultReader.OutputFactory {
            override fun openOutput(entry: VaultEntry): java.io.OutputStream {
                val f = File(targetDir, entry.relativePath)
                f.parentFile?.mkdirs()
                return FileOutputStream(f)
            }
            override fun discard(entry: VaultEntry) {
                val f = File(targetDir, entry.relativePath)
                f.delete()
            }
        }
        val filter = object : VaultReader.EntryFilter {
            override fun accept(entry: VaultEntry): Boolean {
                if (entry.isFolder) return false
                val ext = extensionOf(entry.relativePath)
                return ext == "pdf" || ext == "doc" || ext == "docx"
            }
        }
        val collected = ArrayList<VaultEntry>()
        val listener = object : VaultReader.ProgressListener {
            override fun onProgress(doneBytes: Long, totalBytes: Long, currentFile: String?) {
                runOnUiThread {
                    updateByteProgress(doneBytes, totalBytes, "جارٍ استعادة النسخة الاحتياطية...", currentFile)
                }
            }
        }
        // يُستدعى من خيط خلفية io؛ openInputStream + restoreAll كلاهما خلفي
        val input = contentResolver.openInputStream(uri)
        if (input == null) {
            runOnUiThread {
                hideProgress()
                Toast.makeText(this, "تعذر فتح ملف النسخة الاحتياطية", Toast.LENGTH_LONG).show()
            }
            return
        }
        var failure: Exception? = null
        var restored = 0
        try {
            restored = VaultReader.restoreAll(input, factory, filter, collected, listener)
        } catch (e: Exception) {
            failure = e
        }
        if (failure == null) {
            val batch = ArrayList<Book>()
            for (e in collected) {
                if (e.isFolder) continue
                val ext = extensionOf(e.relativePath)
                if (ext != "pdf" && ext != "doc" && ext != "docx") continue
                val f = File(targetDir, e.relativePath)
                if (!f.exists() || f.length() == 0L) continue
                batch.add(
                    Book(
                        title = e.relativePath.substringAfterLast('/'),
                        author = "", category = "",
                        path = f.absolutePath,
                        format = ext,
                        size = f.length(),
                        addedAt = System.currentTimeMillis()
                    )
                )
            }
            if (batch.isNotEmpty()) store.insertBooks(batch)
            val n = restored
            runOnUiThread {
                hideProgress()
                Toast.makeText(this, "تم استعادة $n ملف بنجاح", Toast.LENGTH_LONG).show()
                resetList()
                refreshCategories()
            }
        } else {
            runOnUiThread {
                hideProgress()
                Toast.makeText(this, "فشل الاستعادة: ${failure.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------------- المكتبة المشتركة: تنزيل أجزاء fvault من GitHub ----------------

    private data class SharedPart(val name: String, val url: String, val size: Long) {
        val author: String get() = name.substringBefore("__")
    }

    private val sharedBooksApi =
        "https://api.github.com/repos/kemiso334-hub/ShiatiLibrary-Books/releases/latest"

    private fun showSharedLibraryDialog() {
        showProgressBar("جارٍ جلب قائمة المكتبة المشتركة...")
        io.execute {
            try {
                val parts = fetchSharedParts()
                runOnUiThread {
                    hideProgress()
                    if (parts.isEmpty()) {
                        Toast.makeText(this, "لا أجزاء منشورة في المكتبة المشتركة بعد", Toast.LENGTH_LONG).show()
                    } else {
                        showSharedAuthorsDialog(parts)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    hideProgress()
                    Toast.makeText(this, "فشل جلب قائمة المكتبة: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun fetchSharedParts(): List<SharedPart> {
        val conn = NetURL(sharedBooksApi).openConnection() as HttpURLConnection
        conn.setRequestProperty("User-Agent", "ShiatiLibraryVault")
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.connectTimeout = 30000
        conn.readTimeout = 30000
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        val arr = JSONObject(text).optJSONArray("assets") ?: JSONArray()
        val out = ArrayList<SharedPart>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val name = a.optString("name")
            if (!name.lowercase().endsWith(".fvault")) continue
            out.add(SharedPart(name, a.optString("browser_download_url"), a.optLong("size")))
        }
        out.sortBy { it.name }
        return out
    }

    private fun showSharedAuthorsDialog(parts: List<SharedPart>) {
        fun fmtSize(s: Long): String = formatSize(s) ?: "$s بايت"
        val totalSize = parts.sumOf { it.size }
        val labels = ArrayList<String>()
        labels.add("⬇ تنزيل كل الكتب (${parts.size} جزء — ${fmtSize(totalSize)})")
        val byAuthor = parts.groupBy { it.author }
        for ((author, ps) in byAuthor.entries.sortedByDescending { it.value.sumOf { p -> p.size } }) {
            labels.add("$author (${ps.size} جزء — ${fmtSize(ps.sumOf { it.size })})")
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("المكتبة المشتركة — اختر ما تريد تنزيله")
            .setItems(labels.toTypedArray()) { _, which ->
                val selected: List<SharedPart> = if (which == 0) parts else {
                    val author = byAuthor.keys.sortedByDescending { a -> byAuthor[a]!!.sumOf { it.size } }[which - 1]
                    byAuthor[author] ?: parts
                }
                val need = selected.sumOf { it.size }
                android.app.AlertDialog.Builder(this)
                    .setTitle("تنزيل المكتبة المشتركة؟")
                    .setMessage("سيتم تنزيل ${selected.size} جزء (${fmtSize(need)}) واستيراد كتبه في مكتبتك. تأكد من وجود مساحة كافية ومن اتصال مستقر.")
                    .setPositiveButton("تنزيل") { _, _ -> downloadSharedParts(selected) }
                    .setNegativeButton("إلغاء", null)
                    .show()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    // حالة حوار التنزيل المشترك: إيقاف مؤقت/استئناف وإلغاء
    private var sharedDialog: android.app.AlertDialog? = null
    private var sharedMsgView: TextView? = null
    private var sharedBarView: ProgressBar? = null
    private var sharedPauseBtn: Button? = null
    @Volatile private var sharedPaused = false
    @Volatile private var sharedCancelled = false

    private fun showSharedProgressDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        sharedMsgView = TextView(this).apply {
            text = "جارٍ تنزيل المكتبة المشتركة..."
            textSize = 15f
            setTextColor(Color.parseColor("#14231B"))
        }
        container.addView(sharedMsgView)
        sharedBarView = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = true
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, dp(10), 0, dp(10))
            layoutParams = lp
        }
        container.addView(sharedBarView)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sharedPauseBtn = Button(this).apply {
            text = "⏸ إيقاف مؤقت"
            isAllCaps = false
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(dp(4), 0, dp(4), 0)
            layoutParams = lp
            setOnClickListener {
                sharedPaused = !sharedPaused
                text = if (sharedPaused) "▶ استئناف" else "⏸ إيقاف مؤقت"
                if (sharedPaused) sharedMsgView?.text = "موقوف مؤقتاً — اضغط «استئناف» للمتابعة من حيث توقفت"
            }
        }
        row.addView(sharedPauseBtn)
        val cancelBtn = Button(this).apply {
            text = "✕ إلغاء التنزيل"
            isAllCaps = false
            setTextColor(Color.parseColor("#C62828"))
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(dp(4), 0, dp(4), 0)
            layoutParams = lp
            setOnClickListener {
                sharedCancelled = true
                sharedPaused = false
            }
        }
        row.addView(cancelBtn)
        container.addView(row)
        sharedDialog = android.app.AlertDialog.Builder(this)
            .setTitle("المكتبة المشتركة")
            .setView(container)
            .setCancelable(false)
            .create()
        sharedDialog?.show()
    }

    private fun hideSharedProgress() {
        try { sharedDialog?.dismiss() } catch (ignored: Exception) {}
        sharedDialog = null
    }

    private fun updateSharedProgress(done: Long, total: Long, prefix: String, currentFile: String?) {
        val bar = sharedBarView ?: return
        val msg = sharedMsgView ?: return
        if (total > 0) {
            bar.isIndeterminate = false
            val pct = (done * 100 / total).toInt().coerceIn(0, 100)
            bar.progress = pct
            val sb = StringBuilder()
            sb.append(if (sharedPaused) "موقوف مؤقتاً — " else "").append(prefix).append(" ").append(pct).append("%")
            val ds = formatSize(done); val ts = formatSize(total)
            if (ds != null && ts != null) sb.append(" — ").append(ds).append(" / ").append(ts)
            if (!currentFile.isNullOrEmpty()) sb.append("\n").append(currentFile)
            msg.text = sb.toString()
        } else {
            msg.text = prefix
        }
    }

    private fun downloadSharedParts(parts: List<SharedPart>) {
        val totalBytes = parts.sumOf { it.size }
        sharedPaused = false
        sharedCancelled = false
        showSharedProgressDialog()
        io.execute {
            try {
                val available = android.os.StatFs(filesDir.path).availableBytes
                if (available < totalBytes + 100_000_000L) {
                    runOnUiThread {
                        hideSharedProgress()
                        Toast.makeText(this, "لا مساحة كافية على الجهاز لهذه الكتب", Toast.LENGTH_LONG).show()
                    }
                    return@execute
                }
                val cacheDir = File(cacheDir, "shared-parts").apply { mkdirs() }
                val baseDir = File(filesDir, "Books/shared").apply { mkdirs() }
                var downloadedBytes = 0L
                var imported = 0
                for ((idx, part) in parts.withIndex()) {
                    if (sharedCancelled) throw java.io.InterruptedIOException("cancelled")
                    val dest = File(cacheDir, part.name)
                    if (!(dest.exists() && dest.length() == part.size)) {
                        downloadPartResumed(part, dest) { doneInPart ->
                            val overall = downloadedBytes + doneInPart
                            runOnUiThread {
                                updateSharedProgress(overall, totalBytes,
                                    "تنزيل المكتبة المشتركة (جزء ${idx + 1} من ${parts.size})", part.name)
                            }
                        }
                    }
                    if (sharedCancelled) throw java.io.InterruptedIOException("cancelled")
                    downloadedBytes += dest.length()
                    imported += importSharedPart(dest, baseDir) { d, t, cur ->
                        runOnUiThread {
                            updateSharedProgress(d, t,
                                "استيراد جزء ${idx + 1} من ${parts.size}", cur)
                        }
                    }
                    dest.delete()
                }
                runOnUiThread {
                    hideSharedProgress()
                    Toast.makeText(this, "اكتملت المكتبة المشتركة: أُضيف $imported كتاب إلى مكتبتك", Toast.LENGTH_LONG).show()
                    resetList()
                    refreshCategories()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    hideSharedProgress()
                    if (sharedCancelled) {
                        Toast.makeText(this, "أُلغي التنزيل — يمكنك إعادة التنزيل لاحقاً وسيكمل من حيث توقف", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this, "فشل التنزيل/الاستيراد: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun downloadPartResumed(part: SharedPart, dest: File, onProgress: (Long) -> Unit) {
        val existing = if (dest.exists()) dest.length() else 0L
        val conn = NetURL(part.url).openConnection() as HttpURLConnection
        if (existing > 0 && existing < part.size) {
            conn.setRequestProperty("Range", "bytes=$existing-")
        }
        conn.setRequestProperty("User-Agent", "ShiatiLibraryVault")
        conn.connectTimeout = 30000
        conn.readTimeout = 180000
        conn.connect()
        val code = conn.responseCode
        val append = code == 206 && existing > 0
        var done = if (append) existing else 0L
        conn.inputStream.use { input ->
            FileOutputStream(dest, append).use { output ->
                val buf = ByteArray(1024 * 1024)
                var n: Int
                var lastNotify = 0L
                while (input.read(buf).also { n = it } != -1) {
                    while (sharedPaused && !sharedCancelled) {
                        try { Thread.sleep(200) } catch (ie: InterruptedException) { break }
                    }
                    if (sharedCancelled) throw java.io.InterruptedIOException("cancelled")
                    output.write(buf, 0, n)
                    done += n
                    val now = System.currentTimeMillis()
                    if (now - lastNotify >= 120) {
                        onProgress(done)
                        lastNotify = now
                    }
                }
            }
        }
        onProgress(done)
        if (part.size > 0 && dest.length() != part.size) {
            throw java.io.IOException("حجم الجزء ${part.name} غير مكتمل (${dest.length()}/${part.size})")
        }
    }

    private fun importSharedPart(src: File, baseDir: File,
                                 onProgress: (Long, Long, String?) -> Unit): Int {
        val factory = object : VaultReader.OutputFactory {
            override fun openOutput(entry: VaultEntry): java.io.OutputStream {
                val f = File(baseDir, entry.relativePath)
                f.parentFile?.mkdirs()
                return FileOutputStream(f)
            }
            override fun discard(entry: VaultEntry) {
                File(baseDir, entry.relativePath).delete()
            }
        }
        val filter = object : VaultReader.EntryFilter {
            override fun accept(entry: VaultEntry): Boolean {
                if (entry.isFolder) return false
                val ext = extensionOf(entry.relativePath)
                return ext == "pdf" || ext == "doc" || ext == "docx"
            }
        }
        val collected = ArrayList<VaultEntry>()
        val listener = object : VaultReader.ProgressListener {
            override fun onProgress(doneBytes: Long, totalBytes: Long, currentFile: String?) {
                onProgress(doneBytes, totalBytes, currentFile)
            }
        }
        val restored = FileInputStream(src).use { input ->
            VaultReader.restoreAll(input, factory, filter, collected, listener)
        }
        val batch = ArrayList<Book>()
        for (e in collected) {
            if (e.isFolder) continue
            val ext = extensionOf(e.relativePath)
            if (ext != "pdf" && ext != "doc" && ext != "docx") continue
            val f = File(baseDir, e.relativePath)
            if (!f.exists() || f.length() == 0L) continue
            val author = e.relativePath.substringBefore('/')
            val fileName = e.relativePath.substringAfterLast('/')
            val title = fileName.substringBeforeLast('.', fileName)
            batch.add(
                Book(
                    title = title,
                    author = author,
                    category = author,
                    path = f.absolutePath,
                    format = ext,
                    size = f.length(),
                    addedAt = System.currentTimeMillis()
                )
            )
        }
        if (batch.isNotEmpty()) store.insertBooks(batch)
        return restored
    }

    // ---------------- Progress ----------------

    private fun showProgress(message: String) {
        hideProgress()
        progressDialog = ProgressDialog(this).apply {
            setMessage(message)
            setCancelable(false)
            setProgressStyle(ProgressDialog.STYLE_SPINNER)
            show()
        }
    }

    private fun hideProgress() {
        try { progressDialog?.dismiss() } catch (ignored: Exception) {}
        progressDialog = null
    }

    /** شريط تقدم حقيقي (أفقي) بعدّادات، لكل عمليات التصدير/الاستيراد. */
    private fun showProgressBar(message: String) {
        hideProgress()
        progressDialog = ProgressDialog(this).apply {
            setMessage(message)
            setCancelable(false)
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            setIndeterminate(true)
            setMax(100)
            setProgress(0)
            show()
        }
    }

    /** تحديث من البايتات (نسخ fvault قراءة/كتابة). يُستدعى على خيط الواجهة. */
    private fun updateByteProgress(done: Long, total: Long, prefix: String, currentFile: String?) {
        val dlg = progressDialog ?: return
        if (total > 0) {
            dlg.isIndeterminate = false
            dlg.max = 100
            val pct = (done * 100 / total).toInt().coerceIn(0, 100)
            dlg.progress = pct
            val sb = StringBuilder()
            sb.append(prefix).append(" ").append(pct).append("%")
            val ds = formatSize(done); val ts = formatSize(total)
            if (ds != null && ts != null) sb.append(" — ").append(ds).append(" / ").append(ts)
            if (!currentFile.isNullOrEmpty()) sb.append("\n").append(currentFile)
            dlg.setMessage(sb.toString())
        } else if (prefix.isNotEmpty()) {
            dlg.setMessage(prefix)
        }
    }

    /** تحديث من عدّاد الملفات (استيراد/تصدير ملفات أصلية). على خيط الواجهة. */
    private fun updateCountProgress(done: Int, total: Int, message: String) {
        val dlg = progressDialog ?: return
        val t = total.coerceAtLeast(1)
        dlg.isIndeterminate = false
        dlg.max = t
        dlg.progress = done.coerceIn(0, t)
        dlg.setMessage(message)
    }

    private fun expectedCount(scope: Scope): Int = when (scope) {
        Scope.All -> currentTotal
        is Scope.Selected -> scope.ids.size
        is Scope.FirstN -> scope.count
    }

    // ---------------- Activity results ----------------

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001 && resultCode == RESULT_OK) {
            val uris = LinkedHashSet<Uri>()
            data?.data?.let { uris.add(it) }
            data?.clipData?.let { cd -> for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri) }
            val list = uris.toList()
            importPersistFlags = (data?.flags ?: 0) and
                (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            if (list.isEmpty()) return
            if (list.size == 1) {
                importFiles(list)
            } else {
                val items = arrayOf("الكل (${list.size} ملف)", "عدد معين من الملفات...")
                android.app.AlertDialog.Builder(this)
                    .setTitle("استيراد الملفات — اختر النطاق")
                    .setItems(items) { _, which ->
                        if (which == 0) {
                            importFiles(list)
                        } else {
                            showNumberInputDialog(
                                "عدد الملفات للاستيراد",
                                "سيتم استيراد أول هذا العدد من الملفات المختارة (المتاح: ${list.size})",
                                list.size
                            ) { n -> importFiles(list.take(n)) }
                        }
                    }
                    .setNegativeButton("إلغاء", null)
                    .show()
            }
        }
        if (requestCode == 1002 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            importVaultFlow(uri)
        }
        if (requestCode == REQUEST_CREATE_VAULT && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            writeVaultToUri(uri)
        }
        if (requestCode == REQUEST_EXPORT_ORIGINALS && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            exportOriginalsToTree(uri)
        }
        if (requestCode == 1003 && resultCode == RESULT_OK) {
            // Re-link an existing book whose URI permission expired.
            // Only path/format change; title/author/category are preserved.
            val uri = data?.data
            val targetId = pendingRelinkId
            pendingRelinkId = null
            if (uri != null && targetId != null) {
                val flags = (data?.flags ?: 0) and
                    (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                if (flags != 0) {
                    try { contentResolver.takePersistableUriPermission(uri, flags) } catch (ignored: Exception) {}
                }
                val pickedName = queryColumn(uri, OpenableColumns.DISPLAY_NAME)
                val afterDot = pickedName?.substringAfterLast('.', "") ?: ""
                val newFormat = if (afterDot.isNotEmpty()) afterDot.lowercase() else "pdf"
                val newPath = uri.toString()
                io.execute {
                    store.updatePath(targetId, newPath, newFormat)
                    val updated = store.bookById(targetId)
                    runOnUiThread {
                        if (updated != null) adapter.updateBook(updated)
                        Toast.makeText(this, "تم ربط الملف بالكتاب بنجاح", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    // ================= مسح تلقائي للملفات في الهاتف =================

    /** يبحث عن ملفات PDF/DOC/DOCX في التخزين المشترك ويضيف الجديد منها للمكتبة. */
    private fun scanAndImportLocalPdfs(silent: Boolean) {
        io.execute {
            try {
                // إزالة التكرارات الموجودة مسبقاً (نفس العنوان والحجم)
                val removed = store.removeDuplicates()
                val found = collectLocalPdfFiles()
                val existing = store.allPaths()
                val officeExt = setOf("pdf","doc","docx","xls","xlsx","ppt","pptx","odt","ods","odp","rtf","txt")
                val newBooks = mutableListOf<Book>()
                var skipped = 0
                for (f in found) {
                    val ext = f.path.substringAfterLast('.', "").lowercase()
                    // detect PDF by content if no extension
                    val isPdfContent = if (ext !in officeExt) {
                        try {
                            val buf = ByteArray(5)
                            java.io.File(f.path).inputStream().use { it.read(buf) }
                            String(buf) == "%PDF-"
                        } catch (e: Exception) { false }
                    } else false
                    val format = when {
                        isPdfContent -> "pdf"
                        ext in officeExt -> ext
                        else -> continue  // skip unknown formats
                    }
                    if (f.path in existing) { skipped++; continue }
                    val dot = f.name.lastIndexOf('.')
                    val title = if (dot > 0) f.name.substring(0, dot) else f.name
                    newBooks.add(Book(
                        title = title, author = "", category = "",
                        path = f.path, format = format,
                        size = f.size, addedAt = System.currentTimeMillis()
                    ))
                }
                var inserted = 0
                if (newBooks.isNotEmpty()) inserted = store.insertBooks(newBooks)
                runOnUiThread {
                    hideProgress()
                    if (!silent) {
                        Toast.makeText(
                            this,
                            "تم التحديث: أُضيف $inserted كتاب جديد (تخطي $skipped موجود مسبقاً، إزالة $removed تكرار من أصل ${found.size} ملف)",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    resetList()
                    refreshCategories()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    hideProgress()
                    if (!silent) {
                        Toast.makeText(this, "فشل مسح الهاتف: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    /** يجمع ملفات PDF/DOC/DOCX من التخزين المشترك باستخدام File traversal (أكثر موثوقية من MediaStore). */
    private fun collectLocalPdfFiles(): MutableList<PdfFileInfo> {
        val out = mutableListOf<PdfFileInfo>()
        val seenPaths = mutableSetOf<String>()
        val seenTitleSize = mutableSetOf<String>()
        val roots = listOf(
            java.io.File("/sdcard/Download/كتبي"),
            java.io.File("/sdcard/Download"),
            java.io.File("/storage/emulated/0/Download/كتبي"),
            java.io.File("/storage/emulated/0/Download"),
        )
        val allowedExt = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
                              "odt", "ods", "odp", "rtf", "txt")
        for (root in roots) {
            if (!root.exists() || !root.isDirectory) continue
            try {
                root.walkTopDown().forEach { f ->
                    if (!f.isFile) return@forEach
                    val ext = f.extension.lowercase()
                    // detect PDF by magic bytes even without .pdf extension
                    val isPdfByContent = try {
                        val buf = ByteArray(5)
                        f.inputStream().use { it.read(buf) }
                        String(buf) == "%PDF-"
                    } catch (e: Exception) { false }
                    val isOfficeExt = ext in allowedExt
                    if (!isPdfByContent && !isOfficeExt) return@forEach
                    // استخدام canonicalPath لتجنب التكرار (sdcard vs storage/emulated/0)
                    val canon = try { f.canonicalPath } catch (e: Exception) { f.absolutePath }
                    if (canon in seenPaths) return@forEach
                    // dedup by title+size to catch exact duplicates at different paths
                    val key = "${f.name.lowercase()}_${f.length()}"
                    if (key in seenTitleSize) return@forEach
                    seenPaths.add(canon)
                    seenTitleSize.add(key)
                    out.add(PdfFileInfo(f.name, canon, f.length()))
                }
            } catch (e: Exception) {
                // تجاهل أخطاء المسح (مثل Permission denied) وتابع
            }
        }
        return out
    }

    private data class PdfFileInfo(val name: String, val path: String, val size: Long)

    // ================= إذن الوصول إلى جميع الملفات (Android 11+) =================

    /** يظهر تنبيه طلب الإذن ويفتح إعدادات "جميع الملفات" للتطبيق. */
    private fun showStoragePermissionNeeded() {
        runOnUiThread {
            android.app.AlertDialog.Builder(this)
                .setTitle("إذن الوصول إلى الملفات مطلوب")
                .setMessage("لتتمكن المكتبة من مسح الهاتف وعرض ملفات PDF تلقائياً، يرجى منح الإعداد > التطبيقات > شيعتي فولت > جميع الملفات.")
                .setPositiveButton("فتح الإعدادات") { _, _ ->
                    val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                        .addCategory(Intent.CATEGORY_DEFAULT)
                        .setData(Uri.parse("package:${packageName}"))
                    startActivity(intent)
                }
                .setNegativeButton("بعد ذلك", null)
                .setCancelable(false)
                .show()
        }
    }

    companion object {
        const val PAGE_SIZE = 60
        const val FILE_PROVIDER_AUTHORITY = "com.shiati.libraryvault.fileprovider"
        const val REQUEST_CREATE_VAULT = 1004
        const val REQUEST_EXPORT_ORIGINALS = 1005
    }
}
