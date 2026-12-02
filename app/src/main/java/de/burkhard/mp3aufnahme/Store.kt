package de.burkhard.mp3aufnahme

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.BaseColumns
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val COL_NAME = MediaStore.MediaColumns.DISPLAY_NAME
private const val COL_PATH = MediaStore.MediaColumns.RELATIVE_PATH
private const val COL_PENDING = MediaStore.MediaColumns.IS_PENDING
private const val COL_SIZE = MediaStore.MediaColumns.SIZE
private const val COL_ADDED = MediaStore.MediaColumns.DATE_ADDED
private const val COL_DUR = MediaStore.Audio.AudioColumns.DURATION

/** Eine MP3-Datei in Musik/MP3-Aufnahmen, in die während der Aufnahme geschrieben wird. */
class Output private constructor(private val ctx: Context, val uri: Uri, private val pfd: ParcelFileDescriptor) {
    private val fos = FileOutputStream(pfd.fileDescriptor)
    var bytes = 0L
        private set

    fun write(b: ByteArray, n: Int) {
        if (n > 0) { fos.write(b, 0, n); bytes += n }
    }

    /** Stille am Ende abschneiden */
    fun truncate(len: Long) {
        if (len in 0 until bytes) {
            try { fos.flush(); fos.channel.truncate(len); bytes = len } catch (_: Exception) {}
        }
    }

    fun finish(durMs: Long, kbps: Int) {
        try { fos.flush(); fos.fd.sync() } catch (_: Exception) {}
        try { fos.close() } catch (_: Exception) {}
        try { pfd.close() } catch (_: Exception) {}
        try {
            val v = ContentValues()
            v.put(COL_PENDING, 0)
            ctx.contentResolver.update(uri, v, null, null)
        } catch (_: Exception) {}
        Meta.put(ctx, ContentUris.parseId(uri), durMs, kbps)
    }

    fun delete() {
        try { fos.close() } catch (_: Exception) {}
        try { pfd.close() } catch (_: Exception) {}
        try { ctx.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
    }

    companion object {
        fun create(ctx: Context): Output? {
            val name = "Aufnahme " + SimpleDateFormat("dd.MM.yyyy HH.mm", Locale.GERMANY).format(Date())
            val v = ContentValues()
            v.put(COL_NAME, "$name.mp3")
            v.put(MediaStore.MediaColumns.MIME_TYPE, "audio/mpeg")
            v.put(MediaStore.MediaColumns.TITLE, name)
            v.put(COL_PATH, Store.FOLDER)
            v.put(COL_PENDING, 1)
            return try {
                val uri = ctx.contentResolver.insert(Store.coll(), v) ?: return null
                val pfd = ctx.contentResolver.openFileDescriptor(uri, "rw")
                if (pfd == null) { ctx.contentResolver.delete(uri, null, null); null } else Output(ctx, uri, pfd)
            } catch (e: Exception) { null }
        }
    }
}

object Store {
    val FOLDER = Environment.DIRECTORY_MUSIC + "/MP3-Aufnahmen"
    private const val SEL = "$COL_PATH LIKE ?"
    private fun args() = arrayOf("$FOLDER%")

    fun coll(): Uri = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    fun uri(id: Long): Uri = ContentUris.withAppendedId(coll(), id)

    fun list(c: Context): String {
        val arr = JSONArray()
        val proj = arrayOf(BaseColumns._ID, COL_NAME, COL_ADDED, COL_DUR, COL_SIZE)
        try {
            c.contentResolver.query(coll(), proj, SEL, args(), "$COL_ADDED DESC")?.use { cur ->
                while (cur.moveToNext()) {
                    val id = cur.getLong(0)
                    val name = (cur.getString(1) ?: "").replace(Regex("\\.mp3$", RegexOption.IGNORE_CASE), "")
                    val added = cur.getLong(2) * 1000
                    var dur = cur.getLong(3)
                    val size = cur.getLong(4)
                    val meta = Meta.get(c, id)
                    if (meta != null && meta.first > 0) dur = meta.first
                    var kbps = meta?.second ?: 0
                    if (kbps <= 0) kbps = if (dur > 0) (size * 8 / dur).toInt() else 192
                    if (dur <= 0 && kbps > 0) dur = size * 8 / kbps
                    arr.put(JSONObject().put("id", id).put("name", name).put("date", added)
                        .put("dur", dur / 1000.0).put("kbps", kbps).put("size", size))
                }
            }
        } catch (_: Exception) {}
        return arr.toString()
    }

    fun rename(c: Context, id: Long, raw: String): String {
        val name = raw.replace(Regex("[\\\\/:*?\"<>|]"), "").trim().take(80)
        if (name.isEmpty()) return JSONObject().put("ok", false).put("err", "Bitte einen Namen eingeben").toString()
        return try {
            val v = ContentValues()
            v.put(COL_NAME, "$name.mp3")
            v.put(MediaStore.MediaColumns.TITLE, name)
            val n = c.contentResolver.update(uri(id), v, null, null)
            if (n > 0) { Rec.ver++; JSONObject().put("ok", true).put("name", name).toString() }
            else JSONObject().put("ok", false).put("err", "Umbenennen hat nicht geklappt").toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("err", "Diesen Namen gibt es vielleicht schon").toString()
        }
    }

    fun delete(c: Context, id: Long): Boolean = try {
        val ok = c.contentResolver.delete(uri(id), null, null) > 0
        if (ok) { Meta.remove(c, id); Rec.ver++ }
        ok
    } catch (_: Exception) { false }

    /** Nach einem Absturz liegen Dateien noch als „unfertig“ vor – die werden hier gerettet. */
    fun recover(c: Context) {
        if (Build.VERSION.SDK_INT < 30 || Rec.state != "idle") return
        var saved = 0
        try {
            val q = Bundle()
            q.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "$SEL AND $COL_PENDING=1")
            q.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args())
            q.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            val ids = ArrayList<Long>()
            c.contentResolver.query(coll(), arrayOf(BaseColumns._ID), q, null)?.use { cur ->
                while (cur.moveToNext()) ids.add(cur.getLong(0))
            }
            for (id in ids) {
                val u = uri(id)
                val size = try { c.contentResolver.openFileDescriptor(u, "r")?.use { it.statSize } ?: 0L } catch (_: Exception) { 0L }
                if (size > 4096) {
                    val v = ContentValues()
                    v.put(COL_PENDING, 0)
                    c.contentResolver.update(u, v, null, null)
                    saved++
                } else {
                    c.contentResolver.delete(u, null, null)
                }
            }
        } catch (_: Exception) {}
        if (saved > 0) {
            Rec.ver++
            Rec.msg(if (saved == 1) "Eine unterbrochene Aufnahme wurde gerettet" else "$saved unterbrochene Aufnahmen wurden gerettet")
        }
    }
}

/** Abspielen in der App. Die eigene Wiedergabe wird nie mit aufgenommen. */
object Player {
    private var mp: MediaPlayer? = null
    @Volatile var id = -1L
        private set
    @Volatile var playing = false
        private set

    fun toggle(c: Context, newId: Long) {
        val m = mp
        if (m != null && id == newId) {
            try {
                if (m.isPlaying) { m.pause(); playing = false } else { m.start(); playing = true }
            } catch (_: Exception) { release() }
            return
        }
        release()
        try {
            val p = MediaPlayer()
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
                    .build()
            )
            p.setDataSource(c, Store.uri(newId))
            p.prepare()
            p.setOnCompletionListener { playing = false; try { it.seekTo(0) } catch (_: Exception) {} }
            p.start()
            mp = p; id = newId; playing = true
        } catch (e: Exception) {
            release()
            Rec.msg("Die Datei lässt sich nicht abspielen")
        }
    }

    fun seek(sec: Double) {
        try { mp?.seekTo((sec * 1000).toInt()) } catch (_: Exception) {}
    }

    fun pos(): Double = try { (mp?.currentPosition ?: 0) / 1000.0 } catch (_: Exception) { 0.0 }

    fun release() {
        try { mp?.release() } catch (_: Exception) {}
        mp = null; id = -1L; playing = false
    }
}
