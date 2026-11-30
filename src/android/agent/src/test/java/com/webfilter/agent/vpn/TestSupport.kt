package com.webfilter.agent.vpn

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real ClientHello / HTTP samples captured from Edge 159 on the dev PC (see src/test/resources/vpn/hello). */
object Samples {
    private fun hex(name: String): ByteArray {
        val text = Samples::class.java.getResourceAsStream("/vpn/hello/$name.hex")!!.bufferedReader().readText().trim()
        return ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    /** name -> bytes; the SNI is `aN.wf-test.example`. */
    val sni: Map<String, ByteArray> = (1..6).associate { "a$it.wf-test.example" to hex("sni-a$it") }
    val noSni: List<ByteArray> = listOf(hex("nosni-1"), hex("nosni-2"))
    val http: ByteArray = hex("http-1") // GET /path?x=1, Host: h.wf-test.example
}

class TunSink : PacketSink {
    val queue = LinkedBlockingQueue<ByteArray>()
    override fun write(packet: ByteArray) {
        queue.add(packet)
    }

    fun poll(ms: Long): IpPacket? {
        val p = queue.poll(ms, TimeUnit.MILLISECONDS) ?: return null
        return Packets.parse(p, p.size)
    }
}

/** A TCP server on loopback that records what it receives and optionally answers. */
class LoopbackServer(
    val reply: (ByteArray) -> ByteArray? = { null },
    val closeAfterReply: Boolean = false,
    bind: String = "127.0.0.1",
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName(bind))
    val port: Int = server.localPort
    val received = ByteArrayOutputStream()
    val accepted = AtomicInteger()
    @Volatile var peerClosedInput = false
    private val thread = Thread {
        try {
            while (true) {
                val s = server.accept()
                accepted.incrementAndGet()
                Thread {
                    try {
                        val inp = s.getInputStream()
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) { peerClosedInput = true; break }
                            synchronized(received) { received.write(buf, 0, n) }
                            val r = reply(buf.copyOf(n))
                            if (r != null) { s.getOutputStream().write(r); s.getOutputStream().flush() }
                            if (closeAfterReply && r != null) { s.close(); break }
                        }
                    } catch (e: Exception) { /* closed */ }
                }.apply { isDaemon = true }.start()
            }
        } catch (e: Exception) { /* closed */ }
    }.apply { isDaemon = true; start() }

    fun receivedBytes(): ByteArray = synchronized(received) { received.toByteArray() }
    override fun close() { server.close() }
}

/**
 * The app's TCP stack, simulated: it builds the packets a real client kernel would put on the tun and ACKs what the
 * forwarder returns. Deliberately minimal (in-order, no retransmission of its own) except where a test overrides it.
 */
class SimClient(
    private val fwd: Forwarder,
    private val tun: TunSink,
    private val dst: ByteArray,
    private val dstPort: Int,
    private val src: ByteArray = byteArrayOf(10, 8, 0, 2),
    private val srcPort: Int = nextPort(),
    private val ver: Int = if (dst.size == 4) 4 else 6,
) {
    var seq = 1000
    var ack = 0
    val received = ByteArrayOutputStream()
    var gotFin = false
    var gotRst = false
    var gotSynAck = false
    var gotRstAfterSyn = false
    var dataSegments = 0
    var window = 65535
    /** When > 0, that many data segments from the forwarder are dropped (not ACKed), as a lossy path would. */
    var dropData = 0

    private fun send(flags: Int, data: ByteArray? = null, off: Int = 0, n: Int = 0, mss: Int = 0) {
        val p = Packets.buildTcp(ver, src, srcPort, dst, dstPort, seq, ack, flags, window, mss, data, off, n)
        fwd.submit(p)
        seq += n + (if (flags and FLAG_SYN != 0) 1 else 0) + (if (flags and FLAG_FIN != 0) 1 else 0)
    }

    /** SYN, wait for the SYN-ACK (or an RST), ACK it. */
    fun connect(timeoutMs: Long = 5000): Boolean {
        send(FLAG_SYN, mss = 1460)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val p = tun.poll(100) ?: continue
            val s = Packets.parseTcp(p) ?: continue
            if (s.has(FLAG_RST)) { gotRst = true; gotRstAfterSyn = true; return false }
            if (s.has(FLAG_SYN) && s.has(FLAG_ACK)) {
                gotSynAck = true
                ack = s.seq + 1
                send(FLAG_ACK)
                return true
            }
        }
        return false
    }

    fun sendData(data: ByteArray, chunk: Int = 1460) {
        var o = 0
        while (o < data.size) {
            val n = minOf(chunk, data.size - o)
            send(FLAG_ACK or FLAG_PSH, data, o, n)
            o += n
        }
    }

    /** Sends [data] cut at exactly these offsets (0 and size are implied). */
    fun sendSplit(data: ByteArray, vararg cuts: Int) {
        val points = (listOf(0) + cuts.toList() + listOf(data.size)).distinct().sorted()
        for (i in 0 until points.size - 1) {
            send(FLAG_ACK or FLAG_PSH, data, points[i], points[i + 1] - points[i])
        }
    }

    fun resendSyn() = fwd.submit(Packets.buildTcp(ver, src, srcPort, dst, dstPort, 1000, 0, FLAG_SYN, window, 1460, null, 0, 0))
    fun sendFin() = send(FLAG_FIN or FLAG_ACK)
    fun sendRst() = send(FLAG_RST or FLAG_ACK)

    /** Processes forwarder packets for up to [ms]; returns when [until] holds (checked after each packet). */
    fun pump(ms: Long, until: () -> Boolean = { false }): Boolean {
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline) {
            if (until()) return true
            val p = tun.poll(50) ?: continue
            val s = Packets.parseTcp(p) ?: continue
            if (s.has(FLAG_RST)) { gotRst = true; continue }
            if (s.dataLen > 0) {
                if (dropData > 0) { dropData--; continue }
                if (s.seq == ack) {
                    received.write(p.buf, s.dataOff, s.dataLen)
                    ack += s.dataLen
                    dataSegments++
                }
                send(FLAG_ACK)
            }
            if (s.has(FLAG_FIN) && s.seq + s.dataLen == ack) {
                gotFin = true
                ack += 1
                send(FLAG_ACK)
            }
        }
        return until()
    }

    fun receivedBytes(): ByteArray = received.toByteArray()

    companion object {
        private val ports = AtomicInteger(40000)
        fun nextPort() = ports.incrementAndGet()
    }
}

val LOOPBACK = byteArrayOf(127, 0, 0, 1)
val LOOPBACK6 = ByteArray(16).also { it[15] = 1 }

fun newForwarder(
    veto: HostVeto = SuffixListVeto(emptyList()),
    config: ForwarderConfig = ForwarderConfig(),
    protector: Protector = NoopProtector,
    dns: DnsServerProvider = DnsServerProvider { null },
): Triple<Forwarder, TunSink, Counters> {
    val counters = Counters()
    val tun = TunSink()
    val fwd = Forwarder(tun, ProtectedSockets(protector, counters), veto, dns, counters, config)
    fwd.start()
    return Triple(fwd, tun, counters)
}

fun InetSocketAddress.isLoopbackV6Available(): Boolean = try {
    ServerSocket(0, 1, InetAddress.getByName("::1")).use { true }
} catch (e: Exception) { false }
