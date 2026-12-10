package com.aether.browser.core.network

import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import com.aether.browser.MainActivity
import com.aether.browser.R

/**
 * Android Quick Settings Tile for One-Tap VPN / DNS Toggle ("Aether Kalkan").
 * Provides Cloudflare 1.1.1.1 / AdGuard style system-wide DoH + DPI protection
 * directly from Android's notification shade.
 */
@RequiresApi(Build.VERSION_CODES.N)
class AetherVpnTileService : TileService() {

    override fun onCreate() {
        super.onCreate()
        AetherApplicationContext.appContext = applicationContext
    }

    override fun onTileAdded() {
        super.onTileAdded()
        updateTileState()
    }

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { performTileToggle() }
            return
        }
        performTileToggle()
    }

    private fun performTileToggle() {
        val isRunning = AetherTunnelState.isTunnelRunning(this)

        if (!isRunning) {
            val prepareIntent = VpnService.prepare(this)
            if (prepareIntent != null) {
                // Must show system VPN dialog in an Activity
                val appIntent = Intent(this, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_REQUEST_VPN
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }

                @Suppress("DEPRECATION")
                startActivityAndCollapse(appIntent)
                return
            }
        }

        val targetAction = if (isRunning) {
            AetherVpnService.ACTION_STOP_TUNNEL
        } else {
            AetherVpnService.ACTION_START_TUNNEL
        }

        val intent = Intent(this, AetherVpnService::class.java).apply {
            action = targetAction
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (isRunning) {
                    startService(intent)
                } else {
                    startForegroundService(intent)
                }
            } else {
                startService(intent)
            }
        } catch (_: Exception) {
            // Fallback via widget toggle intent
            try {
                val widgetIntent = Intent(this, AetherVpnWidgetProvider::class.java).apply {
                    action = AetherVpnWidgetProvider.ACTION_WIDGET_TOGGLE
                    putExtra(
                        AetherVpnWidgetProvider.EXTRA_WIDGET_TOKEN,
                        AetherVpnWidgetProvider.getOrCreateWidgetToken(this@AetherVpnTileService)
                    )
                }
                sendBroadcast(widgetIntent)
            } catch (_: Exception) {
            }
        }

        // Optimistically update tile state for instantaneous visual feedback
        updateTileState(!isRunning)
    }

    private fun updateTileState(overrideRunning: Boolean? = null) {
        val tile = qsTile ?: return
        val isRunning = overrideRunning ?: AetherTunnelState.isTunnelRunning(this)
        val isTr = AetherTunnelState.isTurkish(this)

        tile.state = if (isRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (isTr) "Aether Kalkan" else "Aether Shield"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (isRunning) {
                if (isTr) "DoH & DPI Aktif • 0 Sunucu" else "DoH & DPI Active • 0 Servers"
            } else {
                if (isTr) "Kapalı • Dokunarak Aç" else "Off • Tap to Enable"
            }
        }
        try {
            tile.icon = Icon.createWithResource(
                this,
                if (isRunning) R.drawable.ic_qs_shield_active else R.drawable.ic_qs_shield_inactive
            )
        } catch (_: Exception) {
        }
        tile.updateTile()
    }
}
