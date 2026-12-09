package com.example.deeprecover

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors

enum class Kind { PHOTO, VIDEO, OTHER }

data class Item(
    val name: String,
    val size: Long,
    val modified: Long,
    val uri: Uri?,
    val file: File?,
    val kind: Kind,
    val ext: String
) {
    val key: String get() = uri?.toString() ?: file?.path ?: name
}

class SquareImageView(c: Context) : ImageView(c) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, widthMeasureSpec)
    }
}

class Holder(val iv: SquareImageView, val chk: TextView, val lbl: TextView)

class MainActivity : Activity() {

    private val photoExt = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp")
    private val videoExt = setOf("mp4", "3gp", "mkv", "mov", "webm", "avi")
    private val otherExt = setOf("mp3", "m4a", "opus", "aac", "wav", "amr", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt")
    private val oddExt = setOf("tmp", "cache", "thumb", "dat", "bin", "bak", "temp", "img", "0", "1", "2")

    private val all = ArrayList<Item>()
    private val shown = ArrayList<Item>()
    private val selected = HashSet<String>()
    private var filter: Kind? = null
    private var sortBySize = true
    private var showSmall = false
    @Volatile private var scanId = 0
    private var askedAllFiles = false

    private val pool = Executors.newFixedThreadPool(4)
    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8 / 1024).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    private lateinit var grid: GridView
    private lateinit var adapter: GridAdapter
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var recoverBtn: Button
    private lateinit var sortBtn: Button
    private lateinit var smallBtn: Button
    private val filterBtns = ArrayList<Button>()
    private val filterKinds: List<Kind?> = listOf(null, Kind.PHOTO, Kind.VIDEO, Kind.OTHER)

    // ---------------- UI ----------------
    private fun mkBtn(t: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = t
        b.textSize = 11f
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        b.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        return b
    }

    private fun row(vararg v: View): LinearLayout {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        for (x in v) r.addView(x)
        return r
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.parseColor("#121212"))
        root.setPadding(8, 48, 8, 8)

        val title = TextView(this)
        title.text = "Deep Recover"
        title.setTextColor(Color.WHITE)
        title.textSize = 20f
        title.setTypeface(null, Typeface.BOLD)
        root.addView(title)

        root.addView(row(
            mkBtn("Quick Scan") { startScan(0) },
            mkBtn("Deep Scan") { startScan(1) },
            mkBtn("Chat Media") { startScan(2) }
        ))

        val names = listOf("All", "Photos", "Videos", "Other")
        for (i in names.indices) {
            val b = mkBtn(names[i]) { setFilter(filterKinds[i]) }
            filterBtns.add(b)
        }
        root.addView(row(filterBtns[0], filterBtns[1], filterBtns[2], filterBtns[3]))

        sortBtn = mkBtn("Sort: Size") { toggleSort() }
        smallBtn = mkBtn("Chhoti files: OFF") { toggleSmall() }
        root.addView(row(sortBtn, smallBtn, mkBtn("Permission") { askPermissions() }))

        status = TextView(this)
        status.setTextColor(Color.LTGRAY)
        status.textSize = 12f
        status.text = "Pehle Permission dabayein, phir Scan chalayein."
        root.addView(status)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progress.isIndeterminate = true
        progress.visibility = View.GONE
        root.addView(progress)

        grid = GridView(this)
        grid.numColumns = 3
        grid.horizontalSpacing = 4
        grid.verticalSpacing = 4
        grid.stretchMode = GridView.STRETCH_COLUMN_WIDTH
        adapter = GridAdapter()
        grid.adapter = adapter
        grid.setOnItemClickListener { _, _, pos, _ -> toggle(shown[pos]) }
        grid.setOnItemLongClickListener { _, _, pos, _ -> preview(shown[pos]); true }
        root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        recoverBtn = mkBtn("Recover (0)") { recoverItems(all.filter { selected.contains(it.key) }) }
        root.addView(row(mkBtn("Select all") { selectAll() }, recoverBtn))

        setContentView(root)
        setFilter(null)
        askPermissions()
    }

    override fun onDestroy() {
        super.onDestroy()
        scanId++
        pool.shutdownNow()
    }

    // ---------------- permissions ----------------
    private fun askPermissions() {
        val p = if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        requestPermissions(p, 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        openAllFilesSettings()
    }

    private fun openAllFilesSettings() {
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager() && !askedAllFiles) {
            askedAllFiles = true
            Toast.makeText(this, "Deep Recover ke saamne switch ON karein", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            status.text = "All files access abhi OFF hai. Permission dabayein aur switch ON karein."
        }
    }

    // ---------------- filters / sort ----------------
    private fun setFilter(k: Kind?) {
        filter = k
        for (i in filterBtns.indices) filterBtns[i].alpha = if (filterKinds[i] == k) 1f else 0.5f
        applyFilter()
    }

    private fun toggleSort() {
        sortBySize = !sortBySize
        sortBtn.text = if (sortBySize) "Sort: Size" else "Sort: Date"
        applyFilter()
    }

    private fun toggleSmall() {
        showSmall = !showSmall
        smallBtn.text = if (showSmall) "Chhoti files: ON" else "Chhoti files: OFF"
        applyFilter()
    }

    private fun applyFilter() {
        shown.clear()
        val minSize = if (showSmall) 0L else 8L * 1024
        for (i in all) {
            if (filter != null && i.kind != filter) continue
            if (i.kind != Kind.OTHER && i.size < minSize) continue
            shown.add(i)
        }
        if (sortBySize) shown.sortByDescending { it.size } else shown.sortByDescending { it.modified }
        adapter.notifyDataSetChanged()
        updateBar()
    }

    private fun updateBar() {
        recoverBtn.text = "Recover (${selected.size})"
        status.text = "${shown.size} files dikh rahi hain (kul ${all.size}) - ${selected.size} selected"
    }

    private fun toggle(item: Item) {
        if (!selected.remove(item.key)) selected.add(item.key)
        adapter.notifyDataSetChanged()
        updateBar()
    }

    private fun selectAll() {
        val allSelected = shown.isNotEmpty() && shown.all { selected.contains(it.key) }
        if (allSelected) shown.forEach { selected.remove(it.key) } else shown.forEach { selected.add(it.key) }
        adapter.notifyDataSetChanged()
        updateBar()
    }

    // ---------------- grid adapter ----------------
    inner class GridAdapter : BaseAdapter() {
        override fun getCount(): Int = shown.size
        override fun getItem(position: Int): Any = shown[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = shown[position]
            val h: Holder
            val cell: View
            if (convertView == null) {
                val f = FrameLayout(this@MainActivity)
                val iv = SquareImageView(this@MainActivity)
                iv.scaleType = ImageView.ScaleType.CENTER_CROP
                iv.setBackgroundColor(Color.parseColor("#2A2A2A"))
                val lbl = TextView(this@MainActivity)
                lbl.setTextColor(Color.WHITE)
                lbl.textSize = 10f
                lbl.setBackgroundColor(Color.parseColor("#99000000"))
                lbl.setPadding(6, 2, 6, 2)
                val chk = TextView(this@MainActivity)
                chk.textSize = 18f
                chk.setPadding(12, 2, 12, 2)
                f.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                f.addView(lbl, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
                f.addView(chk, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
                h = Holder(iv, chk, lbl)
                f.tag = h
                cell = f
            } else {
                cell = convertView
                h = convertView.tag as Holder
            }
            val sel = selected.contains(item.key)
            h.chk.text = if (sel) "✔" else "○"
            h.chk.setTextColor(if (sel) Color.GREEN else Color.WHITE)
            h.chk.setBackgroundColor(Color.parseColor(if (sel) "#AA000000" else "#55000000"))
            h.iv.alpha = if (sel) 0.55f else 1f
            val prefix = when (item.kind) {
                Kind.VIDEO -> "▶ "
                Kind.OTHER -> item.ext.uppercase() + " "
                else -> ""
            }
            h.lbl.text = prefix + fmtSize(item.size)
            loadThumb(item, h.iv)
            return cell
        }
    }

    private fun fmtSize(b: Long): String =
        if (b >= 1048576) String.format("%.1f MB", b / 1048576.0) else "${b / 1024} KB"

    // ---------------- thumbnails ----------------
    private fun loadThumb(item: Item, iv: ImageView) {
        val key = item.key
        iv.tag = key
        if (item.kind == Kind.OTHER) { iv.setImageDrawable(null); return }
        val c = cache.get(key)
        if (c != null) { iv.setImageBitmap(c); return }
        iv.setImageDrawable(null)
        pool.execute {
            val bmp = makeThumb(item, 320)
            if (bmp != null) {
                cache.put(key, bmp)
                runOnUiThread { if (iv.tag == key) iv.setImageBitmap(bmp) }
            }
        }
    }

    private fun makeThumb(item: Item, size: Int): Bitmap? {
        try {
            val u = item.uri
            if (u != null) {
                if (Build.VERSION.SDK_INT >= 29) {
                    try { return contentResolver.loadThumbnail(u, Size(size, size), null) } catch (e: Exception) { }
                }
                val o = BitmapFactory.Options()
                o.inSampleSize = 4
                return contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, o) }
            }
            val f = item.file ?: return null
            if (item.kind == Kind.VIDEO) {
                return if (Build.VERSION.SDK_INT >= 29)
                    ThumbnailUtils.createVideoThumbnail(f, Size(size, size), null)
                else
                    @Suppress("DEPRECATION") ThumbnailUtils.createVideoThumbnail(f.path, MediaStore.Images.Thumbnails.MINI_KIND)
            }
            if (item.kind == Kind.PHOTO) return decodeFile(f.path, size)
        } catch (e: Exception) { }
        return null
    }

    private fun decodeFile(path: String, size: Int): Bitmap? {
        val o = BitmapFactory.Options()
        o.inJustDecodeBounds = true
        BitmapFactory.decodeFile(path, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var s = 1
        while (o.outWidth / (s * 2) >= size && o.outHeight / (s * 2) >= size) s *= 2
        val o2 = BitmapFactory.Options()
        o2.inSampleSize = s
        return BitmapFactory.decodeFile(path, o2)
    }

    // ---------------- preview ----------------
    private fun preview(item: Item) {
        val iv = ImageView(this)
        iv.scaleType = ImageView.ScaleType.FIT_CENTER
        iv.setBackgroundColor(Color.BLACK)
        iv.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1000)
        AlertDialog.Builder(this)
            .setTitle(item.name + "  (" + fmtSize(item.size) + ")")
            .setView(iv)
            .setPositiveButton("Recover") { _, _ -> recoverItems(listOf(item)) }
            .setNegativeButton("Close", null)
            .show()
        if (item.kind == Kind.OTHER) return
        pool.execute {
            val b = makeThumb(item, 1600)
            runOnUiThread {
                if (b != null) iv.setImageBitmap(b)
                else Toast.makeText(this, "Preview nahi ban saka (file kharab ho sakti hai)", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ---------------- helpers ----------------
    private fun kindOfExt(ext: String): Kind? = when {
        ext in photoExt -> Kind.PHOTO
        ext in videoExt -> Kind.VIDEO
        ext in otherExt -> Kind.OTHER
        else -> null
    }

    private fun sniff(f: File): Pair<Kind, String>? {
        try {
            FileInputStream(f).use { s ->
                val b = ByteArray(12)
                val n = s.read(b)
                if (n < 12) return null
                val head = String(b, Charsets.ISO_8859_1)
                if (head.startsWith("\u00FF\u00D8\u00FF")) return Pair(Kind.PHOTO, "jpg")
                if (head.startsWith("\u0089PNG")) return Pair(Kind.PHOTO, "png")
                if (head.startsWith("GIF8")) return Pair(Kind.PHOTO, "gif")
                if (head.startsWith("RIFF") && head.substring(8, 12) == "WEBP") return Pair(Kind.PHOTO, "webp")
                if (head.substring(4, 8) == "ftyp") return Pair(Kind.VIDEO, "mp4")
            }
        } catch (e: Exception) { }
        return null
    }

    // ---------------- scanning ----------------
    private fun startScan(mode: Int) {
        val id = ++scanId
        all.clear()
        selected.clear()
        applyFilter()
        progress.visibility = View.VISIBLE
        status.text = "Scan chal raha hai..."
        Thread {
            val found = ArrayList<Item>()
            try {
                when (mode) {
                    0 -> scanQuick(found)
                    1 -> scanDeep(found, id)
                    else -> scanChat(found, id)
                }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Error: ${e.message}" }
            }
            runOnUiThread {
                if (id == scanId) {
                    all.clear()
                    all.addAll(found)
                    progress.visibility = View.GONE
                    applyFilter()
                    if (found.isEmpty()) {
                        status.text = "Kuch nahi mila. Check karein: All files access ON hai? Doosra scan try karein."
                    }
                }
            }
        }.start()
    }

    private fun tick(found: ArrayList<Item>, id: Int) {
        if (found.size % 100 == 0) {
            val snap = ArrayList(found)
            runOnUiThread {
                if (id == scanId) {
                    all.clear()
                    all.addAll(snap)
                    applyFilter()
                }
            }
        }
    }

    private fun scanQuick(found: ArrayList<Item>) {
        if (Build.VERSION.SDK_INT < 30) {
            runOnUiThread { status.text = "Quick Scan Android 11+ par chalta hai. Deep Scan try karein." }
            return
        }
        val bases = listOf(
            Pair(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Kind.PHOTO),
            Pair(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, Kind.VIDEO)
        )
        for (pr in bases) {
            val args = Bundle()
            args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
            val cur = contentResolver.query(
                pr.first,
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.DATE_MODIFIED
                ),
                args, null
            )
            cur?.use { c ->
                while (c.moveToNext()) {
                    val nm = c.getString(1) ?: "unknown"
                    found.add(Item(
                        nm, c.getLong(2), c.getLong(3) * 1000,
                        ContentUris.withAppendedId(pr.first, c.getLong(0)),
                        null, pr.second, nm.substringAfterLast('.', "").lowercase()
                    ))
                }
            }
        }
    }

    private fun roots(): List<File> {
        val list = ArrayList<File>()
        list.add(Environment.getExternalStorageDirectory())
        val st = File("/storage").listFiles()
        if (st != null) {
            for (d in st) {
                if (d.name != "emulated" && d.name != "self" && d.isDirectory) list.add(d)
            }
        }
        return list
    }

    private fun scanDeep(found: ArrayList<Item>, id: Int) {
        for (r in roots()) walkDeep(r, 0, found, id)
    }

    private fun walkDeep(dir: File, depth: Int, found: ArrayList<Item>, id: Int) {
        if (depth > 10 || id != scanId) return
        val kids = dir.listFiles() ?: return
        for (k in kids) {
            if (id != scanId) return
            if (k.isDirectory) { walkDeep(k, depth + 1, found, id); continue }
            val len = k.length()
            if (len < 1024) continue
            val name = k.name
            val path = k.path.lowercase()
            val ext = k.extension.lowercase()
            val trashy = path.contains("trash") || path.contains("recycle") ||
                path.contains("thumbnail") || path.contains("recently") ||
                name.startsWith(".trashed-") || name.startsWith(".pending-")
            var kind = kindOfExt(ext)
            var useExt = ext
            var include = false
            if (kind != null) {
                include = trashy || name.startsWith(".")
            } else if ((ext.isEmpty() || ext in oddExt) && len >= 8192) {
                val s = sniff(k)
                if (s != null) { kind = s.first; useExt = s.second; include = true }
            }
            if (include && kind != null) {
                found.add(Item(name, len, k.lastModified(), null, k, kind, useExt))
                tick(found, id)
            }
        }
    }

    private fun scanChat(found: ArrayList<Item>, id: Int) {
        val base = Environment.getExternalStorageDirectory()
        val dirs = listOf("Android/media", "WhatsApp", "Telegram", "Download")
        for (d in dirs) walkChat(File(base, d), 0, found, id)
    }

    private fun walkChat(dir: File, depth: Int, found: ArrayList<Item>, id: Int) {
        if (depth > 12 || id != scanId) return
        val kids = dir.listFiles() ?: return
        for (k in kids) {
            if (id != scanId) return
            if (k.isDirectory) { walkChat(k, depth + 1, found, id); continue }
            val len = k.length()
            if (len < 1024) continue
            val ext = k.extension.lowercase()
            val kind = kindOfExt(ext) ?: continue
            found.add(Item(k.name, len, k.lastModified(), null, k, kind, ext))
            tick(found, id)
        }
    }

    // ---------------- recover ----------------
    private fun recoverItems(list: List<Item>) {
        if (list.isEmpty()) {
            Toast.makeText(this, "Pehle kuch select karein", Toast.LENGTH_SHORT).show()
            return
        }
        val uris = list.mapNotNull { it.uri }
        if (uris.isNotEmpty() && Build.VERSION.SDK_INT >= 30) {
            try {
                val pi = MediaStore.createTrashRequest(contentResolver, uris, false)
                startIntentSenderForResult(pi.intentSender, 101, null, 0, 0, 0)
            } catch (e: Exception) {
                Toast.makeText(this, "Restore error: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        val files = list.filter { it.file != null }
        if (files.isEmpty()) return
        status.text = "Recover ho raha hai..."
        pool.execute {
            var ok = 0
            for (item in files) {
                try {
                    val topDir = when (item.kind) {
                        Kind.PHOTO -> Environment.DIRECTORY_PICTURES
                        Kind.VIDEO -> Environment.DIRECTORY_MOVIES
                        Kind.OTHER -> Environment.DIRECTORY_DOCUMENTS
                    }
                    val out = File(Environment.getExternalStoragePublicDirectory(topDir), "Recovered")
                    out.mkdirs()
                    var clean = item.name.replace(Regex("^\\.(trashed|pending)-\\d+-"), "").trimStart('.')
                    if (clean.isBlank()) clean = "recovered_" + System.currentTimeMillis()
                    if (kindOfExt(clean.substringAfterLast('.', "").lowercase()) == null) {
                        clean = clean + "." + (if (item.ext.isNotEmpty()) item.ext else "jpg")
                    }
                    var dest = File(out, clean)
                    if (dest.exists()) dest = File(out, System.currentTimeMillis().toString() + "_" + clean)
                    item.file!!.copyTo(dest)
                    MediaScannerConnection.scanFile(this, arrayOf(dest.path), null, null)
                    ok++
                } catch (e: Exception) { }
            }
            runOnUiThread {
                Toast.makeText(this, "$ok files recover ho gayin (Pictures / Movies / Documents ke 'Recovered' folder mein)", Toast.LENGTH_LONG).show()
                updateBar()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 101) {
            Toast.makeText(
                this,
                if (resultCode == RESULT_OK) "Trash se restore ho gaya (Gallery mein dekhein)" else "Restore cancel hua",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
