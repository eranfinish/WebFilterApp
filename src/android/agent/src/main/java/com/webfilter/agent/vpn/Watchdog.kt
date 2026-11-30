package com.webfilter.agent.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Brings the tunnel back after a crash or kill (spike A0.21: the system alone does not, 216-324 ms with this mechanism).
 *
 * How it works: [TunnelWatchdogService] is a foreground service in the MAIN process, so it outlives the tunnel's process.
 * It binds [WatchTarget], a stub service in the `:vpn` process. When that process dies, `onServiceDisconnected` fires and
 * the watchdog starts [TunnelVpnService] again. While the tunnel is down lockdown keeps the child offline (fail closed).
 *
 * Who starts the watchdog: [TunnelVpnService.onCreate] (the always-on start after boot brings the tunnel up by itself, so
 * this does not depend on BOOT_COMPLETED, which A0.21 could not get to run), and the app via [start] (the integration
 * should call it from the policy pass and from its boot receiver).
 */
object Watchdog {
    /** From the main process (app start, boot receiver, policy pass). Never throws. */
    fun start(ctx: Context) {
        try {
            ctx.startForegroundService(Intent(ctx, TunnelWatchdogService::class.java))
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException from the background on API 31+: report, do not crash.
            Log.w(TAG, "watchdog start refused: ${e.javaClass.simpleName}")
        }
    }

    /** From the tunnel process: ask the main process to run the watchdog. */
    fun startFromTunnel(ctx: Context) = start(ctx)

    const val TAG = "WFWatchdog"
}

/** Lives in `:vpn`; exists only so the watchdog has something whose death it can observe. */
class WatchTarget : Service() {
    override fun onBind(intent: Intent?): IBinder = Binder()
}

class TunnelWatchdogService : Service() {
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.i(Watchdog.TAG, "tunnel process connected")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(Watchdog.TAG, "tunnel process died, restarting")
            restartTunnel()
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w(Watchdog.TAG, "binding died, rebinding")
            restartTunnel()
            unbindAndRebind()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promote()
        if (!bound) bind()
        // Idempotent. Covers the case where the system restarted THIS service (sticky) after its own process died.
        TunnelVpnService.start(this)
        return START_STICKY
    }

    override fun onDestroy() {
        if (bound) runCatching { unbindService(connection) }
        bound = false
        super.onDestroy()
    }

    private fun bind() {
        bound = bindService(Intent(this, WatchTarget::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    private fun unbindAndRebind() {
        runCatching { unbindService(connection) }
        bound = false
        bind()
    }

    private fun restartTunnel() {
        try {
            TunnelVpnService.start(this)
            getSharedPreferences("wf-watchdog", MODE_PRIVATE).edit()
                .putLong("restarts", getSharedPreferences("wf-watchdog", MODE_PRIVATE).getLong("restarts", 0) + 1).apply()
        } catch (e: Exception) {
            Log.w(Watchdog.TAG, "restart refused: ${e.javaClass.simpleName}")
        }
    }

    private fun promote() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, VpnTexts.CHANNEL_NAME, NotificationManager.IMPORTANCE_MIN))
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(VpnTexts.NOTIFICATION_TITLE)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            // A device/profile owner is an allowed use of systemExempted (Android 14 FGS types). Not verified on API 34+ here.
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    companion object {
        const val CHANNEL = "wf_protection"
        const val NOTIFICATION_ID = 4001
    }
}

/** User-visible strings of the tunnel. Hebrew (the app's UI language). Kept here to stay out of shared resource files. */
object VpnTexts {
    const val CHANNEL_NAME = "הגנה"
    const val NOTIFICATION_TITLE = "ההגנה פעילה"
}
