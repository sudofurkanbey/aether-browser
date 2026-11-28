package com.aether.browser.core.network

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.widget.RemoteViews
import com.aether.browser.MainActivity
import com.aether.browser.R

/**
 * Android Home Screen Widget for One-Tap System-Wide VPN / DPI Toggle.
 * Uses the Obsidian & Warm Bone + Sage palette.
 */
class AetherVpnWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_WIDGET_TOGGLE = "com.aether.browser.WIDGET_TOGGLE_VPN"

        fun updateAllWidgets(context: Context) {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            val componentName = ComponentName(context, AetherVpnWidgetProvider::class.java)
            val appWidgetIds = appWidgetManager.getAppWidgetIds(componentName)
            for (appWidgetId in appWidgetIds) {
                updateAppWidget(context, appWidgetManager, appWidgetId)
            }
        }

        private fun updateAppWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val isRunning = AetherTunnelState.isTunnelRunning(context)
            val isTr = AetherTunnelState.isTurkish(context)
            val views = RemoteViews(context.packageName, R.layout.widget_aether_vpn)

            if (isRunning) {
                views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_active)
                views.setInt(R.id.widget_icon_container, "setBackgroundResource", R.drawable.widget_icon_badge_active)
                views.setImageViewResource(R.id.widget_icon, R.drawable.ic_qs_shield_active)
                views.setImageViewResource(R.id.widget_dot, R.drawable.widget_dot_active)

                views.setTextViewText(R.id.widget_title, if (isTr) "Aether Kalkan" else "Aether Shield")
                views.setTextColor(R.id.widget_title, Color.parseColor("#F3F2EE"))
                views.setTextViewText(
                    R.id.widget_subtitle,
                    if (isTr) "Tüm cihazda aktif · DoH + SNI" else "Device-wide active · DoH + SNI"
                )
                views.setTextColor(R.id.widget_subtitle, Color.parseColor("#3DA66E"))

                views.setInt(R.id.widget_button, "setBackgroundResource", R.drawable.widget_btn_active)
                views.setTextViewText(R.id.widget_button, if (isTr) "AÇIK" else "ON")
                views.setTextColor(R.id.widget_button, Color.parseColor("#3DA66E"))
            } else {
                views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_inactive)
                views.setInt(R.id.widget_icon_container, "setBackgroundResource", R.drawable.widget_icon_badge_inactive)
                views.setImageViewResource(R.id.widget_icon, R.drawable.ic_qs_shield_inactive)
                views.setImageViewResource(R.id.widget_dot, R.drawable.widget_dot_inactive)

                views.setTextViewText(R.id.widget_title, if (isTr) "Aether Kalkan" else "Aether Shield")
                views.setTextColor(R.id.widget_title, Color.parseColor("#F3F2EE"))
                views.setTextViewText(
                    R.id.widget_subtitle,
                    if (isTr) "Dokunarak başlat" else "Tap to enable"
                )
                views.setTextColor(R.id.widget_subtitle, Color.parseColor("#8E8D88"))

                views.setInt(R.id.widget_button, "setBackgroundResource", R.drawable.widget_btn_inactive)
                views.setTextViewText(R.id.widget_button, if (isTr) "KAPALI" else "OFF")
                views.setTextColor(R.id.widget_button, Color.parseColor("#8E8D88"))
            }

            val toggleIntent = Intent(context, AetherVpnWidgetProvider::class.java).apply {
                action = ACTION_WIDGET_TOGGLE
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                0,
                toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pendingIntent)
            views.setOnClickPendingIntent(R.id.widget_button, pendingIntent)

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        AetherApplicationContext.appContext = context.applicationContext
        for (appWidgetId in appWidgetIds) {
            updateAppWidget(context, appWidgetManager, appWidgetId)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        AetherApplicationContext.appContext = context.applicationContext
        super.onReceive(context, intent)

        if (intent.action == ACTION_WIDGET_TOGGLE) {
            val isRunning = AetherTunnelState.isTunnelRunning(context)

            if (!isRunning) {
                val prepareIntent = VpnService.prepare(context)
                if (prepareIntent != null) {
                    val appIntent = Intent(context, MainActivity::class.java).apply {
                        action = MainActivity.ACTION_REQUEST_VPN
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    context.startActivity(appIntent)
                    return
                }
            }

            val targetAction = if (isRunning) {
                AetherVpnService.ACTION_STOP_TUNNEL
            } else {
                AetherVpnService.ACTION_START_TUNNEL
            }

            val serviceIntent = Intent(context, AetherVpnService::class.java).apply {
                action = targetAction
            }

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    if (isRunning) {
                        context.startService(serviceIntent)
                    } else {
                        context.startForegroundService(serviceIntent)
                    }
                } else {
                    context.startService(serviceIntent)
                }
            } catch (_: Exception) {
            }

            updateAllWidgets(context)
        } else if (intent.action == AetherTunnelState.ACTION_TUNNEL_STATE_CHANGED) {
            updateAllWidgets(context)
        }
    }
}
