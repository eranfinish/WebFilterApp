package com.webfilter.agent.vpn

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import com.webfilter.agent.BuildConfig
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket

/**
 * The always-on lockdown tunnel: full IPv4 + IPv6 tunnel into our own userspace [Forwarder]. Runs in the `:vpn` process
 * (manifest), so a crash of the tunnel does not take the app down and the watchdog in the main process can bring it back.
 *
 * While this service is down, lockdown (set by the profile owner) keeps the child offline: fail closed (A0.2b, A0.21).
 */
class TunnelVpnService : VpnService() {
    private var pfd: ParcelFileDescriptor? = null
    private var forwarder: Forwarder? = null
    private var reader: Thread? = null
    private var stats: TunnelStats.Writer? = null
    private val counters = Counters()

    override fun onCreate() {
        super.onCreate()
        Watchdog.startFromTunnel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RELOAD -> { forwarder?.reloadVeto(); if (forwarder == null) ensureTunnel() }
            ACTION_STOP -> { stopTunnel(); stopSelf() }
            else -> ensureTunnel() // always-on start (action android.net.VpnService), watchdog start, boot
        }
        return START_STICKY
    }

    override fun onRevoke() {
        // Lockdown toggled off/on or consent revoked. The system restarts the service (A0.2b q2-onrevoke-cycle).
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    @Synchronized private fun ensureTunnel() {
        if (pfd != null && forwarder != null) return
        val tun = try {
            Builder()
                .setSession("WebFilter")
                .setMtu(MTU)
                .addAddress(TUN_V4, 32)
                .addAddress(TUN_V6, 128)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                // Always the virtual DNS: without it the system's DNS leaves outside the tunnel (A0.26 C4).
                .addDnsServer(DNS_V4)
                .setBlocking(true)
                .establish()
        } catch (e: Exception) {
            Log.w(TAG, "establish failed: ${e.javaClass.simpleName}")
            null
        }
        if (tun == null) {
            // No consent or no always-on yet. Stay as a service: the watchdog or the system will start us again.
            counters.inc("establish_failed")
            return
        }
        pfd = tun
        val out = FileOutputStream(tun.fileDescriptor)
        val protector = object : Protector {
            override fun protect(socket: Socket) = this@TunnelVpnService.protect(socket)
            override fun protect(socket: DatagramSocket) = this@TunnelVpnService.protect(socket)
        }
        val veto = VetoRegistry.create(applicationContext, BuildConfig.DEBUG)
        val fwd = Forwarder(
            sink = { packet -> try { out.write(packet) } catch (e: IOException) { counters.inc("tun_write_error") } },
            sockets = ProtectedSockets(protector, counters),
            veto = veto,
            dns = UnderlyingDns(applicationContext),
            counters = counters,
            config = ForwarderConfig(mtu = MTU),
        )
        forwarder = fwd
        counters.set("pid", Process.myPid().toLong())
        counters.set("started_ms", System.currentTimeMillis())
        counters.set("up", 1)
        stats = TunnelStats.Writer(TunnelStats.file(applicationContext), counters).also { it.start() }
        fwd.start()
        val input = FileInputStream(tun.fileDescriptor)
        reader = Thread({
            val buf = ByteArray(MTU + 100)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) fwd.submit(buf, n)
                }
            } catch (e: IOException) {
                // the tun was closed: normal during stop
            }
        }, "wf-tun-reader").also { it.isDaemon = true; it.start() }
        Log.i(TAG, "tunnel up pid=${Process.myPid()}")
    }

    @Synchronized private fun stopTunnel() {
        counters.set("up", 0)
        stats?.let { it.flush(); it.halt() }
        stats = null
        forwarder?.close()
        forwarder = null
        runCatching { pfd?.close() }
        pfd = null
        reader = null
    }

    companion object {
        const val TAG = "WFTunnel"
        const val MTU = 1500
        const val TUN_V4 = "10.8.0.2"
        const val TUN_V6 = "fd00:57:46::2"
        const val DNS_V4 = "10.8.0.1"
        const val ACTION_RELOAD = "com.webfilter.agent.vpn.RELOAD"
        const val ACTION_STOP = "com.webfilter.agent.vpn.STOP"

        /** Asks the running tunnel to re-read the veto rules (no restart). Any process of the app may call it. */
        fun reloadVeto(ctx: Context) {
            ctx.startService(Intent(ctx, TunnelVpnService::class.java).setAction(ACTION_RELOAD))
        }

        /** Starts the tunnel (idempotent). The consent must already exist: the profile owner's always-on grants it. */
        fun start(ctx: Context) {
            ctx.startService(Intent(ctx, TunnelVpnService::class.java))
        }
    }
}

/** The DNS server of the best non-VPN network, looked up per query (at start it can still be null, A0.2b). */
class UnderlyingDns(private val ctx: Context) : DnsServerProvider {
    @Volatile private var cached: InetAddress? = null
    @Volatile private var cachedAt = 0L

    override fun current(): InetAddress? {
        val now = System.currentTimeMillis()
        cached?.let { if (now - cachedAt < 5_000) return it }
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        val candidates = cm.allNetworks.mapNotNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
            val dns = cm.getLinkProperties(n)?.dnsServers?.firstOrNull { it.address.size == 4 } ?: cm.getLinkProperties(n)?.dnsServers?.firstOrNull()
            if (dns == null) null else Pair(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), dns)
        }
        val best = candidates.firstOrNull { it.first }?.second ?: candidates.firstOrNull()?.second
        cached = best
        cachedAt = now
        return best
    }
}
