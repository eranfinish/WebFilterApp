package com.webfilter.agent.vpn

import com.webfilter.agent.policy.PrivateDns
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.nio.channels.DatagramChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Where the forwarder puts the packets it wants delivered to apps (the tun device in production). */
fun interface PacketSink {
    fun write(packet: ByteArray)
}

fun interface Clock {
    fun nowMs(): Long
}

/** `VpnService.protect` in production; a fake in JVM tests. */
interface Protector {
    fun protect(socket: Socket): Boolean
    fun protect(socket: DatagramSocket): Boolean
}

object NoopProtector : Protector {
    override fun protect(socket: Socket) = true
    override fun protect(socket: DatagramSocket) = true
}

class ProtectFailedException(what: String) : java.io.IOException("protect failed for $what")

/**
 * THE one place where the tunnel opens sockets. Every socket is bound first (an unbound `Socket` has no fd and `protect`
 * returns false, spike A0.2b: 755 loops) and then protected; if protect fails the socket is closed and never connected.
 * `ProtectRuleTest` fails the build when another file under `vpn/` creates a socket, and when any main source uses
 * `bindSocket` / `bindProcessToNetwork` (they leave the tunnel and, for our uid, lockdown: A0.2b Q3).
 */
class ProtectedSockets(private val protector: Protector, private val counters: Counters) {
    fun openTcp(): SocketChannel {
        val ch = SocketChannel.open()
        try {
            ch.configureBlocking(false)
            ch.socket().bind(null)
            if (!protector.protect(ch.socket())) throw ProtectFailedException("tcp")
            ch.socket().tcpNoDelay = true
            return ch
        } catch (e: Throwable) {
            counters.inc("protect_failed")
            runCatching { ch.close() }
            throw e
        }
    }

    fun openUdp(): DatagramChannel {
        val ch = DatagramChannel.open()
        try {
            ch.configureBlocking(false)
            ch.socket().bind(null)
            if (!protector.protect(ch.socket())) throw ProtectFailedException("udp")
            return ch
        } catch (e: Throwable) {
            counters.inc("protect_failed")
            runCatching { ch.close() }
            throw e
        }
    }
}

/** Thread-safe named counters. Names only, never hosts or addresses (no personal data). */
class Counters {
    private val map = ConcurrentHashMap<String, AtomicLong>()

    fun inc(name: String, by: Long = 1) {
        map.getOrPut(name) { AtomicLong() }.addAndGet(by)
    }

    fun set(name: String, value: Long) {
        map.getOrPut(name) { AtomicLong() }.set(value)
    }

    operator fun get(name: String): Long = map[name]?.get() ?: 0

    fun snapshot(): Map<String, Long> = map.entries.associate { it.key to it.value.get() }.toSortedMap()
}

data class ForwarderConfig(
    /**
     * Where every UDP datagram to port 53 goes, whatever address the app asked (the virtual DNS 10.8.0.1 included): the family
     * resolver's plain-DNS addresses, never the underlying network's resolver. Tried in order, see [Forwarder].
     */
    val familyDns: List<InetAddress> = PrivateDns.FAMILY_RESOLVERS.map { InetAddress.getByName(it) },
    /** Port of the upstream DNS server; 53 in production, a free port in JVM tests. */
    val dnsUpstreamPort: Int = 53,
    /** TCP ports of DNS over TLS: the ClientHello is read, and the flow is relayed only when its SNI is [dotAllowedHost]. */
    val dotPorts: Set<Int> = setOf(853),
    /** The device's own Private DNS host (set by the Device Owner), the only name DoT may be spoken to. */
    val dotAllowedHost: String = PrivateDns.HOST,
    val tlsPorts: Set<Int> = setOf(443),
    val httpPorts: Set<Int> = setOf(80),
    /** TCP ports answered with RST (DNS over TCP: the system falls back to UDP). 853 is not here: [dotPorts] are inspected. */
    val tcpRefusedPorts: Set<Int> = setOf(53),
    /** UDP ports answered with ICMP port unreachable, so Chrome falls back from QUIC to TCP. */
    val udpRejectedPorts: Set<Int> = setOf(443),
    /** Connections with no readable name are blocked (spike A0.27 recommendation). */
    val noNameBlocks: Boolean = true,
    val mtu: Int = 1500,
    val holdTimeoutMs: Long = 10_000,
    val connectTimeoutMs: Long = 10_000,
    val tcpIdleMs: Long = 300_000,
    val tcpClosingMs: Long = 30_000,
    val udpIdleMs: Long = 30_000,
    val dnsIdleMs: Long = 5_000,
    val maxTcpFlows: Int = 512,
    val maxUdpFlows: Int = 512,
)
