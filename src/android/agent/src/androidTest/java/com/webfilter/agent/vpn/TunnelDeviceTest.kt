package com.webfilter.agent.vpn

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import com.webfilter.agent.admin.dpm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * A4 tunnel on a device, inside a child user whose profile owner is our app. Run on ONE emulator:
 *
 * ```
 * adb -s emulator-5590 install -r -t agent-debug.apk ; adb -s emulator-5590 install -r -t agent-debug-androidTest.apk
 * adb -s emulator-5590 shell pm install-existing --user 10 com.webfilter.agent.test
 * adb -s emulator-5590 shell am instrument --user 10 -w -e class com.webfilter.agent.vpn.TunnelDeviceTest \
 *     com.webfilter.agent.test/androidx.test.runner.AndroidJUnitRunner
 * ```
 *
 * The test code runs in our uid, which lockdown exempts: its plain sockets enter the tunnel only because the tun is the
 * default route. These tests prove the forwarder's behavior and the restart. They do NOT prove "the child is offline while
 * the tunnel is down": that rests on the A0.2b and A0.21 spike evidence (an app of another uid is needed to re-prove it).
 */
class TunnelDeviceTest {
    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val vetoFile = File(ctx.filesDir, DebugFileVeto.FILE_NAME)

    @Before fun tunnelIsUpWithTestRules() {
        assumeTrue("needs the profile owner of a child user", dpm(ctx).isProfileOwnerApp(ctx.packageName))
        val r = AlwaysOn.ensure(ctx)
        assertTrue("always-on: $r", r is AlwaysOn.Result.Enabled)
        vetoFile.writeText("wikipedia.org\nblocked.test\n")
        Watchdog.start(ctx)
        TunnelVpnService.start(ctx)
        TunnelVpnService.reloadVeto(ctx)
        assertTrue("tunnel up", waitUntil(30_000) { TunnelStats.isUp(TunnelStats.read(ctx)) })
        Thread.sleep(500)
    }

    private fun stats() = TunnelStats.read(ctx)
    private fun count(name: String) = stats()[name] ?: 0L

    private fun waitUntil(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (try { cond() } catch (e: Exception) { false }) return true
            Thread.sleep(250)
        }
        return cond()
    }

    /** Statistics are written twice a second: wait until a counter reaches the expected value. */
    private fun waitCount(name: String, atLeast: Long) = waitUntil(5000) { count(name) >= atLeast }

    private fun httpsStatus(host: String): Int {
        val c = URL("https://$host/").openConnection() as HttpsURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 15_000; c.instanceFollowRedirects = false
        try { return c.responseCode } finally { c.disconnect() }
    }

    @Test fun allowedHostLoadsThroughTheTunnel() {
        val syn = count("tcp_syn"); val ok = count("allowed")
        val code = httpsStatus("example.org")
        assertTrue("HTTP $code", code in 200..399)
        assertTrue(waitCount("allowed", ok + 1))
        assertTrue("the connection entered the tunnel", count("tcp_syn") > syn)
    }

    @Test fun blockedHostGetsReset() {
        val blocked = count("blocked_veto")
        try {
            httpsStatus("en.wikipedia.org")
            throw AssertionError("a blocked host must not load")
        } catch (e: IOException) {
            // reset (SSLHandshakeException / SocketException): what the child sees outside Chrome
        }
        assertTrue(waitCount("blocked_veto", blocked + 1))
    }

    @Test fun namelessTlsIsBlocked() {
        val noSni = count("verdict_no-sni"); val blocked = count("blocked_noname")
        val failed = try {
            val s = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(InetAddress.getByName("1.1.1.1"), 443) as SSLSocket
            s.soTimeout = 15_000
            try { s.startHandshake(); false } finally { runCatching { s.close() } }
        } catch (e: IOException) { true }
        assertTrue("a TLS handshake without a name must fail", failed)
        assertTrue(waitCount("verdict_no-sni", noSni + 1))
        assertTrue(waitCount("blocked_noname", blocked + 1))
    }

    @Test fun udp443IsRejected() {
        val before = count("udp443_rejected")
        DatagramSocket().use { s ->
            s.connect(InetAddress.getByName("1.1.1.1"), 443)
            s.send(DatagramPacket(ByteArray(1200), 1200))
            Thread.sleep(300)
            runCatching { s.send(DatagramPacket(ByteArray(1200), 1200)) }
        }
        // Android does not surface the ICMP error to the app (spike A0.27): the proof is the forwarder's counter.
        assertTrue(waitCount("udp443_rejected", before + 1))
    }

    @Test fun tcp53IsRefused() {
        val before = count("tcp53_refused")
        val refused = try { Socket().use { it.connect(java.net.InetSocketAddress("1.1.1.1", 53), 5000) }; false } catch (e: IOException) { true }
        assertTrue(refused)
        assertTrue(waitCount("tcp53_refused", before + 1))
    }

    @Test fun port853IsRelayedNotBlocked() {
        val before = count("tcp853_relayed")
        // a bare TCP connect to a DoT server: must complete (the child's own DNS rides on this)
        Socket().use { it.connect(java.net.InetSocketAddress("1.1.1.1", 853), 8000) }
        assertTrue(waitCount("tcp853_relayed", before + 1))
    }

    @Test fun reloadAppliesNewRulesWithoutRestartingTheTunnel() {
        val pid = stats()["pid"]
        assertTrue(httpsStatus("example.org") in 200..399)
        val reloads = count("veto_reloads")
        vetoFile.writeText("wikipedia.org\nexample.org\n")
        TunnelVpnService.reloadVeto(ctx)
        assertTrue(waitCount("veto_reloads", reloads + 1))
        val blocked = count("blocked_veto")
        val failed = try { httpsStatus("example.org"); false } catch (e: IOException) { true }
        assertTrue("example.org must now be blocked", failed)
        assertTrue(waitCount("blocked_veto", blocked + 1))
        assertEquals(pid, stats()["pid"])
        vetoFile.writeText("wikipedia.org\n")
        TunnelVpnService.reloadVeto(ctx)
    }

    @Test fun tunnelComesBackAfterItsProcessIsKilled() {
        val oldPid = stats()["pid"]!!
        val am = ctx.getSystemService(ActivityManager::class.java)
        val vpnProcess = am.runningAppProcesses.single { it.processName == "${ctx.packageName}:vpn" }
        assertEquals(oldPid.toInt(), vpnProcess.pid)
        val killedAt = System.currentTimeMillis()
        Process.killProcess(vpnProcess.pid)
        val back = waitUntil(30_000) {
            val s = stats()
            TunnelStats.isUp(s) && s["pid"] != oldPid
        }
        val ms = System.currentTimeMillis() - killedAt
        assertTrue("the tunnel did not come back", back)
        android.util.Log.i("WFTest", "tunnel back after $ms ms (stats-based, polling 250 ms)")
        assertNotEquals(oldPid, stats()["pid"])
        // the NEW tunnel inspects: a blocked host is reset again and an allowed one loads
        Thread.sleep(1000)
        val blocked = count("blocked_veto")
        assertTrue(try { httpsStatus("en.wikipedia.org"); false } catch (e: IOException) { true })
        assertTrue(waitCount("blocked_veto", blocked + 1))
        assertTrue(httpsStatus("example.org") in 200..399)
        assertFalse(count("blocked_veto") == 0L)
    }

    @Test fun theTunnelStartsItsOwnWatchdog() {
        fun watchdogRunning() = ctx.getSystemService(ActivityManager::class.java).getRunningServices(200)
            .any { it.service.className == TunnelWatchdogService::class.java.name }
        ctx.stopService(Intent(ctx, TunnelWatchdogService::class.java))
        assertTrue(waitUntil(5000) { !watchdogRunning() })
        ctx.startService(Intent(ctx, TunnelVpnService::class.java).setAction(TunnelVpnService.ACTION_STOP))
        assertTrue(waitUntil(10_000) { !TunnelStats.isUp(stats()) })
        TunnelVpnService.start(ctx)
        assertTrue(waitUntil(30_000) { TunnelStats.isUp(stats()) })
        // from the tunnel process: its onCreate asked the main process for the watchdog
        assertTrue("watchdog not started by the tunnel", waitUntil(10_000) { watchdogRunning() })
    }
}

/** Run last: leaves the child user without always-on lockdown, as A3 left it, so other work on the AVD has a network. */
class TunnelDeviceCleanup {
    @Test fun clearAlwaysOnAndStopTheTunnel() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(dpm(ctx).isProfileOwnerApp(ctx.packageName))
        ctx.stopService(Intent(ctx, TunnelWatchdogService::class.java))
        ctx.startService(Intent(ctx, TunnelVpnService::class.java).setAction(TunnelVpnService.ACTION_STOP))
        AlwaysOn.clear(ctx)
        File(ctx.filesDir, DebugFileVeto.FILE_NAME).delete()
        assertEquals(null, dpm(ctx).getAlwaysOnVpnPackage(com.webfilter.agent.admin.adminComponent(ctx)))
    }
}
