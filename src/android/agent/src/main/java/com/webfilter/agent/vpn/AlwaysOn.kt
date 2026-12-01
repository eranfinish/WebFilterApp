package com.webfilter.agent.vpn

import android.content.Context
import android.os.Build
import com.webfilter.agent.admin.adminComponent
import com.webfilter.agent.admin.dpm

/**
 * Sets the tunnel as the always-on VPN with lockdown, from the profile owner of a child user (A0.2/A0.2b: lockdown is what
 * keeps the child offline while the tunnel is down, and the owner's call also grants the VPN consent without a dialog).
 *
 * Integration hook (the A3 policy pass is not edited here): in `PolicyApplier.applyChild`, after the restrictions, add
 * `AlwaysOn.ensure(ctx)` and `Watchdog.start(ctx)`.
 */
object AlwaysOn {
    sealed interface Result {
        /** Always-on with lockdown is in place ([changed] false when it already was). */
        data class Enabled(val changed: Boolean) : Result
        object NotAnOwner : Result
        data class Failed(val reason: String) : Result
    }

    fun ensure(ctx: Context): Result {
        val d = dpm(ctx)
        if (!d.isProfileOwnerApp(ctx.packageName) && !d.isDeviceOwnerApp(ctx.packageName)) return Result.NotAnOwner
        val admin = adminComponent(ctx)
        return try {
            val already = d.getAlwaysOnVpnPackage(admin) == ctx.packageName &&
                (Build.VERSION.SDK_INT < 29 || d.isAlwaysOnVpnLockdownEnabled(admin))
            if (already) Result.Enabled(false)
            else {
                d.setAlwaysOnVpnPackage(admin, ctx.packageName, true)
                Result.Enabled(true)
            }
        } catch (e: Exception) {
            Result.Failed(e.javaClass.simpleName)
        }
    }

    /** Turns it off (tests and support only). */
    fun clear(ctx: Context) {
        runCatching { dpm(ctx).setAlwaysOnVpnPackage(adminComponent(ctx), null, false) }
    }
}
