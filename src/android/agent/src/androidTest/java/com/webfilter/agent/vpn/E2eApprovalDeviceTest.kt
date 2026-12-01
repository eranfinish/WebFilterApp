package com.webfilter.agent.vpn

import android.content.Context
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.webfilter.agent.admin.adminComponent
import com.webfilter.agent.admin.dpm
import com.webfilter.agent.bridge.ParentBridgeClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Driven by scripts/e2e-approval.sh against the REAL hub (RealHub.cs), inside the child user. `-e phase <name>`:
 *  - `prepare`: the real veto in the tunnel (no debug list), tunnel up, Chrome policy and the veto both hold the site back;
 *  - `share`: the child asks its parents for the site (the request goes through user 0's hub session);
 *  - `wait`: polls until the child's Chrome policy lists the site as allowed and a TLS connection to it is no longer reset,
 *    and logs the device clock (ms) of each ("WFE2E ...").
 * Chrome itself is not used: its first-run terms screen has to be accepted by hand (never by this test).
 */
class E2eApprovalDeviceTest {
    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val site = args.getString("site") ?: "www.tiktok.com"

    private fun stats() = TunnelStats.read(ctx)
    private fun tlsOpens(): Boolean = try {
        val s = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket() as SSLSocket
        try {
            s.soTimeout = 4000
            s.connect(InetSocketAddress(java.net.InetAddress.getByName(site), 443), 4000)
            val p = s.sslParameters
            p.serverNames = listOf(SNIHostName(site))
            s.sslParameters = p
            s.startHandshake()
            true
        } finally { runCatching { s.close() } }
    } catch (e: java.net.UnknownHostException) {
        throw AssertionError("DNS failed for $site", e)
    } catch (e: IOException) { false }

    private fun chromeAllows(): Boolean {
        val r = dpm(ctx).getApplicationRestrictions(adminComponent(ctx), "com.android.chrome")
        val host = site.removePrefix("www.")
        return r.getStringArray("URLAllowlist")?.any { it == host || it.endsWith(".$host") } == true
    }

    private fun chromeBlocks(): Boolean {
        val r = dpm(ctx).getApplicationRestrictions(adminComponent(ctx), "com.android.chrome")
        val host = site.removePrefix("www.")
        return r.getStringArray("URLBlocklist")?.any { it == host || it.endsWith(".$host") } == true
    }

    @Test fun phase() {
        assumeTrue(dpm(ctx).isProfileOwnerApp(ctx.packageName))
        when (args.getString("phase")) {
            "prepare" -> {
                // A tunnel restart makes the system re-validate Private DNS (up to a minute of DNS failures): restart only to leave
                // the debug list or when the tunnel is down.
                val restart = File(ctx.filesDir, DebugFileVeto.FILE_NAME).delete() || !TunnelStats.isUp(stats())
                AlwaysOn.ensure(ctx)
                Watchdog.start(ctx)
                if (restart) {
                    ctx.startService(android.content.Intent(ctx, TunnelVpnService::class.java).setAction(TunnelVpnService.ACTION_STOP))
                    waitUntil(10_000) { !TunnelStats.isUp(stats()) }
                    TunnelVpnService.start(ctx)
                }
                assertTrue("tunnel up", waitUntil(30_000) { TunnelStats.isUp(stats()) })
                assertTrue("system DNS ready", waitUntil(120_000) { java.net.InetAddress.getAllByName(site).isNotEmpty() })
                assertTrue("Chrome policy blocks $site (policy from the hub): ${dpm(ctx).getApplicationRestrictions(adminComponent(ctx), "com.android.chrome").getStringArray("URLBlocklist")?.toList()}", waitUntil(30_000) { chromeBlocks() })
                assertEquals("the tunnel resets $site", false, tlsOpens())
                Log.i("WFE2E", "prepared: chromeBlocks=${chromeBlocks()} tlsOpens=false")
            }
            "resolve" -> for (n in listOf("www.tiktok.com", "www.instagram.com", "www.facebook.com", "www.roblox.com", "en.wikipedia.org", "example.org")) {
                val r = try { java.net.InetAddress.getAllByName(n).joinToString { it.hostAddress ?: "?" } } catch (e: Exception) { "FAIL " + e.javaClass.simpleName }
                Log.i("WFE2E", "resolve $n -> $r")
            }
            "share" -> {
                val outcome = ParentBridgeClient(ctx).createRequest("https://$site/")
                Log.i("WFE2E", "share outcome=$outcome")
                assertTrue("the request reached the hub: $outcome", outcome.name == "Sent" || outcome.name == "Merged")
            }
            "wait" -> {
                var chromeAt = 0L
                var tlsAt = 0L
                val allowedBefore = stats()["allowed"] ?: 0
                // The instrumentation start restarts the tunnel: wait for DNS and for the site to be held back, then tell the script.
                // This process is our uid, which lockdown exempts: with the tunnel down its sockets go out directly, so the tunnel
                // must be up (and counting) before any probe means anything. Starting the instrumentation force-stops the package.
                Watchdog.start(ctx)
                TunnelVpnService.start(ctx)
                assertTrue("tunnel up", waitUntil(90_000) { TunnelStats.isUp(stats()) })
                assertTrue("DNS ready", waitUntil(180_000) { java.net.InetAddress.getAllByName(site).isNotEmpty() })
                val vetoed = stats()["blocked_veto"] ?: 0
                assertTrue("held back by the tunnel's veto before the approval",
                    waitUntil(60_000) { !tlsOpens() && (stats()["blocked_veto"] ?: 0) > vetoed })
                Log.i("WFE2E", "wait_ready_ms=${System.currentTimeMillis()}")
                val end = System.currentTimeMillis() + 120_000
                while (System.currentTimeMillis() < end && (chromeAt == 0L || tlsAt == 0L)) {
                    if (chromeAt == 0L && chromeAllows()) { chromeAt = System.currentTimeMillis(); Log.i("WFE2E", "chrome_policy_allows_ms=$chromeAt") }
                    // counted as open only when the tunnel itself let the connection through (its "allowed" counter rose)
                    val attempt = System.currentTimeMillis()
                    if (tlsAt == 0L && chromeAt != 0L && tlsOpens() && (stats()["allowed"] ?: 0) > allowedBefore) {
                        tlsAt = System.currentTimeMillis()
                        // the attempt's start says whether the wait was for the veto or for the handshake itself
                        Log.i("WFE2E", "tls_opens_ms=$tlsAt attempt_started_ms=$attempt handshake_ms=${tlsAt - attempt}")
                    }
                    Thread.sleep(if (chromeAt == 0L) 200 else 50) // the child is not hammered while it waits for its policy
                }
                assertTrue("chrome policy allowed", chromeAt != 0L)
                assertTrue("TLS to the site opens", tlsAt != 0L)
            }
            "chromeFilters" -> {
                // Probe of Chrome's own URL filter semantics: writes the given lists over the agent's (the next policy apply
                // restores them). -e block a,b -e allow c,d ; the person then opens URLs in Chrome and sees which are blocked.
                val current = dpm(ctx).getApplicationRestrictions(adminComponent(ctx), "com.android.chrome")
                fun list(name: String) = args.getString(name)?.split(',')?.filter { it.isNotBlank() }?.toTypedArray() ?: emptyArray()
                current.putStringArray("URLBlocklist", list("block"))
                current.putStringArray("URLAllowlist", list("allow"))
                dpm(ctx).setApplicationRestrictions(adminComponent(ctx), "com.android.chrome", current)
                Log.i("WFE2E", "chrome filters set: block=${list("block").toList()} allow=${list("allow").toList()}")
            }
            else -> throw AssertionError("pass -e phase prepare|share|wait|chromeFilters")
        }
    }

    private fun waitUntil(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (try { cond() } catch (e: Exception) { false }) return true; Thread.sleep(250) }
        return cond()
    }
}
