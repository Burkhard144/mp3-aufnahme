package de.burkhard.mp3aufnahme

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMuxer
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
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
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

/** Eine MP4-Datei in Filme/Video-Aufnahmen; MediaMuxer schreibt über den Dateideskriptor hinein. */
class VOutput private constructor(private val ctx: Context, val uri: Uri, val pfd: ParcelFileDescriptor) {
    fun closeFd() { try { pfd.close() } catch (_: Exception) {} }

    fun publish(durMs: Long, label: String) {
        try {
            val v = ContentValues()
            v.put(COL_PENDING, 0)
            ctx.contentResolver.update(uri, v, null, null)
        } catch (_: Exception) {}
        Meta.put(ctx, -ContentUris.parseId(uri), durMs, 0, label)
    }

    fun delete() {
        closeFd()
        try { ctx.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
    }

    companion object {
        fun create(ctx: Context): VOutput? {
            val name = "Video " + SimpleDateFormat("dd.MM.yyyy HH.mm", Locale.GERMANY).format(Date())
            val v = ContentValues()
            v.put(COL_NAME, "$name.mp4")
            v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            v.put(MediaStore.MediaColumns.TITLE, name)
            v.put(COL_PATH, Store.VFOLDER)
            v.put(COL_PENDING, 1)
            return try {
                val uri = ctx.contentResolver.insert(Store.vcoll(), v) ?: return null
                val pfd = ctx.contentResolver.openFileDescriptor(uri, "rw")
                if (pfd == null) { ctx.contentResolver.delete(uri, null, null); null } else VOutput(ctx, uri, pfd)
            } catch (e: Exception) { null }
        }
    }
}

object Store {
    val FOLDER = Environment.DIRECTORY_MUSIC + "/MP3-Aufnahmen"
    val VFOLDER = Environment.DIRECTORY_MOVIES + "/Video-Aufnahmen"
    private const val SEL = "$COL_PATH LIKE ?"
    private fun args() = arrayOf("$FOLDER%")
    private fun vargs() = arrayOf("$VFOLDER%")

    fun coll(): Uri = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    fun vcoll(): Uri = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    fun uri(id: Long): Uri = ContentUris.withAppendedId(coll(), id)
    /** Videos haben in der App negative Nummern, MP3s positive */
    fun uriFor(id: Long): Uri = if (id < 0) ContentUris.withAppendedId(vcoll(), -id) else uri(id)
    fun mimeFor(id: Long) = if (id < 0) "video/mp4" else "audio/mpeg"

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
                    arr.put(JSONObject().put("id", id).put("type", "a").put("name", name).put("date", added)
                        .put("dur", dur / 1000.0).put("kbps", kbps).put("size", size))
                }
            }
        } catch (_: Exception) {}
        // Videos
        try {
            val vproj = arrayOf(BaseColumns._ID, COL_NAME, COL_ADDED, MediaStore.Video.VideoColumns.DURATION, COL_SIZE,
                MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT)
            c.contentResolver.query(vcoll(), vproj, SEL, vargs(), null)?.use { cur ->
                while (cur.moveToNext()) {
                    val id = -cur.getLong(0)
                    val name = (cur.getString(1) ?: "").replace(Regex("\\.mp4$", RegexOption.IGNORE_CASE), "")
                    var dur = cur.getLong(3)
                    val meta = Meta.get(c, id)
                    if (meta != null && meta.first > 0) dur = meta.first
                    var res = Meta.label(c, id)
                    if (res.isEmpty()) {
                        val shortSide = minOf(cur.getInt(5), cur.getInt(6))
                        res = when { shortSide >= 1000 -> "Full HD"; shortSide >= 700 -> "HD"; shortSide > 0 -> "Video"; else -> "Video" }
                    }
                    arr.put(JSONObject().put("id", id).put("type", "v").put("name", name).put("date", cur.getLong(2) * 1000)
                        .put("dur", dur / 1000.0).put("kbps", 0).put("res", res).put("size", cur.getLong(4)))
                }
            }
        } catch (_: Exception) {}
        // nach Datum sortieren (neueste oben)
        val all = (0 until arr.length()).map { arr.getJSONObject(it) }.sortedByDescending { it.optLong("date") }
        return JSONArray(all).toString()
    }

    fun rename(c: Context, id: Long, raw: String): String {
        val name = raw.replace(Regex("[\\\\/:*?\"<>|]"), "").trim().take(80)
        if (name.isEmpty()) return JSONObject().put("ok", false).put("err", "Bitte einen Namen eingeben").toString()
        return try {
            val v = ContentValues()
            v.put(COL_NAME, if (id < 0) "$name.mp4" else "$name.mp3")
            v.put(MediaStore.MediaColumns.TITLE, name)
            val n = c.contentResolver.update(uriFor(id), v, null, null)
            if (n > 0) { Rec.ver++; JSONObject().put("ok", true).put("name", name).toString() }
            else JSONObject().put("ok", false).put("err", "Umbenennen hat nicht geklappt").toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("err", "Diesen Namen gibt es vielleicht schon").toString()
        }
    }

    fun delete(c: Context, id: Long): Boolean = try {
        val ok = c.contentResolver.delete(uriFor(id), null, null) > 0
        if (ok) { Meta.remove(c, id); Rec.ver++ }
        ok
    } catch (_: Exception) { false }

    /** Nach einem Absturz liegen Dateien noch als „unfertig“ vor – die werden hier gerettet. */
    fun recover(c: Context) {
        if (Build.VERSION.SDK_INT < 30 || Rec.state != "idle") return
        var saved = 0
        for (video in listOf(false, true)) try {
            val q = Bundle()
            q.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "$SEL AND $COL_PENDING=1")
            q.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, if (video) vargs() else args())
            q.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            val ids = ArrayList<Long>()
            c.contentResolver.query(if (video) vcoll() else coll(), arrayOf(BaseColumns._ID), q, null)?.use { cur ->
                while (cur.moveToNext()) ids.add(cur.getLong(0))
            }
            for (id in ids) {
                val u = if (video) uriFor(-id) else uri(id)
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

/** Kürzt ein MP4 am Ende (für den Auto-Stopp): kopiert alle Stücke bis endUs in eine neue Datei. */
object Mp4Trim {
    fun trim(c: Context, uri: Uri, endUs: Long): Boolean {
        val tmp = File(c.cacheDir, "kuerzen.mp4")
        try {
            c.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val ex = MediaExtractor()
                ex.setDataSource(pfd.fileDescriptor)
                val mux = MediaMuxer(tmp.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val map = IntArray(ex.trackCount)
                var maxSize = 1 shl 20
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    ex.selectTrack(i)
                    map[i] = mux.addTrack(f)
                    if (f.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE)) maxSize = maxOf(maxSize, f.getInteger(android.media.MediaFormat.KEY_MAX_INPUT_SIZE))
                }
                mux.start()
                val buf = ByteBuffer.allocate(maxOf(maxSize, 4 shl 20))
                val info = MediaCodec.BufferInfo()
                while (true) {
                    val n = ex.readSampleData(buf, 0)
                    if (n < 0) break
                    val t = ex.sampleTime
                    if (t <= endUs) {
                        val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        info.set(0, n, t, flags)
                        mux.writeSampleData(map[ex.sampleTrackIndex], buf, info)
                    }
                    ex.advance()
                }
                mux.stop(); mux.release(); ex.release()
            } ?: return false
            c.contentResolver.openFileDescriptor(uri, "rwt")?.use { out ->
                FileOutputStream(out.fileDescriptor).use { os -> FileInputStream(tmp).use { it.copyTo(os, 1 shl 16) } }
            } ?: return false
            return true
        } catch (e: Exception) {
            return false
        } finally {
            tmp.delete()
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
