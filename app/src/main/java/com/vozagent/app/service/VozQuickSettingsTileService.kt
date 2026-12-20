package com.vozagent.app.service

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.vozagent.app.VozAgentApplication

/**
 * Native Android Quick Settings Tile allowing the user to start/stop VozAgent
 * from any app without requiring SYSTEM_ALERT_WINDOW overlay permission.
 */
class VozQuickSettingsTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val app = application as VozAgentApplication
        val running = app.container.orchestrator.runtime.value.isServiceRunning

        if (running) {
            VozListeningService.stop(this)
        } else {
            val hasMic = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (hasMic) {
                VozListeningService.start(this)
            }
        }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val app = application as VozAgentApplication
        val running = app.container.orchestrator.runtime.value.isServiceRunning

        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "VozAgent"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) "Escuchando" else "Inactivo"
        }
        tile.updateTile()
    }
}
