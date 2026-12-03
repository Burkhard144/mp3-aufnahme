package de.burkhard.mp3aufnahme

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue

/** Gemeinsamer Zustand zwischen Aufnahme-Dienst, Oberfläche und Kachel (alles im selben Prozess). */
object Rec {
    const val SR = 44100

    /** idle | wait | rec | pau */
    @Volatile var state = "idle"
    @Volatile var frames = 0L
    @Volatile var bytes = 0L
    @Volatile var quietSec = 0.0
    @Volatile var waitSec = 0.0
    @Volatile var kbps = 192
    @Volatile var peakL = 0f
    @Volatile var peakR = 0f
    /** Zähler: ändert sich, wenn sich die Liste der Aufnahmen geändert hat */
    @Volatile var ver = 0
    /** stop | auto | cancel | discard | projection – vom Aufnahme-Faden ausgewertet */
    @Volatile var stopReq: String? = null
    /** „Sofort“: im Wartezustand ohne Ton loslegen */
    @Volatile var forceStart = false
    /** Anzeige in Benachrichtigung, z. B. „192 kbps“ oder „Video Full HD“ */
    @Volatile var label = ""
    @Volatile var video = false

    private val msgs = ConcurrentLinkedQueue<Pair<Long, String>>()

    fun msg(s: String) {
        msgs.add(System.currentTimeMillis() to s)
        while (msgs.size > 20) msgs.poll()
    }

    /** Nur frische Meldungen – alte (z. B. während die App zu war) werden nicht mehr angezeigt */
    fun takeMsgs(): List<String> {
        val l = ArrayList<String>()
        val now = System.currentTimeMillis()
        while (true) {
            val m = msgs.poll() ?: break
            if (now - m.first < 15_000) l.add(m.second)
        }
        return l
    }

    fun elapsed(): Double = frames / SR.toDouble()

    fun takePeaks(): Pair<Float, Float> {
        val p = peakL to peakR
        peakL = 0f; peakR = 0f
        return p
    }
}

/** Einstellungen, die Oberfläche, Dienst und Kachel gemeinsam nutzen. */
object Prefs {
    fun p(c: Context) = c.getSharedPreferences("einstellungen", Context.MODE_PRIVATE)
    fun kbps(c: Context) = p(c).getInt("kbps", 192).let { if (it in listOf(128, 192, 320)) it else 192 }
    fun mono(c: Context) = p(c).getString("ch", "Stereo") == "Mono"
    fun waitStart(c: Context) = p(c).getBoolean("waitStart", true)
    fun auto(c: Context) = p(c).getBoolean("auto", false)
    fun autoSec(c: Context) = p(c).getInt("autoSec", 10).coerceIn(3, 120)
    /** audio | av | video */
    fun mode(c: Context) = p(c).getString("mode", "audio").let { if (it == "av" || it == "video") it else "audio" }
    fun fullHd(c: Context) = p(c).getString("vq", "fhd") != "hd"
    fun landscape(c: Context) = p(c).getString("orient", "land") != "port"
    fun tileAdded(c: Context) = p(c).getBoolean("kachel", false)
    fun setTileAdded(c: Context, v: Boolean) = p(c).edit().putBoolean("kachel", v).apply()

    fun toJson(c: Context): String = JSONObject()
        .put("kbps", kbps(c))
        .put("ch", if (mono(c)) "Mono" else "Stereo")
        .put("waitStart", waitStart(c))
        .put("auto", auto(c))
        .put("autoSec", autoSec(c))
        .put("mode", mode(c))
        .put("vq", if (fullHd(c)) "fhd" else "hd")
        .put("orient", if (landscape(c)) "land" else "port")
        .toString()

    fun fromJson(c: Context, json: String) {
        val o = try { JSONObject(json) } catch (e: Exception) { return }
        p(c).edit()
            .putInt("kbps", o.optInt("kbps", 192))
            .putString("ch", if (o.optString("ch") == "Mono") "Mono" else "Stereo")
            .putBoolean("waitStart", o.optBoolean("waitStart", true))
            .putBoolean("auto", o.optBoolean("auto", false))
            .putInt("autoSec", o.optInt("autoSec", 10))
            .putString("mode", o.optString("mode", "audio"))
            .putString("vq", if (o.optString("vq") == "hd") "hd" else "fhd")
            .putString("orient", if (o.optString("orient") == "port") "port" else "land")
            .apply()
    }
}

/** Dauer und Bitrate selbst aufgenommener Dateien (MediaStore kennt die Dauer erst nach dem Einlesen). */
object Meta {
    private fun p(c: Context) = c.getSharedPreferences("meta", Context.MODE_PRIVATE)
    fun put(c: Context, id: Long, durMs: Long, kbps: Int, label: String = "") { p(c).edit().putString(id.toString(), "$durMs,$kbps,$label").apply() }
    fun get(c: Context, id: Long): Pair<Long, Int>? {
        val s = p(c).getString(id.toString(), null) ?: return null
        val a = s.split(",")
        if (a.size < 2) return null
        return (a[0].toLongOrNull() ?: 0L) to (a[1].toIntOrNull() ?: 0)
    }
    fun label(c: Context, id: Long): String = p(c).getString(id.toString(), null)?.split(",")?.getOrNull(2) ?: ""
    fun remove(c: Context, id: Long) { p(c).edit().remove(id.toString()).apply() }
}

fun hms(sec: Double): String {
    val s = sec.toLong().coerceAtLeast(0)
    val h = s / 3600; val m = s % 3600 / 60; val x = s % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, x) else String.format("%02d:%02d", m, x)
}

/** Schnittstelle zum MP3-Encoder (LAME, siehe src/main/cpp) */
object Mp3 {
    init { System.loadLibrary("mp3enc") }
    external fun open(sampleRate: Int, channels: Int, kbps: Int, mono: Boolean): Long
    external fun encode(h: Long, pcm: ShortArray, frames: Int, out: ByteArray): Int
    external fun flush(h: Long, out: ByteArray): Int
    external fun close(h: Long)
}
