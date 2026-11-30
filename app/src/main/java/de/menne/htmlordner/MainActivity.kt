package de.menne.htmlordner

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.IOException
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import androidx.core.content.FileProvider
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Startseite: zeigt Ordner und gespeicherte HTML-Dateien des aktuellen Ordners.
 * Alles liegt dauerhaft im internen Speicher der App (filesDir/apps, Unterordner sind erlaubt).
 */
class MainActivity : Activity() {

    private val requestPick = 1
    private val requestExport = 2
    private var pendingExport: File? = null
    private val entries = mutableListOf<File>()
    private lateinit var adapter: ArrayAdapter<String>
    private lateinit var titleView: TextView
    private var current: File? = null
    private var query = ""
    private val prefs: SharedPreferences by lazy { getSharedPreferences("apps", Context.MODE_PRIVATE) }
    private val sortNames = arrayOf("Neueste zuerst", "Name A–Z", "Zuletzt geöffnet")

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rootDir(): File = File(filesDir, "apps").apply { mkdirs() }

    private fun currentDir(): File = current ?: rootDir()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        current = savedInstanceState?.getString("dir")?.let { File(it) }?.takeIf { it.isDirectory }

        pendingExport = savedInstanceState?.getString("export")?.let { File(it) }

        titleView = TextView(this).apply {
            text = "Meine HTML-Apps"
            textSize = 22f
            setTextColor(Color.WHITE)
        }

        val addButton = Button(this).apply {
            text = "＋ HTML / ZIP"
            setOnClickListener { pickFiles() }
        }

        val folderButton = Button(this).apply {
            text = "📁 Neuer Ordner"
            setOnClickListener { showNewFolderDialog() }
        }

        val hintView = TextView(this).apply {
            text = "Ordner und Apps antippen · lange drücken für Verschieben, Export und mehr · Zurück geht eine Ebene hoch"
            textSize = 13f
            setTextColor(0xFFAAB2C8.toInt())
        }

        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList<String>())
        val listView = ListView(this)
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, pos, _ ->
            val f = entries[pos]
            if (f.isDirectory) {
                current = f
                refresh()
            } else {
                openApp(f)
            }
        }
        listView.setOnItemLongClickListener { _, _, pos, _ ->
            showActions(entries[pos])
            true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF1B1F2E.toInt())
            setPadding(dp(16), dp(20), dp(16), dp(16))
        }
        val wrap = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        buttons.addView(addButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(4)
        })
        buttons.addView(folderButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(4)
        })

        root.addView(titleView, wrap)
        root.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
            bottomMargin = dp(8)
        })
        val search = EditText(this).apply {
            hint = "🔍 Suchen"
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(0xFFAAB2C8.toInt())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString()?.trim() ?: ""
                    refresh()
                }
            })
        }
        val tools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tools.addView(Button(this).apply {
            text = "⇅ Sortieren"
            setOnClickListener { chooseSort() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tools.addView(Button(this).apply {
            text = "📦 Sichern"
            setOnClickListener { showBackupMenu() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(tools, wrap)
        root.addView(search, wrap)
        root.addView(hintView, wrap)
        root.addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(8)
        })
        setContentView(root)

        // Wurde die App über „Öffnen mit“ aus dem Dateimanager gestartet, Datei gleich übernehmen
        if (savedInstanceState == null && intent?.action == Intent.ACTION_VIEW) {
            intent.data?.let { importUris(listOf(it)) }
        }

        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("dir", currentDir().absolutePath)
        pendingExport?.let { outState.putString("export", it.absolutePath) }
    }

    override fun onBackPressed() {
        val dir = currentDir()
        if (dir != rootDir()) {
            current = dir.parentFile?.takeIf { it.absolutePath.startsWith(rootDir().absolutePath) } ?: rootDir()
            refresh()
        } else {
            super.onBackPressed()
        }
    }

    private fun pickFiles() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(intent, requestPick)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == requestPick && resultCode == RESULT_OK && data != null) {
            val uris = mutableListOf<Uri>()
            data.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
            }
            data.data?.let { uris.add(it) }
            importUris(uris)
        } else if (requestCode == requestExport) {
            val src = pendingExport
            pendingExport = null
            val target = data?.data
            if (resultCode == RESULT_OK && src != null && target != null) {
                try {
                    val out = contentResolver.openOutputStream(target) ?: throw IOException("Kein Zugriff")
                    out.use { o ->
                        if (src.isDirectory) writeZip(src, o) else src.inputStream().use { it.copyTo(o) }
                    }
                    toast("Exportiert")
                } catch (e: Exception) {
                    toast("Export fehlgeschlagen")
                }
            }
        }
    }

    private fun startExport(f: File) {
        pendingExport = f
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (f.isDirectory) "application/zip" else "text/html"
            putExtra(Intent.EXTRA_TITLE, if (f.isDirectory) zipName(f) else "${titleOf(f)}.html")
        }
        startActivityForResult(intent, requestExport)
    }

    private fun importUris(uris: List<Uri>) {
        var saved = 0
        for (uri in uris) {
            val name = displayName(uri) ?: "App.html"
            if (name.endsWith(".zip", true)) {
                importZip(uri)
                continue
            }
            if (!name.endsWith(".html", true) && !name.endsWith(".htm", true)) {
                toast("„$name“ ist keine HTML-Datei")
                continue
            }
            val base = name.substringBeforeLast('.')
                .replace(Regex("[^A-Za-z0-9 _-]"), "_")
                .ifBlank { "App" }
            val target = File(currentDir(), "${System.nanoTime()}__$base.html")
            try {
                val input = contentResolver.openInputStream(uri) ?: throw IOException("Kein Zugriff")
                input.use { inp -> target.outputStream().use { out -> inp.copyTo(out) } }
                saved++
            } catch (e: Exception) {
                target.delete()
                toast("„$name“ konnte nicht gelesen werden")
            }
        }
        if (saved > 0) toast("$saved Datei(en) gespeichert")
        refresh()
    }

    private fun displayName(uri: Uri): String? {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun showNewFolderDialog() {
        val input = EditText(this).apply {
            hint = "Ordnername"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Neuer Ordner")
            .setView(input)
            .setPositiveButton("Anlegen") { _, _ -> createFolder(input.text.toString()) }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun createFolder(raw: String) {
        val name = raw.trim().replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_").trimStart('.')
        if (name.isBlank()) {
            toast("Bitte einen Ordnernamen eingeben")
            return
        }
        val target = File(currentDir(), name)
        if (target.exists()) {
            toast("„$name“ gibt es hier schon")
            return
        }
        if (target.mkdirs()) {
            toast("Ordner „$name“ angelegt")
        } else {
            toast("Ordner konnte nicht angelegt werden")
        }
        refresh()
    }

    private fun refresh() {
        val dir = currentDir()
        val searching = query.isNotEmpty()
        val children = if (searching) rootDir().walkTopDown().filter { it != rootDir() }.toList()
        else (dir.listFiles() ?: emptyArray()).toList()
        val matches = children.filter { !searching || titleOf(it).contains(query, true) }

        val order: Comparator<File> = when (prefs.getInt("sort", 0)) {
            1 -> compareBy { titleOf(it).lowercase() }
            2 -> compareByDescending { prefs.getLong("open:${it.name}", 0L) }
            else -> compareByDescending { it.lastModified() }
        }
        entries.clear()
        entries.addAll(matches.filter { it.isDirectory }.sortedBy { it.name.lowercase() })
        entries.addAll(
            matches.filter { it.isFile && it.name.endsWith(".html") }
                .sortedWith(compareByDescending<File> { isFavorite(it) }.then(order))
        )
        adapter.clear()
        adapter.addAll(entries.map {
            val label = when {
                it.isDirectory -> "📁  ${it.name}"
                isFavorite(it) -> "★  ${titleOf(it)}"
                else -> titleOf(it)
            }
            if (searching && it.parentFile != rootDir()) "$label   (${relative(it.parentFile!!)})" else label
        })
        adapter.notifyDataSetChanged()

        titleView.text = if (dir == rootDir()) "Meine HTML-Apps" else "Meine HTML-Apps / ${relative(dir)}"
    }

    private fun titleOf(f: File): String =
        if (f.isDirectory) f.name else f.name.substringAfter("__").removeSuffix(".html")

    private fun openApp(f: File) {
        prefs.edit().putLong("open:${f.name}", System.currentTimeMillis()).apply()
        startActivity(Intent(this, ViewerActivity::class.java).putExtra("path", f.absolutePath))
    }

    private fun relative(f: File): String = f.relativeTo(rootDir()).path

    private fun isFavorite(f: File) = prefs.getBoolean("fav:${f.name}", false)

    private fun showActions(f: File) {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (!f.isDirectory) {
            actions.add((if (isFavorite(f)) "Favorit entfernen" else "★ Als Favorit") to {
                prefs.edit().putBoolean("fav:${f.name}", !isFavorite(f)).apply()
                refresh()
            })
        }
        actions.add("Verschieben nach …" to { showMoveDialog(f) })
        actions.add("Umbenennen" to { showRenameDialog(f) })
        actions.add((if (f.isDirectory) "Ordner als ZIP exportieren" else "Exportieren") to { startExport(f) })
        if (!f.isDirectory) actions.add("Teilen" to { share(f) })
        actions.add("Löschen" to { confirmDelete(f) })
        AlertDialog.Builder(this)
            .setTitle(titleOf(f))
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    private fun showMoveDialog(f: File) {
        val targets = rootDir().walkTopDown()
            .onEnter { it != f }
            .filter { it.isDirectory && it != f && it != f.parentFile }
            .sortedBy { it.absolutePath.lowercase() }
            .toList()
        if (targets.isEmpty()) {
            toast("Lege zuerst einen Ordner an")
            return
        }
        val labels = targets.map { if (it == rootDir()) "🏠 Startseite" else "📁 ${relative(it)}" }
        AlertDialog.Builder(this)
            .setTitle("„${titleOf(f)}“ verschieben nach")
            .setItems(labels.toTypedArray()) { _, which ->
                val target = File(targets[which], f.name)
                if (target.exists()) toast("Dort gibt es schon etwas mit diesem Namen")
                else if (f.renameTo(target)) toast("Verschoben")
                else toast("Verschieben fehlgeschlagen")
                refresh()
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun showRenameDialog(f: File) {
        val input = EditText(this).apply {
            setText(titleOf(f))
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Umbenennen")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val name = cleanName(input.text.toString())
                if (name.isBlank()) return@setPositiveButton
                val newName = if (f.isDirectory) name
                else "${f.name.substringBefore("__", System.nanoTime().toString())}__$name.html"
                val target = File(f.parentFile, newName)
                val favorite = isFavorite(f)
                val oldName = f.name
                if (target.exists()) toast("Diesen Namen gibt es schon")
                else if (!f.renameTo(target)) toast("Umbenennen fehlgeschlagen")
                else if (favorite) prefs.edit().remove("fav:$oldName").putBoolean("fav:$newName", true).apply()
                refresh()
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun confirmDelete(f: File) {
        val isDir = f.isDirectory
        AlertDialog.Builder(this)
            .setTitle(if (isDir) "Ordner löschen?" else "App löschen?")
            .setMessage(if (isDir) "„${f.name}“ mit allen Dateien darin wird gelöscht." else titleOf(f))
            .setPositiveButton("Löschen") { _, _ ->
                if (isDir) f.deleteRecursively() else f.delete()
                refresh()
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun share(f: File) {
        try {
            val dir = File(cacheDir, "share").apply { mkdirs() }
            val copy = f.copyTo(File(dir, "${titleOf(f)}.html"), overwrite = true)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", copy)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/html"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, titleOf(f)))
        } catch (e: Exception) {
            toast("Teilen fehlgeschlagen")
        }
    }

    private fun chooseSort() {
        AlertDialog.Builder(this)
            .setTitle("Sortieren")
            .setSingleChoiceItems(sortNames, prefs.getInt("sort", 0)) { dialog, which ->
                prefs.edit().putInt("sort", which).apply()
                dialog.dismiss()
                refresh()
            }
            .show()
    }

    private fun showBackupMenu() {
        val items = arrayOf(
            "Alles in eine ZIP exportieren",
            "Diesen Ordner als ZIP exportieren",
            "Jeden Ordner einzeln als ZIP (in Downloads)",
            "ZIP wieder importieren"
        )
        AlertDialog.Builder(this)
            .setTitle("Sichern und Wiederherstellen")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> startExport(rootDir())
                    1 -> startExport(currentDir())
                    2 -> exportEachFolder()
                    else -> pickFiles()
                }
            }
            .show()
    }

    private fun zipName(dir: File) = (if (dir == rootDir()) "HTML-Ordner-Sicherung" else dir.name) + ".zip"

    /** Packt einen Ordner samt Unterordnern; die Dateien bekommen wieder ihre normalen Namen. */
    private fun writeZip(dir: File, out: OutputStream, recursive: Boolean = true) {
        val used = HashSet<String>()
        ZipOutputStream(out).use { zip ->
            fun add(folder: File, prefix: String) {
                for (f in folder.listFiles() ?: emptyArray()) {
                    if (f.isDirectory) {
                        if (recursive) {
                            zip.putNextEntry(ZipEntry("$prefix${f.name}/"))
                            zip.closeEntry()
                            add(f, "$prefix${f.name}/")
                        }
                    } else {
                        var name = "$prefix${titleOf(f)}.html"
                        var n = 2
                        while (!used.add(name.lowercase())) name = "$prefix${titleOf(f)} (${n++}).html"
                        zip.putNextEntry(ZipEntry(name))
                        f.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            }
            add(dir, "")
        }
    }

    /** Eine ZIP je Ordner nach Download/HTML-Ordner; lose Apps der Startseite kommen in eine eigene. */
    private fun exportEachFolder() {
        if (Build.VERSION.SDK_INT < 29) {
            toast("Erst ab Android 10. Bitte Ordner lange drücken und einzeln exportieren.")
            return
        }
        val jobs = mutableListOf<Triple<File, String, Boolean>>()
        rootDir().listFiles()?.filter { it.isDirectory }?.forEach { jobs.add(Triple(it, "${it.name}.zip", true)) }
        if (rootDir().listFiles()?.any { it.isFile } == true) jobs.add(Triple(rootDir(), "Startseite.zip", false))
        var done = 0
        for ((dir, name, recursive) in jobs) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/HTML-Ordner")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Kein Zugriff")
                val out = contentResolver.openOutputStream(uri) ?: throw IOException("Kein Zugriff")
                out.use { writeZip(dir, it, recursive) }
                done++
            } catch (e: Exception) {
                toast("„$name“ fehlgeschlagen")
            }
        }
        toast("$done von ${jobs.size} ZIP-Dateien in Download/HTML-Ordner gespeichert")
    }

    /** Entpackt HTML-Dateien samt Ordnern in den aktuellen Ordner. */
    private fun importZip(uri: Uri) {
        var count = 0
        try {
            val input = contentResolver.openInputStream(uri) ?: throw IOException("Kein Zugriff")
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    // cleanName entfernt führende Punkte, damit nichts aus dem Ordner ausbrechen kann
                    val parts = entry.name.split('/', '\\').map { cleanName(it) }.filter { it.isNotEmpty() }
                    if (parts.isEmpty()) continue
                    val folders = if (entry.isDirectory) parts else parts.dropLast(1)
                    val folder = folders.fold(currentDir()) { dir, part -> File(dir, part) }
                    folder.mkdirs()
                    val name = parts.last()
                    if (entry.isDirectory || !(name.endsWith(".html", true) || name.endsWith(".htm", true))) continue
                    val target = File(folder, "${System.nanoTime()}__${name.substringBeforeLast('.')}.html")
                    target.outputStream().use { zip.copyTo(it) }
                    count++
                }
            }
            toast("$count App(s) aus ZIP importiert")
        } catch (e: Exception) {
            toast("ZIP konnte nicht gelesen werden")
        }
        refresh()
    }

    private fun cleanName(raw: String) =
        raw.trim().replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_").trimStart('.')

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }
}
