package de.burkhard.mp3aufnahme

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Kachel im Kontrollzentrum: antippen startet, erneut antippen stoppt und speichert. */
class RecTile : TileService() {
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onTileAdded() { Prefs.setTileAdded(this, true); refresh() }
    override fun onTileRemoved() { Prefs.setTileAdded(this, false) }

    override fun onStartListening() {
        refresh()
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 1000)
    }

    override fun onStopListening() { handler.removeCallbacks(tick) }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        when (Rec.state) {
            "idle" -> {
                val i = Intent(this, StartActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    if (Build.VERSION.SDK_INT >= 34) {
                        startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                    } else {
                        @Suppress("DEPRECATION")
                        startActivityAndCollapse(i)
                    }
                } catch (_: Exception) {}
            }
            "wait" -> RecService.control(this, "cancel")
            else -> RecService.control(this, "stop")
        }
        refresh()
    }

    private fun refresh() {
        val t = qsTile ?: return
        val st = Rec.state
        t.state = if (st == "idle") Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        t.label = getString(R.string.tile_label)
        t.subtitle = when (st) {
            "idle" -> "Aus"
            "wait" -> "Wartet auf Ton"
            "pau" -> "Pause " + hms(Rec.elapsed())
            else -> hms(Rec.elapsed())
        }
        try { t.updateTile() } catch (_: Exception) {}
    }
}
