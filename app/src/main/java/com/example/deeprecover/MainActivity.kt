package com.example.deeprecover

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContentUris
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
import android.os.StrictMode
import android.provider.MediaStore
import android.provider.Settings
import android.util.LruCache
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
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
import java.io.RandomAccessFile
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Executors

enum class Kind { PHOTO, VIDEO, OTHER }

data class Item(
    val name: String,
    val size: Long,
    val modified: Long,
    val uri: Uri?,
    val file: File?,
    val kind: Kind,
    val ext: String,
    val offset: Long = -1L,
    val length: Long = 0L
) {
    val carved: Boolean get() = offset >= 0
    val key: String
        get() = uri?.toString() ?: (if (file != null) (file.path + (if (offset >= 0) "#$offset" else "")) else name)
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
    private val dbExt = setOf("db", "sqlite", "cache", "dat", "tmp", "bin", "thumb", "temp", "bak")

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

    // viewer state
    private var viewIdx = 0
    private var viewToken = 0
    private var vLastX = 0f
    private var vLastY = 0f
    private lateinit var viewIv: ImageView
    private lateinit var viewInfo: TextView
    private lateinit var viewSelBtn: Button
    private lateinit var viewOpenBtn: Button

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
        StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().build())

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
            mkBtn("Quick") { startScan(0) },
            mkBtn("Deep") { startScan(1) },
            mkBtn("Full") { startScan(2) },
            mkBtn("Chat") { startScan(3) }
        ))

        val names = listOf("All", "Photos", "Videos", "Other")
        for (i in names.indices) {
            filterBtns.add(mkBtn(names[i]) { setFilter(filterKinds[i]) })
        }
        root.addView(row(filterBtns[0], filterBtns[1], filterBtns[2], filterBtns[3]))

        sortBtn = mkBtn("Sort: Size") { toggleSort() }
        smallBtn = mkBtn("Tiny files: OFF") { toggleSmall() }
        root.addView(row(sortBtn, smallBtn, mkBtn("Permission") { askPermissions() }))

        status = TextView(this)
        status.setTextColor(Color.LTGRAY)
        status.textSize = 12f
        status.text = "Tap Permission first, then run a scan.\n" +
            "Quick = Recycle Bin | Deep = hidden/trash/cache folders\n" +
            "Full = Deep + carving inside thumbnail databases (slowest, finds the most)\n" +
            "Chat = WhatsApp/Telegram/Download media"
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
        grid.setOnItemClickListener { _, _, pos, _ -> openViewer(pos) }
        grid.setOnItemLongClickListener { _, _, pos, _ -> toggle(shown[pos]); true }
        root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        recoverBtn = mkBtn("Recover (0)") { recoverItems(all.filter { selected.contains(it.key) }) }
        root.addView(row(mkBtn("Select all") { selectAll() }, recoverBtn))

        setContentView(root)
        setFilter(null)
        status.text = status.text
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
            Toast.makeText(this, "Turn ON the switch next to Deep Recover", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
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
        smallBtn.text = if (showSmall) "Tiny files: ON" else "Tiny files: OFF"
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
        status.text = "${shown.size} files shown (${all.size} total) - ${selected.size} selected\n" +
            "Tap = view  |  Tap the circle or long-press = select"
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
                chk.textSize = 20f
                chk.setPadding(20, 8, 20, 20)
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
            h.chk.setOnClickListener { toggle(item) }
            h.iv.alpha = if (sel) 0.55f else 1f
            val prefix = when {
                item.carved -> "◆ "
                item.kind == Kind.VIDEO -> "▶ "
                item.kind == Kind.OTHER -> item.ext.uppercase() + " "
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
            if (item.carved) {
                val bytes = readSlice(f, item.offset, item.length.toInt()) ?: return null
                return decodeBytes(bytes, size)
            }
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

    private fun decodeBytes(b: ByteArray, size: Int): Bitmap? {
        val o = BitmapFactory.Options()
        o.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(b, 0, b.size, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var s = 1
        while (o.outWidth / (s * 2) >= size && o.outHeight / (s * 2) >= size) s *= 2
        val o2 = BitmapFactory.Options()
        o2.inSampleSize = s
        return BitmapFactory.decodeByteArray(b, 0, b.size, o2)
    }

    private fun readSlice(f: File, off: Long, len: Int): ByteArray? {
        try {
            RandomAccessFile(f, "r").use { r ->
                val b = ByteArray(len)
                r.seek(off)
                r.readFully(b)
                return b
            }
        } catch (e: Exception) { }
        return null
    }

    // ---------------- full screen viewer ----------------
    private fun openViewer(start: Int) {
        if (shown.isEmpty() || start < 0 || start >= shown.size) return
        viewIdx = start
        val d = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val frame = FrameLayout(this)
        frame.setBackgroundColor(Color.BLACK)

        viewIv = ImageView(this)
        viewIv.scaleType = ImageView.ScaleType.FIT_CENTER
        frame.addView(viewIv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        viewInfo = TextView(this)
        viewInfo.setTextColor(Color.WHITE)
        viewInfo.textSize = 12f
        viewInfo.setBackgroundColor(Color.parseColor("#99000000"))
        viewInfo.setPadding(24, 56, 24, 16)
        frame.addView(viewInfo, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        viewSelBtn = mkBtn("Select") {
            if (viewIdx < shown.size) {
                val it0 = shown[viewIdx]
                if (!selected.remove(it0.key)) selected.add(it0.key)
                viewSelBtn.text = if (selected.contains(it0.key)) "Selected ✔" else "Select"
            }
        }
        viewOpenBtn = mkBtn("Open") { if (viewIdx < shown.size) openExternally(shown[viewIdx]) }
        val bar = row(
            mkBtn("◀ Prev") { stepViewer(-1) },
            viewSelBtn,
            mkBtn("Recover") { if (viewIdx < shown.size) recoverItems(listOf(shown[viewIdx])) },
            viewOpenBtn,
            mkBtn("Next ▶") { stepViewer(1) },
            mkBtn("✕") { d.dismiss() }
        )
        bar.setBackgroundColor(Color.parseColor("#CC000000"))
        bar.setPadding(4, 8, 4, 32)
        frame.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (viewIv.scaleX > 1.05f) return false
                if (Math.abs(velocityX) > Math.abs(velocityY) && Math.abs(velocityX) > 900f) {
                    stepViewer(if (velocityX < 0) 1 else -1)
                    return true
                }
                return false
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val s = if (viewIv.scaleX > 1.05f) 1f else 2.5f
                viewIv.scaleX = s
                viewIv.scaleY = s
                viewIv.translationX = 0f
                viewIv.translationY = 0f
                return true
            }
        })
        val sgd = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val s = (viewIv.scaleX * detector.scaleFactor).coerceIn(1f, 6f)
                viewIv.scaleX = s
                viewIv.scaleY = s
                return true
            }
        })
        viewIv.setOnTouchListener { _, ev ->
            sgd.onTouchEvent(ev)
            gd.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_POINTER_UP) {
                vLastX = ev.x
                vLastY = ev.y
            } else if (ev.actionMasked == MotionEvent.ACTION_MOVE && !sgd.isInProgress &&
                viewIv.scaleX > 1.05f && ev.pointerCount == 1) {
                viewIv.translationX = viewIv.translationX + (ev.x - vLastX)
                viewIv.translationY = viewIv.translationY + (ev.y - vLastY)
                vLastX = ev.x
                vLastY = ev.y
            }
            true
        }

        d.setContentView(frame)
        d.setOnDismissListener {
            viewToken++
            adapter.notifyDataSetChanged()
            updateBar()
        }
        d.show()
        showViewer()
    }

    private fun stepViewer(delta: Int) {
        if (shown.isEmpty()) return
        viewIdx = (viewIdx + delta).coerceIn(0, shown.size - 1)
        showViewer()
    }

    private fun showViewer() {
        if (viewIdx >= shown.size) return
        val item = shown[viewIdx]
        val tag = ++viewToken
        viewIv.scaleX = 1f
        viewIv.scaleY = 1f
        viewIv.translationX = 0f
        viewIv.translationY = 0f
        viewIv.setImageDrawable(null)
        val kindTxt = when (item.kind) {
            Kind.PHOTO -> "Photo"
            Kind.VIDEO -> "Video"
            Kind.OTHER -> item.ext.uppercase()
        }
        val fl = item.file
        val where = if (fl != null) (fl.parent ?: "") else "(Recycle Bin)"
        val carvedTxt = if (item.carved) "   [carved thumbnail]" else ""
        viewInfo.text = "${viewIdx + 1} / ${shown.size}   $kindTxt   ${fmtSize(item.size)}$carvedTxt\n${item.name}\n$where"
        viewSelBtn.text = if (selected.contains(item.key)) "Selected ✔" else "Select"
        viewOpenBtn.visibility = if (item.kind != Kind.PHOTO && !item.carved) View.VISIBLE else View.GONE
        if (item.kind == Kind.OTHER) return
        val small = cache.get(item.key)
        if (small != null) viewIv.setImageBitmap(small)
        pool.execute {
            val b = makeThumb(item, 2000)
            runOnUiThread {
                if (tag == viewToken) {
                    if (b != null) viewIv.setImageBitmap(b)
                    else if (small == null) viewInfo.append("\n(Cannot preview - file may be corrupted)")
                }
            }
        }
    }

    private fun openExternally(item: Item) {
        try {
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(item.ext)
                ?: (if (item.kind == Kind.VIDEO) "video/*" else "*/*")
            val i = Intent(Intent.ACTION_VIEW)
            val u = item.uri
            if (u != null) i.setDataAndType(u, mime) else i.setDataAndType(Uri.fromFile(item.file), mime)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(i)
        } catch (e: Exception) {
            Toast.makeText(this, "No app found to open this file", Toast.LENGTH_SHORT).show()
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
        val modeName = when (mode) { 0 -> "Quick"; 1 -> "Deep"; 2 -> "Full"; else -> "Chat" }
        status.text = "$modeName scan running..." + (if (mode == 2) " (this can take several minutes)" else "")
        Thread {
            val found = ArrayList<Item>()
            try {
                when (mode) {
                    0 -> scanQuick(found)
                    1 -> for (r in roots()) walkDeep(r, 0, found, id, false)
                    2 -> for (r in roots()) walkDeep(r, 0, found, id, true)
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
                        status.text = "Nothing found. Make sure All files access is ON, then try Deep or Full scan."
                    } else {
                        Toast.makeText(this, "Scan finished: ${found.size} files", Toast.LENGTH_SHORT).show()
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
            runOnUiThread { status.text = "Quick scan needs Android 11+. Try Deep or Full scan." }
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

    private fun walkDeep(dir: File, depth: Int, found: ArrayList<Item>, id: Int, full: Boolean) {
        if (depth > 12 || id != scanId) return
        val kids = dir.listFiles() ?: return
        for (k in kids) {
            if (id != scanId) return
            if (k.isDirectory) { walkDeep(k, depth + 1, found, id, full); continue }
            val len = k.length()
            if (len < 1024) continue
            val name = k.name
            val lname = name.lowercase()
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
            } else if (full && kindOfExt(ext) == null && len >= 4096 && ext != "apk" && ext != "zip" && ext != "obb") {
                val candidate = ext.isEmpty() || ext in dbExt || lname.contains("thumb") || trashy || path.contains("cache")
                if (candidate) carveFile(k, found, id)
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

    // ---------------- carving (Full scan) ----------------
    private fun carveFile(f: File, found: ArrayList<Item>, id: Int) {
        val size = f.length()
        if (size < 4096 || size > 700L * 1024 * 1024) return
        try {
            RandomAccessFile(f, "r").use { raf ->
                val bb = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
                val n = size.toInt()
                var i = 0
                var count = 0
                while (i < n - 8 && id == scanId && count < 5000) {
                    val b0 = bb.get(i).toInt() and 0xFF
                    var end = -1
                    var ext = ""
                    if (b0 == 0xFF && (bb.get(i + 1).toInt() and 0xFF) == 0xD8 && (bb.get(i + 2).toInt() and 0xFF) == 0xFF) {
                        end = jpegEnd(bb, i, n)
                        ext = "jpg"
                    } else if (b0 == 0x89 && (bb.get(i + 1).toInt() and 0xFF) == 0x50 &&
                        (bb.get(i + 2).toInt() and 0xFF) == 0x4E && (bb.get(i + 3).toInt() and 0xFF) == 0x47) {
                        end = pngEnd(bb, i, n)
                        ext = "png"
                    }
                    if (end > 0 && end - i >= 3072) {
                        val len = end - i
                        val buf = ByteArray(len)
                        for (j in 0 until len) buf[j] = bb.get(i + j)
                        val o = BitmapFactory.Options()
                        o.inJustDecodeBounds = true
                        BitmapFactory.decodeByteArray(buf, 0, len, o)
                        if (o.outWidth >= 48 && o.outHeight >= 48) {
                            found.add(Item("carved_$i.$ext", len.toLong(), f.lastModified(), null, f, Kind.PHOTO, ext, i.toLong(), len.toLong()))
                            count++
                            tick(found, id)
                            i = end
                            continue
                        }
                    }
                    i++
                }
            }
        } catch (e: Exception) { }
    }

    private fun jpegEnd(bb: MappedByteBuffer, start: Int, limit: Int): Int {
        val max = minOf(limit.toLong(), start.toLong() + 16L * 1024 * 1024).toInt()
        var p = start + 2
        while (p + 4 <= max) {
            if ((bb.get(p).toInt() and 0xFF) != 0xFF) return -1
            val m = bb.get(p + 1).toInt() and 0xFF
            if (m == 0xFF) { p += 1; continue }
            if (m == 0xD9) return p + 2
            if (m == 0x00 || m == 0x01 || (m in 0xD0..0xD7)) { p += 2; continue }
            val len = ((bb.get(p + 2).toInt() and 0xFF) shl 8) or (bb.get(p + 3).toInt() and 0xFF)
            if (len < 2) return -1
            p += 2 + len
            if (m == 0xDA) {
                while (p + 1 < max) {
                    if ((bb.get(p).toInt() and 0xFF) == 0xFF) {
                        val nx = bb.get(p + 1).toInt() and 0xFF
                        if (nx == 0xFF) { p += 1; continue }
                        if (nx == 0x00 || (nx in 0xD0..0xD7)) { p += 2; continue }
                        break
                    }
                    p += 1
                }
            }
        }
        return -1
    }

    private fun pngEnd(bb: MappedByteBuffer, start: Int, limit: Int): Int {
        var p = start + 8
        var chunks = 0
        while (p + 12 <= limit && chunks < 5000 && p - start < 20 * 1024 * 1024) {
            val len = ((bb.get(p).toInt() and 0xFF) shl 24) or ((bb.get(p + 1).toInt() and 0xFF) shl 16) or
                ((bb.get(p + 2).toInt() and 0xFF) shl 8) or (bb.get(p + 3).toInt() and 0xFF)
            if (len < 0 || len > 16 * 1024 * 1024) return -1
            val isEnd = (bb.get(p + 4).toInt() and 0xFF) == 0x49 && (bb.get(p + 5).toInt() and 0xFF) == 0x45 &&
                (bb.get(p + 6).toInt() and 0xFF) == 0x4E && (bb.get(p + 7).toInt() and 0xFF) == 0x44
            p += 12 + len
            if (isEnd) return p
            chunks++
        }
        return -1
    }

    // ---------------- recover ----------------
    private fun recoverItems(list: List<Item>) {
        if (list.isEmpty()) {
            Toast.makeText(this, "Select something first", Toast.LENGTH_SHORT).show()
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
        status.text = "Recovering..."
        pool.execute {
            var ok = 0
            for (item in files) {
                try {
                    val src = item.file!!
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
                    if (item.carved) {
                        val bytes = readSlice(src, item.offset, item.length.toInt())
                        if (bytes != null) { dest.writeBytes(bytes) } else continue
                    } else {
                        src.copyTo(dest)
                    }
                    MediaScannerConnection.scanFile(this, arrayOf(dest.path), null, null)
                    ok++
                } catch (e: Exception) { }
            }
            runOnUiThread {
                Toast.makeText(this, "$ok file(s) recovered to the 'Recovered' folder (Pictures / Movies / Documents)", Toast.LENGTH_LONG).show()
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
                if (resultCode == RESULT_OK) "Restored from trash (check your Gallery)" else "Restore cancelled",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
