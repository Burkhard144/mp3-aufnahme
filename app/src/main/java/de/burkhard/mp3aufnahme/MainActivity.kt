package de.burkhard.mp3aufnahme

import android.annotation.SuppressLint
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsetsController
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        val dark = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        web.setBackgroundColor(if (dark) Color.parseColor("#0F1013") else Color.parseColor("#DDE8F4"))
        setBars(dark)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(this), "App")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.scheme == "http" || u.scheme == "https") {
                    try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: Exception) {}
                    return true
                }
                return false
            }
        }
        setContentView(web)
        web.loadUrl("file:///android_asset/www/index.html")
        Thread { Store.recover(applicationContext) }.start()
    }

    @Deprecated("Zurück-Taste")
    override fun onBackPressed() {
        web.evaluateJavascript("window.onBack?String(onBack()):'false'") { r ->
            if (r?.contains("true") != true) finish()
        }
    }

    fun setBars(dark: Boolean) {
        val c = if (dark) Color.parseColor("#121316") else Color.parseColor("#D6E5F6")
        @Suppress("DEPRECATION")
        window.statusBarColor = c
        @Suppress("DEPRECATION")
        window.navigationBarColor = if (dark) Color.parseColor("#0F1013") else Color.parseColor("#DDE8F4")
        if (Build.VERSION.SDK_INT >= 30) {
            val flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (dark) 0 else flags, flags)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (dark) 0 else
                (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR)
        }
    }

    fun startRecording() {
        if (RecService.running) return
        startActivity(Intent(this, StartActivity::class.java))
    }

    fun share(id: Long) {
        val i = Intent(Intent.ACTION_SEND).setType(Store.mimeFor(id))
            .putExtra(Intent.EXTRA_STREAM, Store.uriFor(id))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(Intent.createChooser(i, "Aufnahme teilen")) } catch (_: Exception) { Rec.msg("Teilen ist gerade nicht möglich") }
    }

    fun openWith(id: Long) {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(Store.uriFor(id), Store.mimeFor(id))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(Intent.createChooser(i, "Öffnen mit")) } catch (_: Exception) { Rec.msg("Keine passende App gefunden") }
    }

    /** Videos spielt der Video-Player des Handys ab */
    fun playVideo(id: Long) {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(Store.uriFor(id), "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(i) } catch (_: Exception) { openWith(id) }
    }

    fun requestTile() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val sbm = getSystemService(StatusBarManager::class.java)
                sbm.requestAddTileService(
                    ComponentName(this, RecTile::class.java),
                    getString(R.string.tile_label),
                    Icon.createWithResource(this, R.drawable.ic_tile),
                    mainExecutor
                ) { r ->
                    when (r) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> {
                            Prefs.setTileAdded(this, true); Rec.msg("Kachel hinzugefügt. Du findest sie im Kontrollzentrum.")
                        }
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> {
                            Prefs.setTileAdded(this, true); Rec.msg("Die Kachel ist schon im Kontrollzentrum")
                        }
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Rec.msg("Kachel nicht hinzugefügt")
                        else -> Rec.msg(MANUAL)
                    }
                }
                return
            } catch (_: Exception) {}
        }
        Rec.msg(MANUAL)
    }

    companion object {
        const val MANUAL = "Bitte die Kachel von Hand hinzufügen: Kontrollzentrum öffnen, auf Bearbeiten tippen und „MP3-Aufnahme“ hinzufügen."
    }
}

/** Verbindung zwischen der Oberfläche (index.html) und der App – in JavaScript als „App“ erreichbar. */
class Bridge(private val a: MainActivity) {
    private val c = a.applicationContext
    private val main = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun poll(): String {
        val (l, r) = Rec.takePeaks()
        val o = JSONObject()
            .put("rec", Rec.state)
            .put("el", Rec.elapsed())
            .put("bytes", Rec.bytes)
            .put("l", l.toDouble())
            .put("r", r.toDouble())
            .put("quiet", Rec.quietSec)
            .put("waitT", Rec.waitSec)
            .put("kbps", Rec.kbps)
            .put("ver", Rec.ver)
            .put("msgs", JSONArray(Rec.takeMsgs()))
        if (Player.id >= 0) o.put("play", JSONObject().put("id", Player.id).put("pos", Player.pos()).put("playing", Player.playing))
        return o.toString()
    }

    @JavascriptInterface fun start() { main.post { a.startRecording() } }
    @JavascriptInterface fun pause() { RecService.control(c, "pause") }
    @JavascriptInterface fun stop() { RecService.control(c, "stop") }
    @JavascriptInterface fun now() { RecService.control(c, "now") }
    @JavascriptInterface fun discard() { RecService.control(c, "discard") }

    @JavascriptInterface fun list(): String = Store.list(c)
    @JavascriptInterface fun play(id: String) {
        val n = id.toLongOrNull() ?: return
        main.post { if (n < 0) { Player.release(); a.playVideo(n) } else Player.toggle(c, n) }
    }
    @JavascriptInterface fun seek(id: String, sec: Double) { if (id.toLongOrNull() == Player.id) main.post { Player.seek(sec) } }
    @JavascriptInterface fun share(id: String) { val n = id.toLongOrNull() ?: return; main.post { a.share(n) } }
    @JavascriptInterface fun openWith(id: String) { val n = id.toLongOrNull() ?: return; main.post { a.openWith(n) } }
    @JavascriptInterface fun rename(id: String, name: String): String =
        Store.rename(c, id.toLongOrNull() ?: -1L, name)
    @JavascriptInterface fun del(id: String): Boolean {
        val n = id.toLongOrNull() ?: return false
        if (Player.id == n) main.post { Player.release() }
        return Store.delete(c, n)
    }

    @JavascriptInterface fun settings(): String = Prefs.toJson(c)
    @JavascriptInterface fun setSettings(json: String) { Prefs.fromJson(c, json) }
    @JavascriptInterface fun setDark(dark: Boolean) { main.post { a.setBars(dark) } }
    @JavascriptInterface fun addTile() { main.post { a.requestTile() } }
    @JavascriptInterface fun tileAdded(): Boolean = Prefs.tileAdded(c)
    @JavascriptInterface fun version(): String = try {
        c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: ""
    } catch (_: Exception) { "" }
}
