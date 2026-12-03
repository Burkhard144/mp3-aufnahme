package de.burkhard.mp3aufnahme

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings

/**
 * Unsichtbare Zwischenseite: holt nacheinander die Erlaubnisse von Android
 * (Audio aufnehmen, Benachrichtigungen, Hintergrund) und die Aufnahme-Freigabe
 * und startet dann den Aufnahme-Dienst. Wird von der App und von der Kachel benutzt.
 */
class StartActivity : Activity() {
    private var stage = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (RecService.running) { finish(); return }
        stage = savedInstanceState?.getInt("stage", 0) ?: 0
        Player.release()
        if (savedInstanceState == null) next()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("stage", stage)
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun next() {
        val prefs = Prefs.p(this)
        // 1. Erlaubnisse (Audio aufnehmen ist Pflicht für den Innenton, Benachrichtigung für Pause/Stopp)
        if (stage < 1) {
            stage = 1
            val need = ArrayList<String>()
            if (!granted(Manifest.permission.RECORD_AUDIO)) need.add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS) && !prefs.getBoolean("benachrichtigungGefragt", false)) {
                need.add(Manifest.permission.POST_NOTIFICATIONS)
                prefs.edit().putBoolean("benachrichtigungGefragt", true).apply()
            }
            if (need.isNotEmpty()) { requestPermissions(need.toTypedArray(), 1); return }
        }
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            Rec.msg("Ohne „Audio aufnehmen“ lässt Android keinen Mitschnitt des Handy-Tons zu. Du kannst es in den App-Einstellungen erlauben.")
            finish(); return
        }
        // 2. Im Hintergrund weiterlaufen lassen (einmalig fragen)
        if (stage < 2) {
            stage = 2
            val pm = getSystemService(PowerManager::class.java)
            if (!pm.isIgnoringBatteryOptimizations(packageName) && !prefs.getBoolean("akkuGefragt", false)) {
                prefs.edit().putBoolean("akkuGefragt", true).apply()
                try {
                    @Suppress("BatteryLife")
                    val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                    startActivityForResult(i, 2)
                    return
                } catch (_: Exception) {}
            }
        }
        // 3. Aufnahme-Freigabe
        stage = 3
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // Bei Video darf man „Einzelne App“ wählen, bei reinem Ton wird gleich alles freigegeben
        val i = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(
                if (Prefs.mode(this) == "audio") MediaProjectionConfig.createConfigForDefaultDisplay()
                else MediaProjectionConfig.createConfigForUserChoice())
            else mpm.createScreenCaptureIntent()
        try {
            startActivityForResult(i, 3)
        } catch (e: Exception) {
            Rec.msg("Die Aufnahme-Freigabe von Android ließ sich nicht öffnen.")
            finish()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        next()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 2) { next(); return }
        if (requestCode == 3) {
            if (resultCode == RESULT_OK && data != null) {
                val s = Intent(this, RecService::class.java)
                    .setAction(RecService.A_START)
                    .putExtra("code", resultCode)
                    .putExtra("data", data)
                try { startForegroundService(s) } catch (e: Exception) { Rec.msg("Die Aufnahme konnte nicht gestartet werden.") }
            } else {
                Rec.msg("Abgebrochen, nichts gespeichert")
            }
            finish()
        }
    }
}
