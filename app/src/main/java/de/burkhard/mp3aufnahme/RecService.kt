package de.burkhard.mp3aufnahme

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.service.quicksettings.TileService
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * Nimmt den Innenton (alles, was als Medienton abgespielt wird) auf und schreibt ihn direkt als MP3.
 * Läuft als Vordergrund-Dienst mit Benachrichtigung weiter, während man im Video ist.
 */
class RecService : Service() {

    companion object {
        const val A_START = "start"
        const val A_PAUSE = "pause"
        const val A_STOP = "stop"
        private const val CH = "aufnahme"
        private const val NID = 7
        /** Ab diesem Spitzenwert (von 32767) gilt ein Block als „Ton“ (etwa -58 dB) */
        private const val THRESH = 40

        @Volatile var running = false
            private set
        @Volatile private var inst: RecService? = null

        /** Steuerung aus Oberfläche, Kachel und Benachrichtigung */
        fun control(c: Context, what: String) {
            if (!running) return
            when (what) {
                "pause" -> if (Rec.state == "rec") Rec.state = "pau" else if (Rec.state == "pau") Rec.state = "rec"
                "stop" -> Rec.stopReq = if (Rec.state == "wait") "cancel" else "stop"
                "cancel" -> Rec.stopReq = "cancel"
                "discard" -> Rec.stopReq = "discard"
                "now" -> if (Rec.state == "wait") Rec.forceStart = true
            }
            inst?.refreshSoon()
            updateTile(c)
        }

        fun updateTile(c: Context) {
            try { TileService.requestListeningState(c, ComponentName(c, RecTile::class.java)) } catch (_: Exception) {}
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var video: VideoRec? = null
    private var wake: PowerManager.WakeLock? = null
    private var lastState = ""
    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            refresh()
            handler.postDelayed(this, 1000)
        }
    }
    private val projCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (running && Rec.stopReq == null) Rec.stopReq = if (Rec.state == "wait") "cancel" else "projection"
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        inst = this
    }

    override fun onDestroy() {
        if (running && Rec.stopReq == null) Rec.stopReq = "stop"
        inst = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            A_START -> start(intent)
            A_PAUSE -> control(this, "pause")
            A_STOP -> control(this, "stop")
        }
        if (!running && intent?.action != A_START) stopSelf()
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun start(intent: Intent) {
        if (running) return
        createChannel()
        Rec.stopReq = null
        Rec.forceStart = false
        Rec.frames = 0; Rec.bytes = 0; Rec.quietSec = 0.0; Rec.waitSec = 0.0
        Rec.kbps = Prefs.kbps(this)
        val mode = Prefs.mode(this)
        Rec.video = mode != "audio"
        Rec.label = if (Rec.video) "Video " + (if (Prefs.fullHd(this)) "Full HD" else "HD") else "${Rec.kbps} kbps"
        Rec.state = if (Prefs.waitStart(this)) "wait" else "rec"

        // 1. Vordergrund-Dienst (muss vor der Freigabe passieren)
        val ok = try {
            val types = if (Build.VERSION.SDK_INT >= 30)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            startForeground(NID, buildNotif(), types)
            true
        } catch (e: Exception) {
            try { startForeground(NID, buildNotif(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION); true } catch (e2: Exception) { false }
        }
        if (!ok) { fail("Die Aufnahme konnte nicht gestartet werden."); return }

        // 2. Freigabe von Android
        val code = intent.getIntExtra("code", 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("data", Intent::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra("data")
        val mp = try {
            if (data == null) null else getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
        } catch (e: Exception) { null }
        if (mp == null) { fail("Android hat die Aufnahme nicht freigegeben."); return }
        projection = mp
        mp.registerCallback(projCallback, handler)

        // 3. Innenton abgreifen – nur Medien, Spiele und Unbekanntes (keine Benachrichtigungen, Klingeltöne, Anrufe)
        val ar = try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(Rec.SR)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(Rec.SR, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(max(minBuf * 4, Rec.SR * 4 / 2))
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
        } catch (e: Exception) { null }
        if (ar == null || ar.state != AudioRecord.STATE_INITIALIZED) {
            try { ar?.release() } catch (_: Exception) {}
            fail("Der Handy-Ton lässt sich gerade nicht aufnehmen.")
            return
        }
        try { ar.startRecording() } catch (e: Exception) {}
        if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            ar.release()
            fail("Der Handy-Ton lässt sich gerade nicht aufnehmen.")
            return
        }
        record = ar

        // 4. Bei Video: Bildschirm-Encoder vorbereiten
        if (Rec.video) {
            val v = VideoRec(this, mp, mode == "av", Rec.kbps, Prefs.fullHd(this), Prefs.landscape(this), Prefs.mono(this))
            if (!v.prepare()) {
                try { ar.stop() } catch (_: Exception) {}
                ar.release(); record = null
                fail("Video-Aufnahme wird von diesem Gerät nicht unterstützt.")
                return
            }
            video = v
        }

        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mp3aufnahme:aufnahme").also {
                try { it.acquire(8 * 60 * 60 * 1000L) } catch (_: Exception) {}
            }

        running = true
        lastState = Rec.state
        Thread({ loop() }, "Aufnahme").start()
        handler.post(ticker)
        updateTile(this)
        if (Rec.state == "rec") Rec.msg("Aufnahme läuft, jetzt das Video abspielen")
        else Rec.msg("Bereit. Jetzt zum Video wechseln und abspielen")
    }

    private fun level(peak: Int): Float {
        if (peak <= 0) return 0f
        val db = 20 * log10(peak / 32768.0)
        return ((db + 60) / 60).toFloat().coerceIn(0f, 1f)
    }

    /** Aufnahme-Faden: liest 20-ms-Blöcke, wartet ggf. auf Ton und schreibt MP3 */
    private fun loop() {
        val ar = record ?: return
        val frames = Rec.SR / 50
        val buf = ShortArray(frames * 2)
        val out = ByteArray((frames * 1.25 + 7200).toInt())
        val preroll = ArrayDeque<ShortArray>()
        val kbps = Rec.kbps
        val mono = Prefs.mono(this)
        val vid = video
        var prevState = Rec.state
        var lastSoundFrames = 0L
        var auto = Prefs.auto(this)
        var autoSec = Prefs.autoSec(this)
        var enc = 0L
        var file: Output? = null
        var lastSoundBytes = 0L
        var quietFrames = 0L
        var waitFrames = 0L
        var loops = 0
        var reason = "error"

        var vidOpen = false
        fun openOut(): Boolean {
            if (vid != null) {
                if (!vidOpen) vidOpen = vid.begin()
                return vidOpen
            }
            if (file != null) return true
            file = Output.create(this) ?: return false
            enc = Mp3.open(Rec.SR, 2, kbps, mono)
            return enc != 0L
        }
        fun put(b: ShortArray, fr: Int) {
            if (vid != null) {
                if (vid.withAudio) vid.audio(b, fr * 2)
                Rec.bytes = vid.bytes
                return
            }
            val n = Mp3.encode(enc, b, fr, out)
            if (n > 0) { file!!.write(out, n); Rec.bytes = file!!.bytes }
        }

        try {
            while (true) {
                val req = Rec.stopReq
                if (req != null) { reason = req; break }
                val n = ar.read(buf, 0, buf.size)
                if (n < 0) { reason = "error"; break }
                if (n < 2) continue
                val fr = n / 2
                var pl = 0; var pr = 0
                var i = 0
                while (i + 1 < n) {
                    val a = abs(buf[i].toInt()); val b = abs(buf[i + 1].toInt())
                    if (a > pl) pl = a
                    if (b > pr) pr = b
                    i += 2
                }
                if (mono) { val m = max(pl, pr); pl = m; pr = m }
                Rec.peakL = max(Rec.peakL, level(pl))
                Rec.peakR = max(Rec.peakR, level(pr))
                val loud = max(pl, pr) > THRESH

                if (++loops % 50 == 0) { auto = Prefs.auto(this); autoSec = Prefs.autoSec(this) }
                if (vid != null) {
                    val st = Rec.state
                    if (prevState == "rec" && st == "pau") vid.pause()
                    if (prevState == "pau" && st == "rec") vid.resume()
                    prevState = st
                    if (st == "rec" || st == "pau") Rec.bytes = vid.bytes
                }

                when (Rec.state) {
                    "wait" -> {
                        if (loud || Rec.forceStart) {
                            Rec.forceStart = false
                            if (!openOut()) { reason = "nofile"; break }
                            if (vid == null) for (b in preroll) put(b, b.size / 2)
                            preroll.clear()
                            put(buf, fr)
                            Rec.frames = fr.toLong()
                            Rec.state = "rec"; prevState = "rec"
                            lastSoundBytes = file?.bytes ?: 0L; lastSoundFrames = Rec.frames; quietFrames = 0
                            Rec.msg(if (loud) "Ton erkannt, die Aufnahme läuft" else "Aufnahme läuft")
                        } else {
                            preroll.addLast(buf.copyOf(n))
                            if (preroll.size > 10) preroll.removeFirst()
                            waitFrames += fr
                            Rec.waitSec = waitFrames / Rec.SR.toDouble()
                        }
                    }
                    "rec" -> {
                        if (!openOut()) { reason = "nofile"; break }
                        put(buf, fr)
                        Rec.frames += fr
                        if (loud) { quietFrames = 0; lastSoundBytes = file?.bytes ?: 0L; lastSoundFrames = Rec.frames } else quietFrames += fr
                        Rec.quietSec = quietFrames / Rec.SR.toDouble()
                        if (auto && quietFrames >= autoSec.toLong() * Rec.SR) { reason = "auto"; break }
                    }
                    else -> { quietFrames = 0; Rec.quietSec = 0.0 }
                }
            }
        } catch (e: Exception) {
            reason = "error"
        }

        // Ende: Datei abschließen oder verwerfen
        try { ar.stop() } catch (_: Exception) {}
        try { ar.release() } catch (_: Exception) {}
        record = null
        val f = file
        val keep = reason == "stop" || reason == "auto" || reason == "projection" || reason == "error"
        var durSec = Rec.elapsed()
        if (reason == "auto") durSec = (Rec.frames - quietFrames) / Rec.SR.toDouble() + min(1.0, quietFrames / Rec.SR.toDouble())
        if (vid != null) {
            if (vidOpen && keep && durSec >= 1.0) {
                val trim = if (reason == "auto") (lastSoundFrames * 1_000_000L / Rec.SR) + 1_000_000L else null
                val ms = vid.finish(trim)
                if (ms >= 0) {
                    Rec.ver++
                    Rec.msg(when (reason) {
                        "auto" -> "Nach $autoSec s Stille gestoppt, Video gespeichert"
                        "projection" -> "Android hat die Aufnahme beendet. Das Video ist gespeichert."
                        "error" -> "Die Aufnahme wurde unterbrochen. Das Video ist gespeichert."
                        else -> "Video gespeichert in Filme › Video-Aufnahmen"
                    })
                } else Rec.msg("Das Video konnte nicht gespeichert werden.")
            } else {
                vid.discard()
                Rec.msg(when (reason) {
                    "discard" -> "Aufnahme verworfen"
                    "cancel" -> "Abgebrochen, nichts gespeichert"
                    "nofile" -> "Die Datei konnte nicht angelegt werden."
                    "error" -> "Die Aufnahme wurde unterbrochen."
                    else -> if (vidOpen) "Zu kurz, nichts gespeichert" else "Abgebrochen, nichts gespeichert"
                })
            }
            video = null
        } else if (f != null) {
            if (keep && durSec >= 1.0) {
                if (reason == "auto") {
                    f.truncate(min(f.bytes, lastSoundBytes + kbps * 125L))
                } else if (enc != 0L) {
                    val n = Mp3.flush(enc, out)
                    if (n > 0) f.write(out, n)
                }
                f.finish((durSec * 1000).toLong(), kbps)
                Rec.ver++
                Rec.msg(when (reason) {
                    "auto" -> "Nach $autoSec s Stille gestoppt und gespeichert"
                    "projection" -> "Android hat die Aufnahme beendet, z. B. durch Sperren des Bildschirms. Gespeichert."
                    "error" -> "Die Aufnahme wurde unterbrochen. Das Bisherige ist gespeichert."
                    else -> "Gespeichert in Musik › MP3-Aufnahmen"
                })
            } else {
                f.delete()
                Rec.msg(when (reason) {
                    "discard" -> "Aufnahme verworfen"
                    "cancel" -> "Abgebrochen, nichts gespeichert"
                    else -> "Zu kurz, nichts gespeichert"
                })
            }
        } else {
            Rec.msg(when (reason) {
                "nofile" -> "Die Datei konnte nicht angelegt werden."
                "error" -> "Die Aufnahme wurde unterbrochen."
                "discard" -> "Aufnahme verworfen"
                else -> "Abgebrochen, nichts gespeichert"
            })
        }
        if (enc != 0L) Mp3.close(enc)
        handler.post { shutdown() }
    }

    private fun shutdown() {
        running = false
        handler.removeCallbacks(ticker)
        projection?.let {
            try { it.unregisterCallback(projCallback) } catch (_: Exception) {}
            try { it.stop() } catch (_: Exception) {}
        }
        projection = null
        try { wake?.release() } catch (_: Exception) {}
        wake = null
        Rec.state = "idle"
        Rec.stopReq = null
        Rec.quietSec = 0.0; Rec.waitSec = 0.0
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
        updateTile(this)
    }

    private fun fail(msg: String) {
        Rec.msg(msg)
        running = false
        projection?.let { try { it.unregisterCallback(projCallback); it.stop() } catch (_: Exception) {} }
        projection = null
        Rec.state = "idle"
        Rec.stopReq = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
        updateTile(this)
    }

    fun refreshSoon() { handler.post { refresh() } }

    private fun refresh() {
        if (!running) return
        try { getSystemService(NotificationManager::class.java).notify(NID, buildNotif()) } catch (_: Exception) {}
        if (Rec.state != lastState) { lastState = Rec.state; updateTile(this) }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null) {
            val ch = NotificationChannel(CH, "Aufnahme", NotificationManager.IMPORTANCE_LOW)
            ch.description = "Zeigt an, dass gerade aufgenommen wird"
            ch.setSound(null, null)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    private fun pi(action: String): PendingIntent = PendingIntent.getService(
        this, action.hashCode(), Intent(this, RecService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun buildNotif(): Notification {
        val st = Rec.state
        val title = when (st) { "wait" -> "Wartet auf Ton"; "pau" -> "Pausiert"; else -> if (Rec.video) "Video läuft" else "Aufnahme läuft" }
        val text = if (st == "wait") "Starte jetzt dein Video" else "${hms(Rec.elapsed())} · ${Rec.label}"
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(open)
        if (st == "rec" || st == "pau") {
            b.addAction(Notification.Action.Builder(null as Icon?, if (st == "pau") "Weiter" else "Pause", pi(A_PAUSE)).build())
        }
        b.addAction(Notification.Action.Builder(null as Icon?, if (st == "wait") "Abbrechen" else "Stoppen", pi(A_STOP)).build())
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }
}
