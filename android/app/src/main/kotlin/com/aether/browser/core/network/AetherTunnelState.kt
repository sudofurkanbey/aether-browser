package com.aether.browser.core.network

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.TileService
import java.io.File

/**
 * Cross-process Tunnel State & Config Coordinator.
 * Bridges `:tunnel` background process with main UI process, Home Screen Widgets,
 * and Android Quick Settings Tile.
 */
object AetherTunnelState {
    const val ACTION_TUNNEL_STATE_CHANGED = "com.aether.browser.TUNNEL_STATE_CHANGED"
    const val EXTRA_IS_RUNNING = "is_running"
    private const val FLAG_FILE_NAME = "aether_tunnel_active.flag"
    private const val CONFIG_FILE_NAME = "aether_tunnel_config.txt"

    fun isTunnelRunning(context: Context): Boolean {
        return try {
            val file = File(context.filesDir, FLAG_FILE_NAME)
            file.exists()
        } catch (_: Exception) {
            false
        }
    }

    fun setTunnelRunning(context: Context, isRunning: Boolean) {
        try {
            val file = File(context.filesDir, FLAG_FILE_NAME)
            if (isRunning) {
                file.createNewFile()
            } else {
                file.delete()
            }
        } catch (_: Exception) {
        }

        // 1. Broadcast state change across processes
        try {
            val intent = Intent(ACTION_TUNNEL_STATE_CHANGED).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_IS_RUNNING, isRunning)
            }
            context.sendBroadcast(intent)
        } catch (_: Exception) {
        }

        // 2. Request Quick Settings Tile update
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                TileService.requestListeningState(
                    context,
                    ComponentName(context, AetherVpnTileService::class.java)
                )
            } catch (_: Exception) {
            }
        }

        // 3. Request Home Screen Widgets update
        try {
            AetherVpnWidgetProvider.updateAllWidgets(context)
        } catch (_: Exception) {
        }
    }

    fun saveConfig(
        context: Context,
        strategyId: String,
        dohProviderId: String,
        language: String? = null
    ) {
        try {
            val file = File(context.filesDir, CONFIG_FILE_NAME)
            val resolvedLang = (language ?: loadLanguage(context))
                .let { if (it == "tr") "tr" else "en" }
            file.writeText("${strategyId.trim()}\n${dohProviderId.trim()}\n$resolvedLang")
        } catch (_: Exception) {
        }
    }

    fun saveLanguage(context: Context, language: String) {
        val normalized = if (language == "tr") "tr" else "en"
        saveConfig(context, loadStrategyId(context), loadDohProviderId(context), normalized)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                TileService.requestListeningState(
                    context,
                    ComponentName(context, AetherVpnTileService::class.java)
                )
            } catch (_: Exception) {
            }
        }
        try {
            AetherVpnWidgetProvider.updateAllWidgets(context)
        } catch (_: Exception) {
        }
    }

    fun loadLanguage(context: Context): String {
        return try {
            val file = File(context.filesDir, CONFIG_FILE_NAME)
            if (!file.exists()) return "en"
            val lines = file.readLines()
            val raw = lines.getOrNull(2)?.trim()
            if (raw == "tr") "tr" else "en"
        } catch (_: Exception) {
            "en"
        }
    }

    fun isTurkish(context: Context?): Boolean {
        if (context == null) return false
        return loadLanguage(context) == "tr"
    }

    fun loadStrategyId(context: Context): String {
        return try {
            val file = File(context.filesDir, CONFIG_FILE_NAME)
            if (!file.exists()) return "adaptive_sni"
            val lines = file.readLines()
            lines.getOrNull(0)?.trim()?.ifEmpty { "adaptive_sni" } ?: "adaptive_sni"
        } catch (_: Exception) {
            "adaptive_sni"
        }
    }

    fun loadDohProviderId(context: Context): String {
        return try {
            val file = File(context.filesDir, CONFIG_FILE_NAME)
            if (!file.exists()) return "cloudflare"
            val lines = file.readLines()
            lines.getOrNull(1)?.trim()?.ifEmpty { "cloudflare" } ?: "cloudflare"
        } catch (_: Exception) {
            "cloudflare"
        }
    }
}
