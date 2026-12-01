package com.webfilter.agent.admin

import android.app.admin.DeviceAdminService
import android.content.Context
import com.webfilter.agent.child.ChildRuntime
import com.webfilter.agent.sync.SyncHost
import com.webfilter.agent.vpn.Watchdog

/** Starts what the app does in the current user, by the role it has there. Idempotent; never blocks the caller. */
object AgentRuntime {
    fun start(context: Context) {
        val app = context.applicationContext
        val d = dpm(app)
        when {
            d.isDeviceOwnerApp(app.packageName) -> SyncHost.get(app).ensureStarted()
            d.isProfileOwnerApp(app.packageName) -> {
                ChildRuntime.start(app)
                // Every start of the child's process (boot, the platform binding our admin service, the app opened) also makes sure
                // the tunnel and its watchdog run; both are idempotent. Without this a force-stopped package stays offline-locked.
                Watchdog.start(app)
            }
        }
    }
}

/**
 * The platform binds this service for every device owner and profile owner and keeps it (and so the process) alive, restarting
 * it after a crash. Its creation is the always-on start point: in user 0 the hub sync, in a child the policy enforcement.
 */
class AgentAdminService : DeviceAdminService() {
    override fun onCreate() {
        super.onCreate()
        AgentRuntime.start(this)
    }
}
