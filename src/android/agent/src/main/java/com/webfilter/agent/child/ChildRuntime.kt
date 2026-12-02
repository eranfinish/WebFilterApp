package com.webfilter.agent.child

import android.content.Context
import android.os.Process
import android.os.UserManager
import android.util.Log
import com.webfilter.agent.admin.TAG
import com.webfilter.agent.bridge.BridgeStatus
import com.webfilter.agent.bridge.ParentBridgeClient
import com.webfilter.agent.chrome.ChromeApplier
import com.webfilter.agent.chrome.ChromePolicySources
import com.webfilter.agent.engine.AndroidIcuIdnMapper
import com.webfilter.agent.share.ApprovalNotifier
import com.webfilter.agent.model.AccountId
import com.webfilter.agent.vpn.TunnelVpnService
import com.webfilter.core.urls.UrlNormalizer
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The child user's process-wide state. It starts when the platform binds our `DeviceAdminService` in this user (which also keeps the
 * process alive while the user runs), at boot, and when the app is opened. Each start applies the stored policy to Chrome (so a
 * first pass that was lost under memory pressure, or a setting someone cleared, is repaired) and then asks user 0 for the current
 * one. While the process lives it asks again every few minutes, and re-applies Chrome's policy when a rule expires.
 */
object ChildRuntime {
    private const val PULL_EVERY_MINUTES = 5L
    private const val TIME_RULES_TICK_SECONDS = 60L
    private val RETRY_DELAYS_SECONDS = listOf(3L, 10L, 30L)

    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "wf-child").apply { isDaemon = true } }

    @Volatile
    private var instance: ChildEnforcer? = null
    private var refreshTask: ScheduledFuture<*>? = null
    private var pullTask: ScheduledFuture<*>? = null
    private var started = false

    fun ownAccountId(context: Context): String =
        AccountId.forSerial(context.getSystemService(UserManager::class.java).getSerialNumberForUser(Process.myUserHandle())).value

    fun urlNormalizer() = UrlNormalizer(AndroidIcuIdnMapper())

    @Synchronized
    fun enforcer(context: Context): ChildEnforcer = instance ?: ChildEnforcer(
        ownAccountId = ownAccountId(context),
        store = ChildPolicyStore(File(context.filesDir, "child-policy.json")),
        sink = ChromeApplier(context.applicationContext),
        source = ChromePolicySources.default(urlNormalizer()),
        idn = AndroidIcuIdnMapper(),
        onUnenforced = { Log.i(TAG, it) },
    ).also { instance = it }


    /** Idempotent; returns at once (the work runs on the child's worker thread). */
    fun start(context: Context) {
        val app = context.applicationContext
        worker.execute {
            try {
                ApprovalNotifier.allowNotifications(app)
                val e = enforcer(app)
                afterApply(app, e.start())
                synchronized(this) {
                    if (!started) {
                        started = true
                        pullTask = worker.scheduleWithFixedDelay({ pullOnce(app) }, PULL_EVERY_MINUTES, PULL_EVERY_MINUTES, TimeUnit.MINUTES)
                    }
                }
                // The first pull right now, with a couple of quick retries: user 0 may still be starting its own process.
                for (delay in listOf(0L) + RETRY_DELAYS_SECONDS) {
                    if (delay > 0) Thread.sleep(delay * 1000)
                    if (pullOnce(app)) break
                }
            } catch (t: Throwable) {
                Log.w(TAG, "child start failed", t)
            }
        }
    }

    /** What the child's bridge service calls when user 0 pushes: the platform status for the transaction. */
    fun takePolicy(context: Context, json: String): Int {
        val app = context.applicationContext
        val e = enforcer(app)
        return when (val r = e.take(json)) {
            is ChildEnforcer.Taken.Stored -> {
                worker.execute { afterApply(app, e.engine?.nextChange(Instant.now())) }
                BridgeStatus.COMMITTED
            }
            ChildEnforcer.Taken.WrongAccount -> BridgeStatus.REFUSED_CALLER
            ChildEnforcer.Taken.Unreadable -> BridgeStatus.BAD_PAYLOAD
        }
    }

    /** True when user 0 answered with a policy; false when it could not be reached or has none yet (the caller retries). */
    private fun pullOnce(context: Context): Boolean = try {
        val json = ParentBridgeClient(context).pullPolicy()
        if (json != null) takePolicy(context, json)
        json != null
    } catch (t: Throwable) {
        Log.w(TAG, "pull failed: $t")
        false
    }

    /**
     * Chrome's policy was just (re)applied: the tunnel's veto reads the same policy, so it reloads now (no restart), and the next
     * look is scheduled at the next change of the policy or, when the member has time rules, within a minute.
     */
    private fun afterApply(context: Context, next: Instant?) {
        try {
            TunnelVpnService.reloadVeto(context)
        } catch (t: Throwable) {
            Log.w(TAG, "veto reload not sent: ${t.javaClass.simpleName}")
        }
        try {
            ApprovalNotifier.check(context, enforcer(context).engine)
        } catch (t: Throwable) {
            Log.w(TAG, "approval check failed: ${t.javaClass.simpleName}")
        }
        val soon = if (enforcer(context).engine?.hasTimeRules == true) Instant.now().plusSeconds(TIME_RULES_TICK_SECONDS) else null
        scheduleRefresh(context, listOfNotNull(next, soon).minOrNull())
    }

    @Synchronized
    private fun scheduleRefresh(context: Context, at: Instant?) {
        refreshTask?.cancel(false)
        refreshTask = null
        if (at == null) return
        val delay = maxOf(1L, Duration.between(Instant.now(), at).toMillis() + 500)
        refreshTask = worker.schedule({
            try { afterApply(context, enforcer(context).refresh()) } catch (t: Throwable) { Log.w(TAG, "refresh failed", t) }
        }, delay, TimeUnit.MILLISECONDS)
    }
}
