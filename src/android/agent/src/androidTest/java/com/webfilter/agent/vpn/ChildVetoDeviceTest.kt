package com.webfilter.agent.vpn

import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.webfilter.agent.child.ChildPolicy
import com.webfilter.agent.child.ChildRuntime
import com.webfilter.agent.admin.dpm
import com.webfilter.core.dto.AccountDto
import com.webfilter.core.dto.DeviceDto
import com.webfilter.core.dto.FamilyBundle
import com.webfilter.core.dto.MemberDto
import com.webfilter.core.dto.RuleDto
import com.webfilter.core.dto.RuntimeDto
import com.webfilter.core.dto.SnapshotDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * The REAL veto, in the `:vpn` process: the child's stored policy (`child-policy.json`) read by [com.webfilter.agent.child.ChildHostVeto],
 * reloaded by `TunnelVpnService.reloadVeto` without restarting the tunnel. Run in the child user:
 * `am instrument --user <child> -w -e class com.webfilter.agent.vpn.ChildVetoDeviceTest ...`
 * It replaces the child's stored policy with its own and leaves the file deleted: run it before the pairing run.
 */
class ChildVetoDeviceTest {
    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = File(ctx.filesDir, "child-policy.json")

    private fun policy(rules: List<RuleDto>, runtime: Map<String, RuntimeDto> = emptyMap(), version: Int = 1): String {
        val own = ChildRuntime.ownAccountId(ctx)
        val bundle = FamilyBundle(
            version = version, timeZone = "Asia/Jerusalem",
            members = listOf(MemberDto("kid", "kid", "child", null, "blocklist", "off")),
            devices = listOf(DeviceDto("dev", "android", "agent", listOf(AccountDto(own, "child", "kid", false)))),
            rules = rules,
        )
        return ChildPolicy(own, "dev", "kid", SnapshotDto(version, bundle, runtime, emptyList(), null)).toJson()
    }

    private fun rule(host: String) = RuleDto("r-$host", "kid", host, "domain", "block", false, null)

    private fun stats() = TunnelStats.read(ctx)
    private fun waitUntil(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (try { cond() } catch (e: Exception) { false }) return true; Thread.sleep(250) }
        return cond()
    }

    private fun reload() {
        val n = stats()["veto_reloads"] ?: 0
        TunnelVpnService.reloadVeto(ctx)
        assertTrue("reload counted", waitUntil(5000) { (stats()["veto_reloads"] ?: 0) > n })
    }

    private fun status(host: String): Int {
        val c = URL("https://$host/").openConnection() as HttpsURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 15_000; c.instanceFollowRedirects = false
        try { return c.responseCode } finally { c.disconnect() }
    }

    /** True when the connection was reset. A DNS failure is not a reset: it fails the test instead of passing it. */
    private fun blocked(host: String) = try { status(host); false } catch (e: java.net.UnknownHostException) { throw AssertionError("DNS failed for $host", e) } catch (e: IOException) { true }

    @Before fun realVetoIsInstalled() {
        assumeTrue(dpm(ctx).isProfileOwnerApp(ctx.packageName))
        File(ctx.filesDir, DebugFileVeto.FILE_NAME).delete()
        AlwaysOn.ensure(ctx)
        Watchdog.start(ctx)
        // a tunnel started now builds its veto from the real factory (the debug list is gone)
        ctx.startService(Intent(ctx, TunnelVpnService::class.java).setAction(TunnelVpnService.ACTION_STOP))
        assertTrue(waitUntil(10_000) { !TunnelStats.isUp(stats()) })
        file.delete()
        TunnelVpnService.start(ctx)
        assertTrue("tunnel up", waitUntil(30_000) { TunnelStats.isUp(stats()) })
        Thread.sleep(500)
        // the system resolver (strict Private DNS, DoT through the tunnel) needs a moment to validate on the new network
        assertTrue("system DNS works through the new tunnel", waitUntil(60_000) { java.net.InetAddress.getAllByName("example.org").isNotEmpty() && java.net.InetAddress.getAllByName("en.wikipedia.org").isNotEmpty() })
    }

    @Test fun theStoredPolicyDecidesAndAReloadChangesItWithoutRestartingTheTunnel() {
        // no policy: fail closed
        reload()
        assertTrue("no policy: every name is reset", blocked("example.org"))
        val pid = stats()["pid"]

        file.writeText(policy(listOf(rule("wikipedia.org"))))
        reload()
        assertTrue(blocked("en.wikipedia.org"))
        assertTrue(status("example.org") in 200..399)

        // a rule that now also covers the other site, as a new policy would
        file.writeText(policy(listOf(rule("wikipedia.org"), rule("example.org")), version = 2))
        reload()
        assertTrue(blocked("example.org"))

        // pause: every name opens; ends with the policy
        file.writeText(policy(listOf(rule("example.org")), mapOf("kid" to RuntimeDto(pausedUntil = java.time.Instant.now().plusSeconds(120).toString())), version = 3))
        reload()
        assertTrue("paused: allowed", status("example.org") in 200..399)

        // a known DNS provider is vetoed by name (the family DNS is not asked)
        file.writeText(policy(emptyList(), version = 4))
        reload()
        assertTrue(blocked("dns.google"))
        assertEquals("the tunnel was never restarted", pid, stats()["pid"])
    }

    @Test fun theChildPolicyFileIsCleanedUp() {
        file.delete()
        reload()
    }
}
