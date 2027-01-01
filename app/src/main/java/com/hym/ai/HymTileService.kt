package com.hym.ai

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class HymTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val svc = HymAccessibilityService.instance
        if (svc == null) {
            val i = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    401,
                    i,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(i)
            }
            return
        }
        val overlay = svc.overlaySheet ?: return
        if (overlay.isSheetShowing()) {
            overlay.closeSheet()
        } else {
            if (!overlay.isPillShowing()) overlay.showPill()
            overlay.openSheet()
        }
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val active = HymAccessibilityService.instance?.overlaySheet?.isPillShowing() == true
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }
}
