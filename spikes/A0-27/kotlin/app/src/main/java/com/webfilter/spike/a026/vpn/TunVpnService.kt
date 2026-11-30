package com.webfilter.spike.a026.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.webfilter.spike.a026.dns.Policy
import com.webfilter.spike.a026.dns.TunnelConfig
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Full-tunnel VpnService (spike A0.26). Runs in its own process (":vpn"). Every IPv4 and IPv6 packet of the user
 * goes into the tun; [Forwarder] answers or relays it. Settings for this start come from `files/tunnel.cfg`
 * ([TunnelConfig]), read by [startTunnel].
 */
class TunVpnService : VpnService() {
    private var pfd: ParcelFileDescriptor? = null
    private var forwarder: Forwarder? = null

    private val controlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_STATS -> {
                    val f = forwarder
                    Log.i(TAG, "STATS pid=${android.os.Process.myPid()} running=${f != null} ${f?.stats() ?: ""}")
                }
                ACTION_STOP_SELF -> {
                    Log.i(TAG, "STOP_SELF requested by control receiver")
                    stopSelf()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter().apply { addAction(ACTION_STATS); addAction(ACTION_STOP_SELF) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(controlReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(controlReceiver, filter)
        Log.i(TAG, "onCreate pid=${android.os.Process.myPid()} uptimeMs=${android.os.SystemClock.elapsedRealtime()} wall=${System.currentTimeMillis()}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand startId=$startId flags=$flags running=${pfd != null} wall=${System.currentTimeMillis()}")
        if (pfd == null) startTunnel()
        return START_NOT_STICKY
    }

    private fun loadConfig(): TunnelConfig {
        val f = File(filesDir, TunnelConfig.FILE)
        val cfg = TunnelConfig.parse(if (f.exists()) f.readText() else null)
        Policy.dot853 = cfg.dot853
        Policy.addDns = cfg.addDns
        Policy.sni = cfg.sni
        Policy.http = cfg.http
        Policy.noName = cfg.noName
        com.webfilter.spike.a026.dns.BlockRules.blockedDomains = cfg.block
        return cfg
    }

    @Synchronized
    fun startTunnel(): Boolean {
        if (pfd != null) return true
        val cfg = loadConfig()
        Log.i(TAG, "config ${Policy.summary()} upstream dns at start=${realDnsServer()} uptimeMs=${android.os.SystemClock.elapsedRealtime()}")
        val b = Builder()
            .setSession("A0.26 full tunnel")
            .setMtu(MTU)
            .addAddress(MY_IP4, 32)
            .addAddress(MY_IP6, 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
        if (cfg.addDns) b.addDnsServer(FAKE_DNS)
        val fd = b.establish()
        if (fd == null) {
            Log.i(TAG, "establish returned null (no consent?)")
            return false
        }
        pfd = fd
        val input = FileInputStream(fd.fileDescriptor)
        val out = FileOutputStream(fd.fileDescriptor)
        val sink = object : Forwarder.Sink {
            override fun output(pkt: ByteArray) {
                synchronized(out) { out.write(pkt) }
            }
        }
        val sockets = object : Forwarder.Sockets {
            // A socket that is not protected must never be used: its traffic would enter our own tun.
            override fun tcp(): Socket {
                // A fresh Socket() has no native fd until bind/connect, so bind first; otherwise protect() returns false.
                val s = Socket()
                s.bind(InetSocketAddress(0))
                if (!protect(s)) { s.close(); throw java.io.IOException("protect(Socket) failed") }
                return s
            }
            override fun udp(): DatagramSocket {
                val s = DatagramSocket()
                if (!protect(s)) { s.close(); throw java.io.IOException("protect(DatagramSocket) failed") }
                return s
            }
        }
        val f = Forwarder(
            myIp = ip4(MY_IP4), fakeDnsIp = ip4(FAKE_DNS), upstreamDns = { lazyUpstream() },
            mtu = MTU, sockets = sockets, sink = sink,
            log = { Log.i(TAG, it) },
        )
        forwarder = f
        Log.i(TAG, "establish ok pid=${android.os.Process.myPid()} uptimeMs=${android.os.SystemClock.elapsedRealtime()} wall=${System.currentTimeMillis()} addDns=${cfg.addDns}")
        thread(name = "tun-reader", isDaemon = true) {
            val buf = ByteArray(32768)
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        try { f.onPacket(buf, n) } catch (e: Exception) {
                            Log.w(TAG, "onPacket failed: ${e.javaClass.simpleName} ${e.message}")
                        }
                    }
                }
                Log.i(TAG, "tun read returned EOF")
            } catch (e: Exception) {
                Log.i(TAG, "tun reader stopped: ${e.javaClass.simpleName} ${e.message}")
            }
        }
        return true
    }

    /**
     * The DNS server of an underlying (non-VPN) network with INTERNET, read from LinkProperties (not hard-coded).
     * Not cached at start: at boot the network may have no DNS yet, so the forwarder asks again per query.
     */
    private fun realDnsServer(): InetAddress? {
        val cm = getSystemService(ConnectivityManager::class.java)
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            val lp = cm.getLinkProperties(n) ?: continue
            val dns = lp.dnsServers.firstOrNull { it.address.size == 4 }
            if (dns != null) return dns
        }
        return null
    }

    @Volatile private var upstreamCache: InetSocketAddress? = null

    private fun lazyUpstream(): InetSocketAddress? {
        upstreamCache?.let { return it }
        val a = realDnsServer() ?: return null
        val s = InetSocketAddress(a, 53)
        upstreamCache = s
        Log.i(TAG, "upstream dns resolved $a uptimeMs=${android.os.SystemClock.elapsedRealtime()}")
        return s
    }

    /** Idempotent: safe from onRevoke and onDestroy. Does not touch the receiver (that belongs to onDestroy). */
    @Synchronized
    private fun stopTunnel() {
        if (pfd == null && forwarder == null) return
        Log.i(TAG, "stopTunnel pid=${android.os.Process.myPid()} uptimeMs=${android.os.SystemClock.elapsedRealtime()}")
        forwarder?.shutdown()
        forwarder = null
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy pid=${android.os.Process.myPid()} uptimeMs=${android.os.SystemClock.elapsedRealtime()}")
        stopTunnel()
        try { unregisterReceiver(controlReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onRevoke() {
        Log.i(TAG, "onRevoke pid=${android.os.Process.myPid()}")
        stopTunnel()
        super.onRevoke()
    }

    companion object {
        const val TAG = "A026"
        const val ACTION_STATS = "com.webfilter.spike.a026.STATS"
        const val ACTION_STOP_SELF = "com.webfilter.spike.a026.STOP_SELF"
        const val MTU = 1400
        const val MY_IP4 = "10.8.0.2"
        const val MY_IP6 = "fd00:8::2"
        const val FAKE_DNS = "10.8.0.1"

        fun ip4(s: String): Int {
            val p = s.split('.').map { it.toInt() }
            return (p[0] shl 24) or (p[1] shl 16) or (p[2] shl 8) or p[3]
        }
    }
}
