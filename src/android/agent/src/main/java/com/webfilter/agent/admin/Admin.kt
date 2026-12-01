package com.webfilter.agent.admin

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import com.webfilter.agent.BuildConfig
import com.webfilter.agent.model.UserEntry
import com.webfilter.agent.model.UserFacts
import com.webfilter.agent.model.UserClassifier
import com.webfilter.agent.policy.ChildName
import com.webfilter.agent.policy.DeviceRestrictions
import com.webfilter.agent.policy.MissingCapability
import com.webfilter.agent.policy.PolicyReport
import com.webfilter.agent.policy.PrivateDns
import com.webfilter.agent.policy.Role
import com.webfilter.agent.vpn.AlwaysOn
import com.webfilter.agent.vpn.Watchdog

const val TAG = "WFAgent"

/** Same id on the device owner and on every child's profile owner, so cross-user binding is allowed (spike A0.25). */
const val AFFILIATION_ID = "webfilter-family-device"

/** Device admin receiver: `dpm set-device-owner com.webfilter.agent/.admin.AgentAdminReceiver`. */
class AgentAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        PolicyApplier.applyForCurrentUser(context)
        AgentRuntime.start(context)
    }

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        PolicyApplier.applyForCurrentUser(context)
        AgentRuntime.start(context)
    }
}

/** Re-applies the policy of the current user after boot, so a missed pass or a cleared setting heals itself. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        PolicyApplier.applyForCurrentUser(context)
        AgentRuntime.start(context)
        // In a child user the tunnel's watchdog starts here too (applyChild asks for it as well; both are idempotent).
        if (dpm(context).isProfileOwnerApp(context.packageName)) Watchdog.start(context)
    }
}

fun adminComponent(ctx: Context) = ComponentName(ctx, AgentAdminReceiver::class.java)

fun dpm(ctx: Context): DevicePolicyManager = ctx.getSystemService(DevicePolicyManager::class.java)

/** Small persistent state: names of children we created (keyed by serial) and the last policy report. */
class AgentPrefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("agent", Context.MODE_PRIVATE)

    fun childName(serial: Long): String? = p.getString("child.$serial", null)
    fun saveChild(serial: Long, name: String) = p.edit().putString("child.$serial", name).apply()
    fun lastReport(): List<String> = (p.getString("report", "") ?: "").lines().filter { it.isNotBlank() }
    fun saveReport(lines: List<String>) = p.edit().putString("report", lines.joinToString("\n")).apply()
}

/** Applies the policy of whatever role this app has in the current Android user. Idempotent. */
object PolicyApplier {
    fun applyForCurrentUser(ctx: Context): PolicyReport? {
        val d = dpm(ctx)
        val report = when {
            d.isDeviceOwnerApp(ctx.packageName) -> applyDeviceOwner(ctx)
            d.isProfileOwnerApp(ctx.packageName) -> applyChild(ctx)
            else -> return null
        }
        AgentPrefs(ctx).saveReport(report.toLines())
        report.toLines().forEach { Log.i(TAG, it) }
        return report
    }

    private fun applyRestrictions(
        ctx: Context, role: Role, applied: MutableList<String>, failed: MutableMap<String, String>,
        missing: MutableList<MissingCapability>,
    ) {
        val d = dpm(ctx)
        val admin = adminComponent(ctx)
        val plan = DeviceRestrictions.plan(role, Build.VERSION.SDK_INT, BuildConfig.ENFORCE_DEBUGGING_RESTRICTION)
        missing += plan.missing
        for (key in plan.apply) {
            try {
                d.addUserRestriction(admin, key)
                applied += "restriction $key"
            } catch (e: SecurityException) {
                // Expected for a child's profile owner on primary-user-only / device-owner-only keys: the device
                // owner's global restriction covers the child. Device tests assert the effective result.
                failed["restriction $key"] = e.message ?: "SecurityException"
            }
        }
    }

    fun applyDeviceOwner(ctx: Context): PolicyReport {
        val d = dpm(ctx)
        val admin = adminComponent(ctx)
        val applied = mutableListOf<String>()
        val failed = linkedMapOf<String, String>()
        val missing = mutableListOf<MissingCapability>()

        try {
            d.setAffiliationIds(admin, setOf(AFFILIATION_ID))
            applied += "affiliation id"
        } catch (e: Exception) {
            failed["affiliation id"] = e.toString()
        }
        for ((key, value) in PrivateDns.settings()) {
            try {
                d.setGlobalSetting(admin, key, value)
                val back = Settings.Global.getString(ctx.contentResolver, key)
                if (back == value) applied += "global $key=$value" else failed["global $key"] = "read back '$back'"
            } catch (e: SecurityException) {
                failed["global $key"] = e.message ?: "SecurityException"
            }
        }
        applyRestrictions(ctx, Role.DEVICE_OWNER, applied, failed, missing)
        return PolicyReport(applied, failed, missing)
    }

    fun applyChild(ctx: Context): PolicyReport {
        val d = dpm(ctx)
        val admin = adminComponent(ctx)
        val applied = mutableListOf<String>()
        val failed = linkedMapOf<String, String>()
        val missing = mutableListOf<MissingCapability>()

        try {
            d.setAffiliationIds(admin, setOf(AFFILIATION_ID))
            applied += "affiliation id"
        } catch (e: Exception) {
            failed["affiliation id"] = e.toString()
        }
        applyRestrictions(ctx, Role.CHILD_PROFILE_OWNER, applied, failed, missing)
        for (pkg in listOf(ctx.packageName, CHROME)) {
            if (!isInstalled(ctx, pkg)) continue
            try {
                d.setUninstallBlocked(admin, pkg, true)
                applied += "uninstall blocked $pkg"
            } catch (e: Exception) {
                failed["uninstall blocked $pkg"] = e.toString()
            }
        }
        // The tunnel: always-on with lockdown (fail closed while it is down), then the watchdog that brings it back after a kill.
        when (val r = AlwaysOn.ensure(ctx)) {
            is AlwaysOn.Result.Enabled -> applied += "always-on vpn lockdown (changed=${r.changed})"
            AlwaysOn.Result.NotAnOwner -> failed["always-on vpn"] = "not an owner"
            is AlwaysOn.Result.Failed -> failed["always-on vpn"] = r.reason
        }
        Watchdog.start(ctx)
        applied += "watchdog start requested"
        return PolicyReport(applied, failed, missing)
    }

    const val CHROME = "com.android.chrome"

    private fun isInstalled(ctx: Context, pkg: String) = try {
        ctx.packageManager.getPackageInfo(pkg, 0); true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }
}

/** Reads the users of the device from the device owner's side (user 0). */
class UserDirectory(private val ctx: Context) {
    private val um = ctx.getSystemService(UserManager::class.java)
    private val prefs = AgentPrefs(ctx)

    /** Numeric user id from a handle. `UserHandle.getIdentifier` is hidden, so parse toString (as in A0.1). */
    fun idOf(h: UserHandle): Int =
        Regex("""\{(\d+)\}""").find(h.toString())?.groupValues?.get(1)?.toInt() ?: error("bad handle $h")

    fun handleFor(id: Int): UserHandle = UserHandle.getUserHandleForUid(id * 100000)

    fun list(): List<UserEntry> {
        val d = dpm(ctx)
        val admin = adminComponent(ctx)
        val affiliated = d.getBindDeviceAdminTargetUsers(admin).map { um.getSerialNumberForUser(it) }.toSet()
        val secondary = d.getSecondaryUsers(admin)
        val facts = buildList {
            add(factsFor(Process.myUserHandle(), affiliated, system = true))
            secondary.forEach { add(factsFor(it, affiliated, system = false)) }
        }
        return UserClassifier.entries(facts)
    }

    private fun factsFor(h: UserHandle, affiliated: Set<Long>, system: Boolean): UserFacts {
        val serial = um.getSerialNumberForUser(h)
        return UserFacts(
            userId = idOf(h), serial = serial, isSystemUser = system,
            isAffiliatedTarget = serial in affiliated, nameWeStored = prefs.childName(serial),
            // UserManager.isUserRunning needs INTERACT_ACROSS_USERS for another user (API 31: refused, read as "stopped"); the device
            // owner's bind-target list holds running users only, so membership in it is proof enough.
            isRunning = serial in affiliated || try { um.isUserRunning(h) } catch (e: Exception) { false },
        )
    }
}

sealed interface CreateResult {
    data class Created(val userId: Int, val serial: Long) : CreateResult
    data class Failed(val reason: String) : CreateResult
}

/** Creates a 13+ child user: our app becomes its profile owner (`createAndManageUser`), then it is started. */
class ChildUserManager(private val ctx: Context) {
    private val dir = UserDirectory(ctx)

    fun create(rawName: String): CreateResult {
        val name = when (val v = ChildName.validate(rawName)) {
            is ChildName.Result.Valid -> v.name
            else -> return CreateResult.Failed("invalid name: $v")
        }
        val d = dpm(ctx)
        val admin = adminComponent(ctx)
        return try {
            // LEAVE_ALL_SYSTEM_APPS_ENABLED keeps Chrome, GMS and Play in the child (spikes A0.1, A0.19, A0.25).
            val flags = DevicePolicyManager.SKIP_SETUP_WIZARD or DevicePolicyManager.LEAVE_ALL_SYSTEM_APPS_ENABLED
            val h = d.createAndManageUser(admin, name, admin, null, flags)
                ?: return CreateResult.Failed("createAndManageUser returned null")
            val um = ctx.getSystemService(UserManager::class.java)
            val serial = um.getSerialNumberForUser(h)
            AgentPrefs(ctx).saveChild(serial, name)
            // The child's first policy pass runs in its own process, so it has to be running.
            d.startUserInBackground(admin, h)
            CreateResult.Created(dir.idOf(h), serial)
        } catch (e: Exception) {
            CreateResult.Failed(e.toString())
        }
    }

    fun start(userId: Int): Boolean =
        dpm(ctx).startUserInBackground(adminComponent(ctx), dir.handleFor(userId)) == UserManager.USER_OPERATION_SUCCESS

    fun switchTo(userId: Int): Boolean =
        dpm(ctx).switchUser(adminComponent(ctx), dir.handleFor(userId))
}
