package com.aether.browser.core.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.aether.browser.MainActivity
import com.aether.browser.R
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Isolated System-Wide Local VpnService (`android:process=":tunnel"`).
 * Uses [AetherTunEngine] for full IPv4 system-wide routing (DoH + QUIC fallback + ByeDPI TLS/HTTP Split)
 * so Chrome, Discord, X, and all apps bypass ISP censorship at hardware speed with zero remote servers.
 */
class AetherVpnService : VpnService() {

    companion object {
        const val ACTION_START_TUNNEL = "com.aether.browser.START_TUNNEL"
        const val ACTION_STOP_TUNNEL = "com.aether.browser.STOP_TUNNEL"
        const val ACTION_TOGGLE_TUNNEL = "com.aether.browser.TOGGLE_TUNNEL"
        const val ACTION_RELOAD_CONFIG = "com.aether.browser.RELOAD_CONFIG"
        private const val CHANNEL_ID = "aether_local_tunnel_channel"
        private const val NOTIFICATION_ID = 4041
    }

    private var vpnInterface: ParcelFileDescriptor? = null
    private var tunEngine: AetherTunEngine? = null
    private val isRunning = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        AetherApplicationContext.appContext = applicationContext
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_TUNNEL -> {
                stopLocalTunnel()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_CONFIG -> {
                tunEngine?.strategyId = AetherTunnelState.loadStrategyId(this)
                tunEngine?.dohProviderId = AetherTunnelState.loadDohProviderId(this)
                return START_STICKY
            }
            ACTION_TOGGLE_TUNNEL -> {
                if (isRunning.get()) {
                    stopLocalTunnel()
                    return START_NOT_STICKY
                } else {
                    startForeground(NOTIFICATION_ID, createTunnelNotification())
                    establishFullSystemTunnel()
                    return START_STICKY
                }
            }
            else -> {
                startForeground(NOTIFICATION_ID, createTunnelNotification())
                establishFullSystemTunnel()
                return START_STICKY
            }
        }
    }

    private fun establishFullSystemTunnel() {
        if (vpnInterface != null) return
        val isTr = AetherTunnelState.isTurkish(this)
        try {
            val builder = Builder()
                .setSession(if (isTr) "Aether Kalkan" else "Aether Shield")
                .setMtu(1500)
                .addAddress("10.215.173.1", 24)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("10.215.173.2")

            // Safe reflection for setBlocking (API 33+) to guarantee compilation on all SDKs
            try {
                val setBlockingMethod = builder.javaClass.getMethod("setBlocking", Boolean::class.javaPrimitiveType)
                setBlockingMethod.invoke(builder, true)
            } catch (_: Throwable) {
            }

            // Exclude our own package so DoH calls & sockets opened by :tunnel/app never loop back
            try {
                builder.addDisallowedApplication(packageName)
            } catch (_: Throwable) {
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    builder.setMetered(false)
                } catch (_: Throwable) {
                }
            }

            // Route IPv6 into TUN without an IPv6 DNS server so Happy Eyeballs immediately drops to IPv4
            try {
                builder.addAddress("fd00:1:fd00:1::1", 128)
                builder.addRoute("::", 0)
            } catch (_: Throwable) {
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                try {
                    setUnderlyingNetworks(null)
                } catch (_: Throwable) {
                }
            }

            val pfd = builder.establish()
            if (pfd != null) {
                vpnInterface = pfd
                isRunning.set(true)
                val strategyId = AetherTunnelState.loadStrategyId(this)
                val dohProviderId = AetherTunnelState.loadDohProviderId(this)
                tunEngine = AetherTunEngine(this, pfd, strategyId, dohProviderId).apply { start() }
                AetherTunnelState.setTunnelRunning(this, true)
            } else {
                stopLocalTunnel()
            }
        } catch (_: Exception) {
            stopLocalTunnel()
        }
    }

    private fun stopLocalTunnel() {
        isRunning.set(false)
        AetherTunnelState.setTunnelRunning(this, false)

        try {
            tunEngine?.stop()
        } catch (_: Exception) {
        }
        tunEngine = null

        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null

        @Suppress("DEPRECATION")
        try {
            stopForeground(true)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    override fun onRevoke() {
        stopLocalTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopLocalTunnel()
        super.onDestroy()
    }

    private fun createTunnelNotification(): Notification {
        val isTr = AetherTunnelState.isTurkish(this)
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                if (isTr) "Aether Yerel Tünel Servisi" else "Aether Local Tunnel Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = if (isTr) {
                    "Arka planda sıfır-sunucu yerel DPI ve DoH korumasını canlı tutar."
                } else {
                    "Keeps zero-server on-device DPI and DoH protection active in background."
                }
                setShowBadge(false)
            }
            manager?.createNotificationChannel(channel)
        }

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, AetherVpnService::class.java).apply {
            action = ACTION_STOP_TUNNEL
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        @Suppress("DEPRECATION")
        builder.addAction(
            R.drawable.ic_qs_shield_inactive,
            if (isTr) "Kalkanı Kapat" else "Stop Shield",
            stopPendingIntent
        )

        return builder
            .setContentTitle(if (isTr) "Aether Kalkan Aktif" else "Aether Shield Active")
            .setContentText(
                if (isTr) "DoH + SNI Parçalama · Tüm uygulamalar korumada"
                else "DoH + SNI Split · All apps protected locally"
            )
            .setSmallIcon(R.drawable.ic_qs_shield_active)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .build()
    }
}

/**
 * Static application context hook for companions.
 */
object AetherApplicationContext {
    lateinit var appContext: android.content.Context
}
