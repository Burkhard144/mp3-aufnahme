package de.burkhard.mp3aufnahme

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Bildschirm-Aufnahme als MP4: Bild (H.264) über ein virtuelles Display, Ton (AAC) aus dem Aufnahme-Faden.
 * Der Encoder läuft ab dem Start; in die Datei geschrieben wird erst ab begin() (z. B. wenn Ton erkannt wurde).
 */
class VideoRec(
    private val ctx: Context,
    private val projection: MediaProjection,
    val withAudio: Boolean,
    private val audioKbps: Int,
    private val fullHd: Boolean,
    private val landscape: Boolean,
    private val mono: Boolean,
) {
    private val lock = Object()
    private var venc: MediaCodec? = null
    private var aenc: MediaCodec? = null
    private var surface: Surface? = null
    private var display: VirtualDisplay? = null
    private var muxer: MediaMuxer? = null
    private var out: VOutput? = null
    private var vFormat: MediaFormat? = null
    private var aFormat: MediaFormat? = null
    private var vTrack = -1
    private var aTrack = -1
    private var vThread: Thread? = null
    private val pendingAudio = ArrayList<Pair<ByteArray, MediaCodec.BufferInfo>>()

    @Volatile private var started = false
    @Volatile private var writing = false
    @Volatile private var needKey = true
    @Volatile private var baseUs = 0L
    @Volatile private var pausedUs = 0L
    @Volatile private var resumeUs = 0L
    @Volatile private var stopping = false
    private var pauseStartUs = 0L
    private var lastKeyReq = 0L
    private var audioFrames = 0L
    private var lastAudioPts = 0L

    @Volatile var lastVideoUs = 0L
        private set
    @Volatile var bytes = 0L
        private set
    var width = 0
        private set
    var height = 0
        private set
    val label: String get() = if (fullHd) "Full HD" else "HD"

    private fun nowUs() = System.nanoTime() / 1000

    /** Encoder und virtuelles Display einrichten. false = Gerät kann es nicht. */
    fun prepare(): Boolean {
        return try {
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            pickSize(enc)
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, if (fullHd) 8_000_000 else 4_000_000)
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            fmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / 30)
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = enc.createInputSurface()
            enc.start()
            venc = enc

            val dpi = ctx.resources.displayMetrics.densityDpi
            display = projection.createVirtualDisplay(
                "MP3-Aufnahme", width, height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
            )

            if (withAudio) {
                val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, Rec.SR, 2)
                af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                af.setInteger(MediaFormat.KEY_BIT_RATE, min(audioKbps, 256) * 1000)
                af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                val a = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                a.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                a.start()
                aenc = a
            }
            vThread = Thread({ drainVideo() }, "Video").also { it.start() }
            true
        } catch (e: Exception) {
            release()
            false
        }
    }

    /** Bildgröße: Seitenverhältnis des Displays, lange Seite 1920 (Full HD) bzw. 1280 (HD) */
    private fun pickSize(enc: MediaCodec) {
        val dm = DisplayMetrics()
        try {
            @Suppress("DEPRECATION")
            ctx.getSystemService(DisplayManager::class.java).getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        } catch (_: Exception) { dm.widthPixels = 1080; dm.heightPixels = 2400 }
        val longPx = max(dm.widthPixels, dm.heightPixels).toDouble()
        val shortPx = min(dm.widthPixels, dm.heightPixels).toDouble()
        val ratio = if (longPx > 0) shortPx / longPx else 9.0 / 16.0
        val caps = try { enc.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities } catch (_: Exception) { null }
        val tries = if (fullHd) listOf(1920, 1600, 1280, 960) else listOf(1280, 960, 640)
        var lw = 1280; var sh = 720
        for (l in tries) {
            val s = ((l * ratio) / 16).roundToInt() * 16
            val w = if (landscape) l else s
            val h = if (landscape) s else l
            lw = l; sh = s
            if (caps == null || caps.isSizeSupported(w, h)) break
        }
        width = if (landscape) lw else sh
        height = if (landscape) sh else lw
    }

    private fun requestKey() {
        val now = System.currentTimeMillis()
        if (now - lastKeyReq < 300) return
        lastKeyReq = now
        try {
            val b = Bundle()
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            venc?.setParameters(b)
        } catch (_: Exception) {}
    }

    /** Ab jetzt in die Datei schreiben */
    fun begin(): Boolean {
        val o = VOutput.create(ctx) ?: return false
        val m = try { MediaMuxer(o.pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) } catch (e: Exception) { o.delete(); return false }
        synchronized(lock) {
            out = o
            muxer = m
            baseUs = nowUs(); resumeUs = baseUs; pausedUs = 0
            needKey = true
            writing = true
            tryStartLocked()
        }
        requestKey()
        return true
    }

    fun pause() {
        if (!writing) return
        writing = false
        pauseStartUs = nowUs()
    }

    fun resume() {
        if (writing || muxer == null) return
        val now = nowUs()
        pausedUs += now - pauseStartUs
        resumeUs = now
        needKey = true
        requestKey()
        writing = true
    }

    private fun tryStartLocked() {
        val m = muxer ?: return
        val vf = vFormat ?: return
        if (started) return
        if (withAudio && aFormat == null) return
        vTrack = m.addTrack(vf)
        if (withAudio) aTrack = m.addTrack(aFormat!!)
        m.start()
        started = true
        for ((b, i) in pendingAudio) {
            val info = MediaCodec.BufferInfo()
            info.set(0, b.size, i.presentationTimeUs, i.flags)
            m.writeSampleData(aTrack, ByteBuffer.wrap(b), info)
        }
        pendingAudio.clear()
        needKey = true
    }

    private fun drainVideo() {
        val enc = venc ?: return
        val info = MediaCodec.BufferInfo()
        var eosDeadline = 0L
        while (true) {
            val idx = try { enc.dequeueOutputBuffer(info, 10_000) } catch (e: Exception) { break }
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> synchronized(lock) {
                    vFormat = enc.outputFormat
                    tryStartLocked()
                }
                idx >= 0 -> {
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        try { writeVideo(enc.getOutputBuffer(idx), info) } catch (_: Exception) {}
                    }
                    try { enc.releaseOutputBuffer(idx, false) } catch (_: Exception) {}
                    if (eos) break
                }
                stopping -> {
                    if (eosDeadline == 0L) eosDeadline = System.currentTimeMillis() + 1500
                    else if (System.currentTimeMillis() > eosDeadline) break
                }
            }
        }
    }

    private fun writeVideo(buf: ByteBuffer?, info: MediaCodec.BufferInfo) {
        if (buf == null || !writing || !started) return
        if (info.presentationTimeUs < resumeUs) return
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if (needKey) {
            if (!key) { requestKey(); return }
            needKey = false
        }
        val rel = info.presentationTimeUs - baseUs - pausedUs
        if (rel < 0 || rel < lastVideoUs) return
        val i2 = MediaCodec.BufferInfo()
        i2.set(info.offset, info.size, rel, info.flags)
        synchronized(lock) { muxer?.writeSampleData(vTrack, buf, i2) }
        lastVideoUs = rel
        bytes += info.size
    }

    /** Ton aus dem Aufnahme-Faden (16 bit, Stereo, verschachtelt) */
    fun audio(pcm: ShortArray, n: Int) {
        val enc = aenc ?: return
        if (!writing) return
        if (mono) {
            var i = 0
            while (i + 1 < n) { val m = ((pcm[i] + pcm[i + 1]) / 2).toShort(); pcm[i] = m; pcm[i + 1] = m; i += 2 }
        }
        var off = 0
        try {
            while (off < n) {
                val ii = enc.dequeueInputBuffer(5_000)
                if (ii < 0) break
                val ib = enc.getInputBuffer(ii) ?: break
                ib.clear()
                ib.order(ByteOrder.nativeOrder())
                val cnt = min(n - off, ib.remaining() / 2) and 1.inv()
                if (cnt <= 0) { enc.queueInputBuffer(ii, 0, 0, lastAudioPts, 0); break }
                ib.asShortBuffer().put(pcm, off, cnt)
                lastAudioPts = audioFrames * 1_000_000L / Rec.SR
                enc.queueInputBuffer(ii, 0, cnt * 2, lastAudioPts, 0)
                audioFrames += cnt / 2
                off += cnt
            }
        } catch (_: Exception) {}
        drainAudio(false)
    }

    private fun drainAudio(eos: Boolean) {
        val enc = aenc ?: return
        val info = MediaCodec.BufferInfo()
        val deadline = System.currentTimeMillis() + 1500
        while (true) {
            val idx = try { enc.dequeueOutputBuffer(info, if (eos) 10_000 else 0) } catch (e: Exception) { return }
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!eos || System.currentTimeMillis() > deadline) return
                continue
            }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(lock) { aFormat = enc.outputFormat; tryStartLocked() }
                continue
            }
            if (idx < 0) continue
            val ob = enc.getOutputBuffer(idx)
            val isEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            if (ob != null && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                synchronized(lock) {
                    val m = muxer
                    if (started && m != null) {
                        try { m.writeSampleData(aTrack, ob, info) } catch (_: Exception) {}
                    } else {
                        val b = ByteArray(info.size)
                        ob.position(info.offset); ob.limit(info.offset + info.size); ob.get(b)
                        val copy = MediaCodec.BufferInfo(); copy.set(0, info.size, info.presentationTimeUs, info.flags)
                        if (pendingAudio.size < 500) pendingAudio.add(b to copy)
                    }
                }
                bytes += info.size
            }
            try { enc.releaseOutputBuffer(idx, false) } catch (_: Exception) {}
            if (isEos) return
        }
    }

    /**
     * Aufnahme abschließen. trimEndUs: bei Auto-Stopp die Stelle, bis zu der behalten wird.
     * Ergebnis: Dauer in ms, oder -1, wenn nichts gespeichert wurde.
     */
    fun finish(trimEndUs: Long?): Long {
        // Ende signalisieren und Restdaten abholen
        try { venc?.signalEndOfInputStream() } catch (_: Exception) {}
        stopping = true
        aenc?.let { a ->
            try {
                val ii = a.dequeueInputBuffer(10_000)
                if (ii >= 0) a.queueInputBuffer(ii, 0, 0, lastAudioPts + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            } catch (_: Exception) {}
            if (writing) drainAudio(true)
        }
        try { vThread?.join(3000) } catch (_: Exception) {}
        writing = false
        var ok = false
        synchronized(lock) {
            try { if (started) { muxer?.stop(); ok = true } } catch (_: Exception) { ok = false }
            try { muxer?.release() } catch (_: Exception) {}
            muxer = null
        }
        release()
        val o = out ?: return -1
        val total = lastVideoUs
        if (!ok || total < 500_000) { o.delete(); return -1 }
        o.closeFd()
        var dur = total
        if (trimEndUs != null && trimEndUs in 1 until total - 300_000) {
            if (Mp4Trim.trim(ctx, o.uri, trimEndUs)) dur = trimEndUs
        }
        o.publish(dur / 1000, label)
        return dur / 1000
    }

    fun discard() {
        stopping = true
        try { venc?.signalEndOfInputStream() } catch (_: Exception) {}
        try { vThread?.join(1500) } catch (_: Exception) {}
        writing = false
        synchronized(lock) {
            try { if (started) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            muxer = null
        }
        release()
        out?.delete()
    }

    private fun release() {
        try { display?.release() } catch (_: Exception) {}
        display = null
        try { venc?.stop() } catch (_: Exception) {}
        try { venc?.release() } catch (_: Exception) {}
        venc = null
        try { aenc?.stop() } catch (_: Exception) {}
        try { aenc?.release() } catch (_: Exception) {}
        aenc = null
        try { surface?.release() } catch (_: Exception) {}
        surface = null
    }
}
