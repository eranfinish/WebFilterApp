package com.webfilter.spike.a026

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import com.webfilter.spike.a026.dns.TunnelConfig
import com.webfilter.spike.a026.vpn.TunVpnService
import java.io.File

/**
 * Test driver. Runs in the main process of whichever user the broadcast is sent to (`--user 0` or `--user 10`):
 *   adb -s emulator-5580 shell am broadcast --user 10 -n com.webfilter.spike.a026/.CmdReceiver --es op <op> ...
 * Device Owner ops (user 0): dns_mode, restrict_private_dns, create_child. Profile Owner ops (user 10): lockdown_on,
 * lockdown_off, cfg, start, stop_self, stats. Both: status.
 * Results go to logcat (tag A026) and to the broadcast result.
 */
class CmdReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val op = intent.getStringExtra("op") ?: "status"
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = AdminReceiver.component(context)
        val pkg = context.packageName
        val result = try {
            when (op) {
                "status" -> {
                    val alwaysOn = dpm.getAlwaysOnVpnPackage(admin)
                    val lockdown = dpm.isAlwaysOnVpnLockdownEnabled(admin)
                    val mode = try { modeName(dpm.getGlobalPrivateDnsMode(admin)) } catch (e: SecurityException) { "n/a(${e.javaClass.simpleName})" }
                    "user=${android.os.Process.myUserHandle()} owner=${dpm.isDeviceOwnerApp(pkg)} profileOwner=${dpm.isProfileOwnerApp(pkg)} " +
                        "alwaysOnPkg=$alwaysOn lockdown=$lockdown privateDnsMode=$mode pid=${android.os.Process.myPid()}"
                }
                "lockdown_on" -> {
                    dpm.setAlwaysOnVpnPackage(admin, pkg, true)
                    "set always-on pkg=$pkg lockdown=true; readback pkg=${dpm.getAlwaysOnVpnPackage(admin)} lockdown=${dpm.isAlwaysOnVpnLockdownEnabled(admin)}"
                }
                "lockdown_off" -> {
                    dpm.setAlwaysOnVpnPackage(admin, null, false)
                    "always-on cleared; readback pkg=${dpm.getAlwaysOnVpnPackage(admin)}"
                }
                "start" -> {
                    context.startService(Intent(context, TunVpnService::class.java))
                    "startService requested wall=${System.currentTimeMillis()}"
                }
                "stop_self" -> {
                    context.sendBroadcast(Intent(TunVpnService.ACTION_STOP_SELF).setPackage(pkg))
                    "STOP_SELF broadcast sent"
                }
                "stats" -> {
                    context.sendBroadcast(Intent(TunVpnService.ACTION_STATS).setPackage(pkg))
                    "STATS broadcast sent"
                }
                "cfg" -> {
                    // Written to this user's files dir; the tunnel reads it at every start (see TunnelConfig).
                    val cfg = TunnelConfig(
                        dot853 = com.webfilter.spike.a026.dns.DotMode.parse(intent.getStringExtra("dot853")),
                        addDns = intent.getBooleanExtra("addDns", true),
                    )
                    File(context.filesDir, TunnelConfig.FILE).writeText(cfg.toText())
                    "cfg written ${cfg.toText().replace('\n', ' ')}"
                }
                "dns_mode" -> {
                    // Device Owner only (user 0). The global setting is what the A0.22/A0.24 method uses.
                    val mode = intent.getStringExtra("mode") ?: "off"
                    val r1 = setGlobal(dpm, admin, "private_dns_mode", mode)
                    val r2 = if (mode == "hostname") setGlobal(dpm, admin, "private_dns_specifier", HOST) else "specifier not set"
                    "dns_mode=$mode $r1; $r2; readback mode=${modeName(dpm.getGlobalPrivateDnsMode(admin))} host=${dpm.getGlobalPrivateDnsHost(admin)}"
                }
                "restrict_private_dns" -> {
                    dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS)
                    "added DISALLOW_CONFIG_PRIVATE_DNS; readback=${dpm.getUserRestrictions(admin).getBoolean(UserManager.DISALLOW_CONFIG_PRIVATE_DNS)}"
                }
                "create_child" -> {
                    // Device Owner creates a managed user whose Profile Owner is this DPC.
                    val h = dpm.createAndManageUser(admin, "A026 child", admin, null, DevicePolicyManager.SKIP_SETUP_WIZARD)
                    "createAndManageUser -> ${h ?: "null"}"
                }
                else -> "unknown op $op"
            }
        } catch (e: Exception) {
            "EXC ${e.javaClass.name}: ${e.message}"
        }
        Log.i(TAG, "op=$op user=${android.os.Process.myUserHandle()} -> $result")
        resultData = result
    }

    private fun setGlobal(dpm: DevicePolicyManager, admin: android.content.ComponentName, key: String, value: String): String =
        try {
            dpm.setGlobalSetting(admin, key, value)
            "setGlobalSetting($key=$value) OK"
        } catch (t: Throwable) {
            "setGlobalSetting($key=$value) THREW ${t.javaClass.name}: ${t.message}"
        }

    private fun modeName(m: Int): String = when (m) {
        DevicePolicyManager.PRIVATE_DNS_MODE_OFF -> "OFF"
        DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC -> "OPPORTUNISTIC"
        DevicePolicyManager.PRIVATE_DNS_MODE_PROVIDER_HOSTNAME -> "PROVIDER_HOSTNAME"
        else -> "UNKNOWN($m)"
    }

    companion object {
        const val TAG = "A026"
        /** Family DNS over TLS (Cloudflare Families), the same resolver as A0.22/A0.24. */
        const val HOST = "family.cloudflare-dns.com"
    }
}
