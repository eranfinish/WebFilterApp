package com.webfilter.agent.vpn

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue

/** Decides block/allow for a finished inspection. Pure, so it is tested without sockets. */
class VerdictPolicy(
    @Volatile var veto: HostVeto,
    private val noNameBlocks: Boolean,
    private val counters: Counters,
) {
    /** True when the connection must be reset. A veto that throws blocks (fail closed) and is counted. */
    fun blocks(done: Inspection.Done): Boolean {
        counters.inc("verdict_${done.source.key}")
        val host = done.host
        if (host == null) {
            if (noNameBlocks) {
                counters.inc("blocked_noname")
                return true
            }
            counters.inc("allowed")
            return false
        }
        val blocked = try {
            veto.blocks(host)
        } catch (t: Throwable) {
            counters.inc("veto_error")
            true
        }
        counters.inc(if (blocked) "blocked_veto" else "allowed")
        return blocked
    }

    /**
     * DNS over TLS (port 853): relayed only to the device's own Private DNS host. The veto is not asked (it would exempt that host
     * anyway, and a pause must not open DoT to other providers); another SNI, or none, is reset.
     */
    fun blocksDot(done: Inspection.Done, allowedHost: String): Boolean {
        counters.inc("verdict_${done.source.key}")
        val ok = done.host != null && done.host == allowedHost
        counters.inc(if (ok) "tcp853_relayed" else "tcp853_blocked")
        return !ok
    }
}

/**
 * The userspace forwarder: packets from the tun in, packets for the tun out, protected sockets to the Internet.
 *
 * One engine thread owns every flow (a [Selector] loop), so the TCP state machine needs no locks. Other threads only
 * [submit] packets. TCP: we are the remote server for the app. The upstream connect starts at the SYN and the SYN-ACK
 * goes out only when it succeeds (a refused port gives the app an honest RST). On 443 and 80 the client's first bytes
 * are held until [FlowInspector] has a name; then they are released upstream, or the app gets an RST.
 * No window scaling, no SACK: the tun is local, so the receive window of 64 KB is enough (spike A0.2b measured the
 * earlier relay at about 2.5 MB/s on the emulator, limited by the host, not the window).
 */
class Forwarder(
    private val sink: PacketSink,
    private val sockets: ProtectedSockets,
    veto: HostVeto,
    val counters: Counters,
    private val config: ForwarderConfig = ForwarderConfig(),
    private val clock: Clock = Clock { System.currentTimeMillis() },
) {
    val policy = VerdictPolicy(veto, config.noNameBlocks, counters)

    private val selector: Selector = Selector.open()
    private val queue = ArrayBlockingQueue<ByteArray>(2048)
    private val rnd = SecureRandom()
    private val tcp = HashMap<TcpKey, TcpFlow>()
    private val udp = HashMap<UdpKey, UdpFlow>()
    @Volatile private var running = false
    private var thread: Thread? = null
    private var lastTick = 0L
    private val tmp = ByteArray(16 * 1024)

    /** Index into [ForwarderConfig.familyDns] of the resolver new DNS flows use; moves on when a flow got no answer at all. */
    private var dnsIndex = 0

    val tcpFlowCount: Int get() = tcp.size
    val udpFlowCount: Int get() = udp.size

    fun start() {
        running = true
        thread = Thread({ loop() }, "wf-forwarder").also { it.isDaemon = true; it.start() }
    }

    fun close() {
        running = false
        selector.wakeup()
        thread?.join(2000)
        runCatching { selector.close() }
    }

    /** Queues a packet read from the tun. Blocks when the queue is full (backpressure on the tun reader). */
    fun submit(packet: ByteArray, len: Int = packet.size) {
        val copy = if (len == packet.size) packet else packet.copyOf(len)
        while (running && !queue.offer(copy, 100, java.util.concurrent.TimeUnit.MILLISECONDS)) { /* wait */ }
        selector.wakeup()
    }

    fun reloadVeto() {
        policy.veto.reload()
        counters.inc("veto_reloads")
    }

    // ---- engine loop -----------------------------------------------------------------------------------------------

    private fun loop() {
        while (running) {
            try {
                selector.select(TICK_MS)
                while (true) {
                    val p = queue.poll() ?: break
                    try { onPacket(p) } catch (e: Exception) { counters.inc("packet_error") }
                }
                val it = selector.selectedKeys().iterator()
                while (it.hasNext()) {
                    val k = it.next(); it.remove()
                    if (!k.isValid) continue
                    when (val a = k.attachment()) {
                        is TcpFlow -> try { a.onSelected(k) } catch (e: Exception) { counters.inc("flow_error"); a.abort() }
                        is UdpFlow -> try { a.onReadable() } catch (e: Exception) { counters.inc("flow_error"); a.destroy() }
                    }
                }
                val now = clock.nowMs()
                if (now - lastTick >= TICK_MS) { lastTick = now; tick(now) }
            } catch (e: ClosedChannelException) {
                return
            } catch (e: Exception) {
                counters.inc("loop_error")
            }
        }
        for (f in tcp.values.toList()) f.destroy()
        for (f in udp.values.toList()) f.destroy()
    }

    private fun tick(now: Long) {
        for (f in tcp.values.toList()) try { f.tick(now) } catch (e: Exception) { f.abort() }
        for (f in udp.values.toList()) if (now - f.lastActivity > f.idleMs) {
            // A DNS flow that never got an answer: the next new query goes to the next family resolver.
            if (f.isDns && f.replies == 0) { dnsIndex++; counters.inc("dns_failover") }
            f.destroy()
        }
        counters.set("tcp_flows", tcp.size.toLong())
        counters.set("udp_flows", udp.size.toLong())
    }

    private fun onPacket(buf: ByteArray) {
        val ip = Packets.parse(buf, buf.size) ?: run { counters.inc("dropped_malformed"); return }
        if (ip.fragment) { counters.inc("dropped_fragment"); return }
        when (ip.proto) {
            PROTO_TCP -> Packets.parseTcp(ip)?.let { onTcp(ip, it) } ?: counters.inc("dropped_malformed")
            PROTO_UDP -> Packets.parseUdp(ip)?.let { onUdp(ip, it) } ?: counters.inc("dropped_malformed")
            else -> counters.inc("dropped_other_proto")
        }
    }

    // ---- TCP -------------------------------------------------------------------------------------------------------

    private fun onTcp(ip: IpPacket, seg: TcpSegment) {
        val key = TcpKey(addr(ip.src), seg.srcPort, addr(ip.dst), seg.dstPort)
        val flow = tcp[key]
        if (flow != null) {
            if (seg.has(FLAG_SYN) && !seg.has(FLAG_ACK) && seg.seq != flow.clientIsn) {
                flow.destroy() // the app reused the port for a new connection
            } else {
                flow.onSegment(seg, ip)
                return
            }
        }
        if (seg.has(FLAG_SYN) && !seg.has(FLAG_ACK)) newTcpFlow(ip, seg, key)
        else if (!seg.has(FLAG_RST)) replyRstTo(ip, seg)
    }

    private fun replyRstTo(ip: IpPacket, seg: TcpSegment) {
        val flags: Int
        val seq: Int
        var ack = 0
        if (seg.has(FLAG_ACK)) {
            flags = FLAG_RST; seq = seg.ack
        } else {
            flags = FLAG_RST or FLAG_ACK; seq = 0
            ack = seg.seq + seg.dataLen + (if (seg.has(FLAG_SYN)) 1 else 0) + (if (seg.has(FLAG_FIN)) 1 else 0)
        }
        sink.write(Packets.buildTcp(ip.version, ip.dst, seg.dstPort, ip.src, seg.srcPort, seq, ack, flags, 0, 0, null, 0, 0))
    }

    private fun newTcpFlow(ip: IpPacket, seg: TcpSegment, key: TcpKey) {
        counters.inc("tcp_syn")
        if (seg.dstPort in config.tcpRefusedPorts) {
            counters.inc("tcp${seg.dstPort}_refused")
            replyRstTo(ip, seg)
            return
        }
        if (tcp.size >= config.maxTcpFlows) {
            counters.inc("flow_cap_rejected")
            replyRstTo(ip, seg)
            return
        }
        if (!isUnicast(ip.dst)) { counters.inc("dropped_nonunicast"); replyRstTo(ip, seg); return }
        val inspector = when (seg.dstPort) {
            in config.tlsPorts -> FlowInspector(FlowInspector.Kind.TLS)
            in config.dotPorts -> FlowInspector(FlowInspector.Kind.TLS)
            in config.httpPorts -> FlowInspector(FlowInspector.Kind.HTTP)
            else -> null
        }
        val ch = try {
            sockets.openTcp()
        } catch (e: IOException) {
            replyRstTo(ip, seg); return // protect failed or no sockets: never connect unprotected
        }
        val flow = TcpFlow(key, ip, seg, inspector, ch)
        try {
            val connected = ch.connect(InetSocketAddress(key.dst, seg.dstPort))
            tcp[key] = flow
            counters.inc("tcp_flows_opened")
            if (connected) flow.onConnected() else flow.updateInterest()
        } catch (e: Exception) {
            tcp.remove(key)
            counters.inc("tcp_connect_fail")
            runCatching { ch.close() }
            replyRstTo(ip, seg)
        }
    }

    private enum class State { CONNECTING, ESTABLISHED, DEAD }

    private inner class TcpFlow(
        val key: TcpKey, ip: IpPacket, syn: TcpSegment, val inspector: FlowInspector?, val ch: SocketChannel,
    ) {
        val ver = ip.version
        val clientAddr = ip.src
        val serverAddr = ip.dst
        val cPort = syn.srcPort
        val sPort = syn.dstPort
        val clientIsn = syn.seq
        val maxSeg: Int
        val created = clock.nowMs()
        var lastActivity = created
        var state = State.CONNECTING
        var allowed = inspector == null
        var holdDeadline = 0L

        var rcvNxt = clientIsn + 1
        val sndIsn = rnd.nextInt()
        var sndUna = sndIsn + 1
        var sndNxt = sndIsn + 1
        var clientWindow = 65535

        // client -> server: bytes accepted from the app, not yet written upstream (and the held ClientHello)
        var toServer = EMPTY // allocated on the first client byte: many flows are reset or empty
        var toServerLen = 0
        var clientFin = false
        var shutdownSent = false

        // server -> client: ring of bytes from sndUna on
        var sendBuf = EMPTY // allocated on the first upstream byte
        var sendHead = 0
        var sendLen = 0
        var upstreamEof = false
        var finSent = false
        var finAcked = false
        var finSeq = 0

        var dupAcks = 0
        var rto = INITIAL_RTO_MS
        var rtoDeadline = 0L
        var retries = 0
        var lastAdvertised = RCV_CAP

        init {
            val ours = (if (ver == 4) config.mtu - 40 else config.mtu - 60)
            val theirs = if (syn.mss > 0) syn.mss else if (ver == 4) 536 else 1220
            maxSeg = minOf(ours, theirs)
        }

        private fun window() = minOf(RCV_CAP - toServerLen, 0xffff)

        private fun emit(flags: Int, seq: Int, data: ByteArray?, off: Int, n: Int, mss: Int = 0) {
            val w = window()
            lastAdvertised = w
            sink.write(Packets.buildTcp(ver, serverAddr, sPort, clientAddr, cPort, seq, rcvNxt, flags, w, mss, data, off, n))
        }

        fun sendRst() {
            sink.write(Packets.buildTcp(ver, serverAddr, sPort, clientAddr, cPort, sndNxt, rcvNxt, FLAG_RST or FLAG_ACK, 0, 0, null, 0, 0))
        }

        private fun sendAck() = emit(FLAG_ACK, sndNxt, null, 0, 0)

        private fun sendSynAck() {
            val mss = if (ver == 4) config.mtu - 40 else config.mtu - 60
            emit(FLAG_SYN or FLAG_ACK, sndIsn, null, 0, 0, mss)
        }

        fun onConnected() {
            state = State.ESTABLISHED
            sendSynAck()
            if (inspector != null) holdDeadline = clock.nowMs() + config.holdTimeoutMs
            updateInterest()
        }

        fun updateInterest() {
            val k = ch.keyFor(selector)
            var ops = 0
            if (state == State.CONNECTING) ops = SelectionKey.OP_CONNECT
            else if (state == State.ESTABLISHED && allowed) {
                if (sendLen < SEND_CAP && !upstreamEof) ops = ops or SelectionKey.OP_READ
                if (toServerLen > 0) ops = ops or SelectionKey.OP_WRITE
            }
            if (k == null) {
                if (ch.isOpen) ch.register(selector, ops, this)
            } else if (k.isValid && k.interestOps() != ops) k.interestOps(ops)
        }

        fun onSelected(k: SelectionKey) {
            if (state == State.CONNECTING && k.isConnectable) {
                try {
                    if (ch.finishConnect()) onConnected()
                } catch (e: IOException) {
                    counters.inc("tcp_connect_fail")
                    refuseAndDestroy()
                }
                return
            }
            if (state != State.ESTABLISHED) return
            if (k.isValid && k.isReadable) readUpstream()
            if (state == State.ESTABLISHED && k.isValid && k.isWritable) pump()
        }

        private fun refuseAndDestroy() {
            sink.write(Packets.buildTcp(ver, serverAddr, sPort, clientAddr, cPort, 0, clientIsn + 1, FLAG_RST or FLAG_ACK, 0, 0, null, 0, 0))
            destroy()
        }

        private fun readUpstream() {
            val space = SEND_CAP - sendLen
            if (space <= 0) return
            val bb = ByteBuffer.wrap(tmp, 0, minOf(space, tmp.size))
            val n = try { ch.read(bb) } catch (e: IOException) { counters.inc("upstream_reset"); abort(); return }
            lastActivity = clock.nowMs()
            if (n < 0) {
                upstreamEof = true
            } else if (n > 0) {
                if (sendBuf.isEmpty()) sendBuf = ByteArray(SEND_CAP)
                var w = (sendHead + sendLen) % SEND_CAP
                var left = n
                var src = 0
                while (left > 0) {
                    val c = minOf(left, SEND_CAP - w)
                    System.arraycopy(tmp, src, sendBuf, w, c)
                    w = (w + c) % SEND_CAP; src += c; left -= c
                }
                sendLen += n
                counters.inc("bytes_down", n.toLong())
            }
            pump()
        }

        fun onSegment(seg: TcpSegment, ip: IpPacket) {
            lastActivity = clock.nowMs()
            if (seg.has(FLAG_RST)) { counters.inc("client_rst"); destroy(); return }
            if (seg.has(FLAG_SYN)) {
                if (state == State.ESTABLISHED) sendSynAck()
                return
            }
            if (state != State.ESTABLISHED) return
            if (seg.has(FLAG_ACK)) processAck(seg)
            if (state != State.ESTABLISHED) return
            if (seg.dataLen > 0 || seg.has(FLAG_FIN)) {
                var d = rcvNxt - seg.seq
                if (d < 0) { sendAck(); return } // a gap: duplicate ACK makes the app retransmit
                var n = seg.dataLen
                var off = seg.dataOff
                if (d > n) { sendAck(); return } // everything here, FIN included, was already received
                off += d; n -= d
                val accept = minOf(n, RCV_CAP - toServerLen)
                if (accept > 0) {
                    if (toServer.isEmpty()) toServer = ByteArray(RCV_CAP)
                    System.arraycopy(ip.buf, off, toServer, toServerLen, accept)
                    toServerLen += accept
                    rcvNxt += accept
                    counters.inc("bytes_up", accept.toLong())
                    if (inspector != null && !inspector.decided) {
                        val r = inspector.feed(ip.buf, off, accept)
                        if (r is Inspection.Done) { decide(r); if (state != State.ESTABLISHED) return }
                    }
                }
                if (accept == n && seg.has(FLAG_FIN) && !clientFin) {
                    clientFin = true
                    rcvNxt += 1
                    if (inspector != null && !inspector.decided) {
                        decide(inspector.clientFin()); if (state != State.ESTABLISHED) return
                    }
                }
                sendAck()
            }
            pump()
        }

        private fun decide(r: Inspection.Done) {
            val blocked = if (sPort in config.dotPorts) policy.blocksDot(r, config.dotAllowedHost) else policy.blocks(r)
            if (blocked) {
                sendRst()
                destroy()
            } else {
                allowed = true
                updateInterest()
            }
        }

        private fun processAck(seg: TcpSegment) {
            clientWindow = seg.window
            val acked = seg.ack - sndUna
            val inflight = sndNxt - sndUna
            if (acked > 0 && acked <= inflight) {
                var dataAcked = acked
                if (finSent && seg.ack == finSeq + 1) { finAcked = true; dataAcked -= 1 }
                sendHead = (sendHead + dataAcked) % SEND_CAP
                sendLen -= dataAcked
                sndUna = seg.ack
                dupAcks = 0; retries = 0; rto = INITIAL_RTO_MS
                rtoDeadline = if (sndNxt != sndUna) clock.nowMs() + rto else 0
            } else if (acked == 0 && seg.dataLen == 0 && inflight > 0 && !seg.has(FLAG_FIN)) {
                if (++dupAcks == 3) retransmit()
            }
        }

        private fun retransmit() {
            counters.inc("tcp_retx")
            sndNxt = sndUna
            if (finSent && !finAcked) finSent = false
            dupAcks = 0
            sendPending()
        }

        /** Writes held/accepted client bytes upstream, sends server bytes to the app, handles the half-closes. */
        fun pump() {
            if (state != State.ESTABLISHED) return
            if (allowed) {
                var wrote = 0
                while (toServerLen > 0) {
                    val n = try { ch.write(ByteBuffer.wrap(toServer, 0, toServerLen)) } catch (e: IOException) { counters.inc("upstream_reset"); abort(); return }
                    if (n <= 0) break
                    System.arraycopy(toServer, n, toServer, 0, toServerLen - n)
                    toServerLen -= n
                    wrote += n
                }
                if (toServerLen == 0 && clientFin && !shutdownSent) {
                    shutdownSent = true
                    try { ch.socket().shutdownOutput() } catch (e: IOException) { /* upstream already gone */ }
                }
                if (wrote > 0 && lastAdvertised < 2 * maxSeg && window() >= 2 * maxSeg) sendAck() // window update
            }
            sendPending()
            if (finAcked && clientFin) { destroy(); return }
            updateInterest()
        }

        private fun sendPending() {
            while (true) {
                val inflightData = (sndNxt - sndUna) - (if (finSent) 1 else 0)
                val unsent = sendLen - inflightData
                val wnd = clientWindow - (sndNxt - sndUna)
                if (unsent <= 0 || wnd <= 0) break
                val n = minOf(unsent, wnd, maxSeg)
                val seg = ByteArray(n)
                var r = (sendHead + inflightData) % SEND_CAP
                var left = n; var o = 0
                while (left > 0) {
                    val c = minOf(left, SEND_CAP - r)
                    System.arraycopy(sendBuf, r, seg, o, c)
                    r = (r + c) % SEND_CAP; o += c; left -= c
                }
                emit(FLAG_ACK or FLAG_PSH, sndNxt, seg, 0, n)
                if (sndNxt == sndUna) rtoDeadline = clock.nowMs() + rto
                sndNxt += n
            }
            val inflightData = (sndNxt - sndUna) - (if (finSent) 1 else 0)
            if (upstreamEof && !finSent && sendLen - inflightData == 0) {
                finSeq = sndNxt
                finSent = true
                emit(FLAG_FIN or FLAG_ACK, sndNxt, null, 0, 0)
                if (sndNxt == sndUna) rtoDeadline = clock.nowMs() + rto
                sndNxt += 1
            }
        }

        fun tick(now: Long) {
            when (state) {
                State.CONNECTING -> if (now - created > config.connectTimeoutMs) {
                    counters.inc("tcp_connect_timeout"); refuseAndDestroy()
                }
                State.ESTABLISHED -> {
                    if (inspector != null && !inspector.decided && holdDeadline != 0L && now > holdDeadline) {
                        counters.inc("hold_timeout")
                        decide(inspector.timeout()); if (state != State.ESTABLISHED) return
                    }
                    if (sndNxt != sndUna && rtoDeadline != 0L && now > rtoDeadline) {
                        if (++retries > MAX_RETRIES) { counters.inc("tcp_retx_giveup"); abort(); return }
                        rto = minOf(rto * 2, MAX_RTO_MS)
                        retransmit()
                        rtoDeadline = now + rto
                    }
                    val limit = if (clientFin || upstreamEof) config.tcpClosingMs else config.tcpIdleMs
                    if (now - lastActivity > limit) { counters.inc("tcp_idle_closed"); abort() }
                }
                State.DEAD -> {}
            }
        }

        /** Resets the app's side and drops the flow. */
        fun abort() {
            if (state == State.ESTABLISHED) sendRst()
            destroy()
        }

        fun destroy() {
            if (state == State.DEAD) return
            state = State.DEAD
            tcp.remove(key)
            runCatching { ch.keyFor(selector)?.cancel() }
            runCatching { ch.close() }
        }
    }

    // ---- UDP -------------------------------------------------------------------------------------------------------

    private fun onUdp(ip: IpPacket, dg: UdpDatagram) {
        if (dg.dstPort in config.udpRejectedPorts) {
            counters.inc("udp${dg.dstPort}_rejected")
            sink.write(Packets.buildPortUnreachable(ip))
            return
        }
        if (!isUnicast(ip.dst)) { counters.inc("dropped_nonunicast"); return }
        val key = UdpKey(addr(ip.src), dg.srcPort, addr(ip.dst), dg.dstPort)
        var flow = udp[key]
        if (flow == null) {
            if (udp.size >= config.maxUdpFlows) { counters.inc("flow_cap_rejected"); return }
            // Every datagram to port 53, to any address, is a DNS query for the family resolver (never the network's own resolver
            // and never the server the app chose). The reply is written back as if from the address the app asked.
            val isDns = dg.dstPort == 53
            val ch = try { sockets.openUdp() } catch (e: IOException) { return }
            var connected = false
            if (isDns) {
                val n = config.familyDns.size
                for (i in 0 until n) {
                    try {
                        ch.connect(InetSocketAddress(config.familyDns[Math.floorMod(dnsIndex + i, n)], config.dnsUpstreamPort))
                        connected = true
                        break
                    } catch (e: Exception) {
                        counters.inc("dns_connect_fail")
                    }
                }
            } else {
                try { ch.connect(InetSocketAddress(key.dst, dg.dstPort)); connected = true } catch (e: Exception) { /* below */ }
            }
            if (!connected) {
                runCatching { ch.close() }; counters.inc("udp_connect_fail"); return
            }
            flow = UdpFlow(key, ip, dg, ch, if (isDns) config.dnsIdleMs else config.udpIdleMs, isDns)
            udp[key] = flow
            ch.register(selector, SelectionKey.OP_READ, flow)
            counters.inc(if (isDns) "dns_forwarded" else "udp_flows_opened")
        }
        flow.send(ip, dg)
    }

    private inner class UdpFlow(
        val key: UdpKey, ip: IpPacket, dg: UdpDatagram, val ch: DatagramChannel, val idleMs: Long, val isDns: Boolean,
    ) {
        var replies = 0
        val ver = ip.version
        val clientAddr = ip.src
        val serverAddr = ip.dst // what the app believes it talks to (the virtual DNS address for DNS)
        val cPort = dg.srcPort
        val sPort = dg.dstPort
        var lastActivity = clock.nowMs()
        var lastPacket: IpPacket = ip

        fun send(ip: IpPacket, dg: UdpDatagram) {
            lastActivity = clock.nowMs()
            lastPacket = ip
            try {
                ch.write(ByteBuffer.wrap(ip.buf, dg.dataOff, dg.dataLen))
            } catch (e: PortUnreachableException) {
                icmp()
            } catch (e: IOException) {
                counters.inc("udp_write_error")
            }
        }

        fun onReadable() {
            val bb = ByteBuffer.wrap(tmp)
            val n = try { ch.read(bb) } catch (e: PortUnreachableException) { icmp(); return }
            if (n < 0) return
            lastActivity = clock.nowMs()
            replies++
            // A reply larger than the MTU would need IP fragmentation; the app's resolver or stack retries over TCP/smaller.
            val hdr = if (ver == 4) 28 else 48
            if (n + hdr > config.mtu) { counters.inc("udp_reply_too_big"); return }
            sink.write(Packets.buildUdp(ver, serverAddr, sPort, clientAddr, cPort, tmp, 0, n))
        }

        private fun icmp() {
            counters.inc("udp_port_unreachable")
            sink.write(Packets.buildPortUnreachable(lastPacket))
        }

        fun destroy() {
            udp.remove(key)
            runCatching { ch.keyFor(selector)?.cancel() }
            runCatching { ch.close() }
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    private fun addr(b: ByteArray): InetAddress = InetAddress.getByAddress(b)

    private fun isUnicast(b: ByteArray): Boolean {
        val a = addr(b)
        return !(a.isMulticastAddress || a.isAnyLocalAddress || (b.size == 4 && b.all { it.toInt() == -1 }))
    }

    private data class TcpKey(val src: InetAddress, val srcPort: Int, val dst: InetAddress, val dstPort: Int)
    private data class UdpKey(val src: InetAddress, val srcPort: Int, val dst: InetAddress, val dstPort: Int)

    companion object {
        const val TICK_MS = 200L
        const val RCV_CAP = 32768
        const val SEND_CAP = 32768
        private val EMPTY = ByteArray(0)
        const val INITIAL_RTO_MS = 600L
        const val MAX_RTO_MS = 8000L
        const val MAX_RETRIES = 8
    }
}
