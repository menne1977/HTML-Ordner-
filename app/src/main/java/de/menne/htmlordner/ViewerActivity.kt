package de.menne.htmlordner

import android.app.Activity
import android.Manifest
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.TextView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import androidx.core.content.FileProvider
import java.io.File

/**
 * Zeigt eine gespeicherte HTML-Datei im Vollbild an.
 * localStorage bleibt erhalten, so dass Bestwerte in Spielen gespeichert werden.
 *
 * Zusätzlich: window.print() öffnet den Android-Druckdialog (Drucker oder „Als PDF speichern“),
 * Downloads aus der Seite (Blob/Data-Links mit download-Attribut) können gespeichert oder geteilt werden,
 * Datei-Auswahlfelder (<input type="file">) funktionieren, auch mit Kamera-Aufnahme.
 * Kamera, Mikrofon, Standort und MIDI bekommen nur lokal gespeicherte Seiten (file://).
 */
class ViewerActivity : Activity() {

    private var web: WebView? = null
    private var tts: TtsBridge? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingBytes: ByteArray? = null
    private val reqPick = 41
    private val reqSave = 42
    private val reqPermission = 43
    private var cameraFile: File? = null
    private val permissionQueue = ArrayDeque<Pair<Array<String>, () -> Unit>>()

    /** Wird in der Seite als window.AndroidViewer sichtbar. */
    inner class Bridge {
        @JavascriptInterface
        fun print(landscape: Boolean) {
            runOnUiThread { doPrint(landscape) }
        }

        @JavascriptInterface
        fun saveFile(name: String, mime: String, base64: String) {
            val bytes = try {
                Base64.decode(base64, Base64.DEFAULT)
            } catch (e: Exception) {
                return
            }
            runOnUiThread { askSave(safeName(name), mime.ifBlank { "application/octet-stream" }, bytes) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val file = intent.getStringExtra("path")?.let { File(it) }
        if (file == null || !file.exists()) {
            finish()
            return
        }

        val view = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.setGeolocationEnabled(true)
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(Bridge(), "AndroidViewer")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView, url: String?) {
                    v.evaluateJavascript(INJECT, null)
                    v.evaluateJavascript(TtsBridge.SCRIPT, null)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    w: WebView,
                    callback: ValueCallback<Array<Uri>>,
                    params: FileChooserParams
                ): Boolean {
                    fileCallback?.onReceiveValue(null)
                    fileCallback = callback
                    openFileChooser(params)
                    return true
                }

                override fun onPermissionRequest(request: PermissionRequest) {
                    runOnUiThread { handleWebPermission(request) }
                }

                override fun onGeolocationPermissionsShowPrompt(
                    origin: String,
                    callback: GeolocationPermissions.Callback
                ) {
                    if (!origin.startsWith("file:")) {
                        callback.invoke(origin, false, false)
                        return
                    }
                    val perms = arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                    withPermissions(perms) {
                        val ok = perms.any { granted(it) } // „Ungefährer Standort“ reicht auch
                        callback.invoke(origin, ok, false)
                        if (!ok) permissionHint("Standort")
                    }
                }
            }
        }
        web = view
        val speech = TtsBridge(this, view)
        tts = speech
        view.addJavascriptInterface(speech, "AndroidTts")
        // speechSynthesis schon vor den Skripten der Seite bereitstellen
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(view, TtsBridge.SCRIPT, setOf("*"))
        }
        val frame = FrameLayout(this)
        frame.addView(view)
        addSpeakButton(frame)
        setContentView(frame)
        view.loadUrl(Uri.fromFile(file).toString())
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Fragt fehlende Berechtigungen an (nacheinander) und führt danach [then] aus. */
    private fun withPermissions(perms: Array<String>, then: () -> Unit) {
        permissionQueue.addLast(perms to then)
        if (permissionQueue.size == 1) nextPermission()
    }

    private fun nextPermission() {
        val (perms, then) = permissionQueue.firstOrNull() ?: return
        val missing = perms.filterNot { granted(it) }
        if (missing.isEmpty()) {
            then()
            permissionQueue.removeFirst()
            nextPermission()
        } else {
            requestPermissions(missing.toTypedArray(), reqPermission)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != reqPermission) return
        permissionQueue.removeFirstOrNull()?.second?.invoke()
        nextPermission()
    }

    private fun permissionHint(what: String) =
        toast("$what nicht erlaubt. Ändern: Einstellungen → Apps → HTML Ordner → Berechtigungen")

    private fun handleWebPermission(request: PermissionRequest) {
        if (request.origin.scheme != "file") {
            request.deny()
            return
        }
        val needed = mapOf(
            PermissionRequest.RESOURCE_VIDEO_CAPTURE to Manifest.permission.CAMERA,
            PermissionRequest.RESOURCE_AUDIO_CAPTURE to Manifest.permission.RECORD_AUDIO
        )
        val perms = request.resources.mapNotNull { needed[it] }.toTypedArray()
        withPermissions(perms) {
            val allowed = request.resources.filter { res ->
                val p = needed[res]
                if (p != null) granted(p) else res == PermissionRequest.RESOURCE_MIDI_SYSEX
            }
            if (allowed.isEmpty()) request.deny() else request.grant(allowed.toTypedArray())
            if (perms.any { !granted(it) }) permissionHint("Kamera bzw. Mikrofon")
        }
    }

    /** Dateiauswahl; bei Bild/Video mit Kamera (capture direkt, sonst zusätzlich zur Auswahl). */
    private fun openFileChooser(params: WebChromeClient.FileChooserParams) {
        val types = params.acceptTypes.joinToString(",").lowercase()
        val image = types.contains("image")
        val video = types.contains("video")
        if (!image && !video) {
            startPicker(params.createIntent())
            return
        }
        withPermissions(arrayOf(Manifest.permission.CAMERA)) {
            val camera = if (granted(Manifest.permission.CAMERA)) cameraIntent(image) else null
            val pick = params.createIntent()
            if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            when {
                camera == null -> startPicker(pick)
                params.isCaptureEnabled -> startPicker(camera, pick)
                else -> startPicker(Intent.createChooser(pick, "Datei wählen")
                    .putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(camera)))
            }
        }
    }

    private fun cameraIntent(photo: Boolean): Intent? = try {
        val dir = File(cacheDir, "share").apply { mkdirs() }
        val f = File(dir, "aufnahme_${System.currentTimeMillis()}" + if (photo) ".jpg" else ".mp4")
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        cameraFile = f
        Intent(if (photo) MediaStore.ACTION_IMAGE_CAPTURE else MediaStore.ACTION_VIDEO_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            clipData = android.content.ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    } catch (e: Exception) {
        null
    }

    private fun startPicker(intent: Intent, fallback: Intent? = null) {
        try {
            startActivityForResult(intent, reqPick)
        } catch (e: Exception) {
            if (fallback != null) {
                startPicker(fallback)
            } else {
                fileCallback?.onReceiveValue(null)
                fileCallback = null
                toast("Keine passende App gefunden")
            }
        }
    }

    /** Kleiner, verschiebbarer Vorlese-Knopf ueber der Seite. */
    private fun addSpeakButton(frame: FrameLayout) {
        val d = resources.displayMetrics.density
        val size = (44 * d).toInt()
        val button = TextView(this).apply {
            text = "🔊"
            textSize = 20f
            gravity = Gravity.CENTER
            alpha = 0.6f
            setBackgroundColor(0xCC1B1F2E.toInt())
            contentDescription = "Vorlesen"
            setOnClickListener { showSpeechMenu() }
        }
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0f
        var startY = 0f
        var moved = false
        button.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = v.x; startY = v.y; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (moved || Math.abs(dx) > slop || Math.abs(dy) > slop) {
                        moved = true
                        v.x = (startX + dx).coerceIn(0f, (frame.width - v.width).toFloat())
                        v.y = (startY + dy).coerceIn(0f, (frame.height - v.height).toFloat())
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) v.performClick()
            }
            true
        }
        frame.addView(button, FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.END))
    }

    private fun showSpeechMenu() {
        val items = arrayOf("▶ Vorlesen (Markiertes oder ganze Seite)", "⏹ Stopp", "Stimme wählen",
            "Tempo", "Weitere Stimmen / Sprachen installieren")
        AlertDialog.Builder(this)
            .setTitle("Vorlesen")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> readPage()
                    1 -> tts?.stop()
                    2 -> chooseVoice()
                    3 -> chooseRate()
                    else -> try {
                        startActivity(Intent("com.android.settings.TTS_SETTINGS"))
                    } catch (e: Exception) {
                        toast("Bitte in den Android-Einstellungen nach „Sprachausgabe“ suchen")
                    }
                }
            }
            .show()
    }

    private fun readPage() {
        val js = "(function(){var s=String(window.getSelection()||'').trim();" +
            "return [s||(document.body?document.body.innerText:''),document.documentElement.lang||'']})()"
        web?.evaluateJavascript(js) { result ->
            try {
                val data = JSONArray(result)
                val text = data.getString(0).trim()
                val speech = tts
                if (text.isEmpty()) toast("Kein Text zum Vorlesen gefunden")
                else if (speech == null || speech.voiceList().isEmpty()) toast("Sprachausgabe ist noch nicht bereit")
                else speech.readAloud(text, data.getString(1))
            } catch (e: Exception) {
                toast("Vorlesen nicht möglich")
            }
        }
    }

    private fun chooseVoice() {
        val speech = tts ?: return
        val voices = speech.voiceList()
        if (voices.isEmpty()) {
            toast("Keine Stimmen gefunden")
            return
        }
        val labels = listOf("Automatisch (Sprache der Seite)") + voices.map {
            "${it.locale.displayName} – ${it.name}" + if (it.isNetworkConnectionRequired) " (online)" else ""
        }
        val checked = voices.indexOfFirst { it.name == speech.savedVoice } + 1
        AlertDialog.Builder(this)
            .setTitle("Stimme")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                speech.savedVoice = if (which == 0) "" else voices[which - 1].name
                dialog.dismiss()
            }
            .show()
    }

    private fun chooseRate() {
        val speech = tts ?: return
        val rates = floatArrayOf(0.6f, 0.8f, 1f, 1.2f, 1.5f)
        val labels = arrayOf("Sehr langsam", "Langsam", "Normal", "Schnell", "Sehr schnell")
        AlertDialog.Builder(this)
            .setTitle("Tempo")
            .setSingleChoiceItems(labels, rates.indexOfFirst { it == speech.savedRate }) { dialog, which ->
                speech.savedRate = rates[which]
                dialog.dismiss()
            }
            .show()
    }

    override fun onStop() {
        tts?.stop()
        super.onStop()
    }

    private fun doPrint(landscape: Boolean) {
        val w = web ?: return
        try {
            val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
            val name = (w.title ?: "").ifBlank { "Dokument" }
            val size = if (landscape) PrintAttributes.MediaSize.ISO_A4.asLandscape()
            else PrintAttributes.MediaSize.ISO_A4
            val attrs = PrintAttributes.Builder()
                .setMediaSize(size)
                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                .build()
            pm.print(name, w.createPrintDocumentAdapter(name), attrs)
        } catch (e: Exception) {
            toast("Drucken geht auf diesem Gerät nicht")
        }
    }

    private fun askSave(name: String, mime: String, bytes: ByteArray) {
        pendingBytes = bytes
        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(arrayOf("In Downloads speichern", "Teilen / an App senden")) { _, which ->
                if (which == 0) saveToDownloads(name, mime, bytes) else share(name, mime, bytes)
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun saveToDownloads(name: String, mime: String, bytes: ByteArray) {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException()
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                toast("Gespeichert in Downloads: $name")
            } catch (e: Exception) {
                toast("Speichern fehlgeschlagen")
            }
        } else {
            val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = mime
                putExtra(Intent.EXTRA_TITLE, name)
            }
            startActivityForResult(i, reqSave)
        }
    }

    private fun share(name: String, mime: String, bytes: ByteArray) {
        try {
            val dir = File(cacheDir, "share").apply { mkdirs() }
            val f = File(dir, name).apply { writeBytes(bytes) }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, name))
        } catch (e: Exception) {
            toast("Teilen fehlgeschlagen")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqPick) {
            var result = WebChromeClient.FileChooserParams.parseResult(resultCode, data)
            data?.clipData?.let { clip ->
                if (resultCode == RESULT_OK && clip.itemCount > 1) {
                    result = Array(clip.itemCount) { clip.getItemAt(it).uri }
                }
            }
            val shot = cameraFile
            if (result == null && resultCode == RESULT_OK && shot != null && shot.length() > 0) {
                result = arrayOf(FileProvider.getUriForFile(this, "$packageName.fileprovider", shot))
            }
            cameraFile = null
            fileCallback?.onReceiveValue(result)
            fileCallback = null
        } else if (requestCode == reqSave) {
            val bytes = pendingBytes
            val target = data?.data
            if (resultCode == RESULT_OK && bytes != null && target != null) {
                try {
                    contentResolver.openOutputStream(target)?.use { it.write(bytes) }
                    toast("Gespeichert")
                } catch (e: Exception) {
                    toast("Speichern fehlgeschlagen")
                }
            }
        }
    }

    private fun safeName(n: String) = n.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "datei" }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    override fun onBackPressed() {
        val w = web
        if (w != null && w.canGoBack()) w.goBack() else finish()
    }

    override fun onDestroy() {
        tts?.shutdown()
        web?.destroy()
        super.onDestroy()
    }

    companion object {
        /** Verbindet window.print() und Downloads mit der App. Läuft nach jedem Seitenaufbau. */
        private const val INJECT = """
(function(){
 if(window.__av)return;window.__av=1;
 function land(){try{return Array.prototype.some.call(document.querySelectorAll('style'),function(s){return /@page[^{]*\{[^}]*landscape/.test(s.textContent)})}catch(e){return false}}
 window.print=function(){
  try{window.dispatchEvent(new Event('beforeprint'))}catch(e){}
  AndroidViewer.print(land());
  setTimeout(function(){try{window.dispatchEvent(new Event('afterprint'))}catch(e){}},800)
 };
 function save(a){
  fetch(a.href).then(function(r){return r.blob()}).then(function(b){
   var fr=new FileReader();
   fr.onload=function(){AndroidViewer.saveFile(a.getAttribute('download')||'datei',b.type||'application/octet-stream',String(fr.result).split(',')[1]||'')};
   fr.readAsDataURL(b)
  })
 }
 function isDl(a){return a&&a.hasAttribute&&a.hasAttribute('download')&&/^(blob|data):/.test(a.href)}
 var oc=HTMLAnchorElement.prototype.click;
 HTMLAnchorElement.prototype.click=function(){if(isDl(this)){save(this);return}oc.call(this)};
 document.addEventListener('click',function(e){var a=e.target.closest&&e.target.closest('a');if(isDl(a)){e.preventDefault();e.stopPropagation();save(a)}},true)
})();
"""
    }
}
