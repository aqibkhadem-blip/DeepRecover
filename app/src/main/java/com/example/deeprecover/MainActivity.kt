package com.example.deeprecover

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.File

class MainActivity : Activity() {

    data class Item(val name: String, val size: Long, val uri: Uri?, val file: File?) {
        override fun toString() =
            "$name  (${size / 1024} KB)" + (file?.parent?.let { "\n$it" } ?: "\n[MediaStore Trash]")
    }

    private val items = mutableListOf<Item>()
    private lateinit var adapter: ArrayAdapter<Item>
    private lateinit var list: ListView
    private lateinit var status: TextView

    private val mediaExt = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "heic", "mp4", "3gp", "mkv", "mov",
        "mp3", "m4a", "opus", "aac", "wav", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 48, 24, 24)
        }
        fun btn(t: String, action: () -> Unit) {
            root.addView(Button(this).apply { text = t; setOnClickListener { action() } })
        }
        btn("1) Permissions do") { askPermissions() }
        btn("2) Trash / Recently Deleted scan (MediaStore)") { scanTrashed() }
        btn("3) Hidden + trash folders deep scan") { scanFolders() }
        btn("Selected files recover karo") { recover() }

        status = TextView(this).apply { text = "Pehle permissions do, phir scan karo." }
        root.addView(status)

        list = ListView(this).apply { choiceMode = ListView.CHOICE_MODE_MULTIPLE }
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice, items)
        list.adapter = adapter
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    // ---------- permissions ----------
    private fun askPermissions() {
        val p = if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        requestPermissions(p, 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            startActivity(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
    }

    // ---------- scan 1: MediaStore trash ----------
    private fun scanTrashed() {
        items.clear(); list.clearChoices()
        if (Build.VERSION.SDK_INT < 30) {
            status.text = "Yeh scan Android 11+ par chalta hai."
            adapter.notifyDataSetChanged(); return
        }
        val bases = listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )
        for (base in bases) {
            val args = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
            }
            try {
                contentResolver.query(
                    base,
                    arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
                    args, null
                )?.use { c ->
                    while (c.moveToNext()) {
                        items.add(Item(c.getString(1) ?: "unknown", c.getLong(2), ContentUris.withAppendedId(base, c.getLong(0)), null))
                    }
                }
            } catch (e: Exception) {
                status.text = "Error: ${e.message}"
            }
        }
        refresh()
    }

    // ---------- scan 2: hidden / trash folders ----------
    private fun scanFolders() {
        items.clear(); list.clearChoices()
        status.text = "Scan chal raha hai..."
        Thread {
            val found = mutableListOf<Item>()
            fun walk(dir: File, depth: Int) {
                if (depth > 8) return
                val kids = dir.listFiles() ?: return
                for (k in kids) {
                    if (k.isDirectory) { walk(k, depth + 1); continue }
                    if (k.length() <= 0) continue
                    val path = k.path.lowercase()
                    val ext = k.extension.lowercase()
                    val inTrashDir = path.contains("trash") || path.contains("recycle") ||
                        path.contains(".thumbnails") || path.contains("recently")
                    val trashedName = k.name.startsWith(".trashed-") || k.name.startsWith(".pending-")
                    val hiddenMedia = k.name.startsWith(".") && ext in mediaExt
                    if ((inTrashDir && (ext in mediaExt || ext.isEmpty())) || trashedName || hiddenMedia) {
                        found.add(Item(k.name, k.length(), null, k))
                    }
                }
            }
            walk(Environment.getExternalStorageDirectory(), 0)
            runOnUiThread { items.addAll(found); refresh() }
        }.start()
    }

    private fun refresh() {
        adapter.notifyDataSetChanged()
        status.text = "${items.size} items mile. Select karke recover dabao."
    }

    // ---------- recover ----------
    private fun recover() {
        val sel = (0 until items.size).filter { list.isItemChecked(it) }.map { items[it] }
        if (sel.isEmpty()) { Toast.makeText(this, "Kuch select karo", Toast.LENGTH_SHORT).show(); return }

        val uris = sel.mapNotNull { it.uri }
        if (uris.isNotEmpty() && Build.VERSION.SDK_INT >= 30) {
            val pi = MediaStore.createTrashRequest(contentResolver, uris, false) // false = trash se wapas
            startIntentSenderForResult(pi.intentSender, 101, null, 0, 0, 0)
        }

        val out = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Recovered")
        out.mkdirs()
        var done = 0
        for (it in sel.filter { s -> s.file != null }) {
            try {
                val clean = it.name.replace(Regex("^\\.(trashed|pending)-\\d+-"), "").trimStart('.')
                var dest = File(out, clean)
                if (dest.exists()) dest = File(out, "${System.currentTimeMillis()}_$clean")
                it.file!!.copyTo(dest)
                MediaScannerConnection.scanFile(this, arrayOf(dest.path), null, null)
                done++
            } catch (e: Exception) { /* skip */ }
        }
        if (done > 0) status.text = "$done files Pictures/Recovered mein copy ho gayin."
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 101) {
            status.text = if (resultCode == RESULT_OK) "Trash se restore ho gaya." else "Restore cancel hua."
        }
    }
}
