package com.webfilter.agent.vpn

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Random

/** The forwarder against real loopback sockets, driven by a simulated app TCP stack. */
class ForwarderTest {
    private val closers = mutableListOf<AutoCloseable>()
    private fun <T : AutoCloseable> T.track(): T = also { closers += it }

    @After fun tearDown() = closers.forEach { runCatching { it.close() } }

    private class Rig(val fwd: Forwarder, val tun: TunSink, val counters: Counters) : AutoCloseable {
        override fun close() = fwd.close()
    }

    private fun rig(
        server: LoopbackServer, kind: String, veto: HostVeto = SuffixListVeto(listOf("blocked.wf-test.example", "a1.wf-test.example")),
        mut: (ForwarderConfig) -> ForwarderConfig = { it },
        protector: Protector = NoopProtector,
    ): Rig {
        val base = ForwarderConfig(
            tlsPorts = if (kind == "tls") setOf(server.port) else emptySet(),
            httpPorts = if (kind == "http") setOf(server.port) else emptySet(),
        )
        val (f, t, c) = newForwarder(veto, mut(base), protector)
        return Rig(f, t, c).track()
    }

    private fun client(r: Rig, server: LoopbackServer) = SimClient(r.fwd, r.tun, LOOPBACK, server.port)

    // ---- inspection through the engine

    @Test fun allowedClientHelloIsForwardedWholeAndTheAnswerComes_back() {
        val server = LoopbackServer(reply = { "SERVER-HELLO".toByteArray() }).track()
        val r = rig(server, "tls")
        val hello = Samples.sni["a2.wf-test.example"]!!
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendSplit(hello, 1360)
        assertTrue(c.pump(3000) { String(c.receivedBytes()) == "SERVER-HELLO" })
        assertArrayEquals(hello, server.receivedBytes())
        assertEquals(1, r.counters["allowed"]); assertEquals(1, r.counters["verdict_sni"])
    }

    @Test fun blockedNameGetsAnRstAndNothingReachesTheServer() {
        val server = LoopbackServer().track()
        val r = rig(server, "tls")
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendSplit(Samples.sni["a1.wf-test.example"]!!, 1360)
        assertTrue(c.pump(3000) { c.gotRst })
        Thread.sleep(200)
        assertEquals(0, server.receivedBytes().size)
        assertEquals(1, r.counters["blocked_veto"])
        assertTrue(server.peerClosedInput || server.accepted.get() == 1) // upstream was closed without data
        assertTrue(waitFor { r.fwd.tcpFlowCount == 0 })
    }

    @Test fun everySampleIsDecidedByItsOwnNameWhenSplitAtEveryInterestingOffset() {
        val server = LoopbackServer().track()
        val r = rig(server, "tls")
        for ((name, bytes) in Samples.sni) {
            for (cut in listOf(1, 5, 6, 169, 1360, bytes.size - 1)) {
                val before = r.counters["blocked_veto"]
                val c = client(r, server)
                assertTrue(c.connect())
                c.sendSplit(bytes, cut)
                if (name == "a1.wf-test.example") {
                    assertTrue("$name cut $cut", c.pump(3000) { c.gotRst })
                    assertEquals(before + 1, r.counters["blocked_veto"])
                } else {
                    c.pump(300)
                    assertFalse("$name cut $cut must not be reset", c.gotRst)
                    c.sendRst()
                }
            }
        }
    }

    @Test fun oneByteSegmentsAreReassembled() {
        val server = LoopbackServer().track()
        val r = rig(server, "tls")
        val bytes = Samples.sni["a3.wf-test.example"]!!
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendData(bytes, chunk = 1)
        assertTrue(waitFor { server.receivedBytes().size == bytes.size })
        assertArrayEquals(bytes, server.receivedBytes())
        assertFalse(c.gotRst)
    }

    @Test fun namelessTlsIsBlocked() {
        val server = LoopbackServer().track()
        val r = rig(server, "tls")
        for (hello in Samples.noSni) {
            val c = client(r, server)
            assertTrue(c.connect())
            c.sendSplit(hello, 1360)
            assertTrue(c.pump(3000) { c.gotRst })
        }
        assertEquals(2, r.counters["verdict_no-sni"]); assertEquals(2, r.counters["blocked_noname"])
        assertEquals(0, server.receivedBytes().size)
    }

    @Test fun namelessIsAllowedOnlyWhenTheConfigSaysSo() {
        val server = LoopbackServer(reply = { "x".toByteArray() }).track()
        val r = rig(server, "tls", mut = { it.copy(noNameBlocks = false) })
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendSplit(Samples.noSni[0], 1360)
        assertTrue(c.pump(3000) { c.receivedBytes().isNotEmpty() })
        assertFalse(c.gotRst)
    }

    @Test fun nonTlsBytesOnATlsPortAreBlocked() {
        val server = LoopbackServer().track()
        val r = rig(server, "tls")
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendData("GET / HTTP/1.1\r\nHost: ok.example\r\n\r\n".toByteArray())
        assertTrue(c.pump(3000) { c.gotRst })
        assertEquals(1, r.counters["verdict_not-tls"])
    }

    @Test fun httpHostIsChecked() {
        val server = LoopbackServer(reply = { "HTTP/1.1 200 OK\r\n\r\n".toByteArray() }).track()
        val r = rig(server, "http")
        val ok = client(r, server)
        assertTrue(ok.connect())
        ok.sendSplit(Samples.http, 20)
        assertTrue(ok.pump(3000) { ok.receivedBytes().isNotEmpty() })
        assertEquals(1, r.counters["verdict_host"])

        val bad = client(r, server)
        assertTrue(bad.connect())
        bad.sendData("GET / HTTP/1.1\r\nHost: Blocked.WF-Test.example:80\r\n\r\n".toByteArray())
        assertTrue(bad.pump(3000) { bad.gotRst })
        val noHost = client(r, server)
        assertTrue(noHost.connect())
        noHost.sendData("GET / HTTP/1.0\r\n\r\n".toByteArray())
        assertTrue(noHost.pump(3000) { noHost.gotRst })
        assertEquals(1, r.counters["verdict_no-host"])
    }

    @Test fun finBeforeANameIsBlocked() {
        val server = LoopbackServer().track()
        val r = rig(server, "tls")
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendData(Samples.sni["a2.wf-test.example"]!!.copyOf(100))
        c.sendFin()
        assertTrue(c.pump(3000) { c.gotRst })
        assertEquals(1, r.counters["verdict_fin-before-name"])
        assertEquals(0, server.receivedBytes().size)
    }

    @Test fun stalledClientHitsTheHoldTimeout() {
        val server = LoopbackServer().track()
        val r = rig(server, "tls", mut = { it.copy(holdTimeoutMs = 400) })
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendData(Samples.sni["a2.wf-test.example"]!!.copyOf(300))
        assertTrue(c.pump(3000) { c.gotRst })
        assertEquals(1, r.counters["hold_timeout"]); assertEquals(1, r.counters["verdict_timeout"])
    }

    @Test fun aVetoThatThrowsBlocks() {
        val server = LoopbackServer().track()
        val veto = object : HostVeto {
            override fun blocks(host: String): Boolean = throw IllegalStateException("rules not loaded")
            override fun reload() = Unit
        }
        val r = rig(server, "tls", veto = veto)
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendSplit(Samples.sni["a2.wf-test.example"]!!, 1360)
        assertTrue(c.pump(3000) { c.gotRst })
        assertEquals(1, r.counters["veto_error"])
    }

    @Test fun reloadAppliesNewRulesToNewConnections() {
        val server = LoopbackServer(reply = { "x".toByteArray() }).track()
        val rules = SuffixListVeto(emptyList())
        val r = rig(server, "tls", veto = rules)
        val hello = Samples.sni["a4.wf-test.example"]!!
        val c1 = client(r, server)
        assertTrue(c1.connect()); c1.sendData(hello)
        assertTrue(c1.pump(3000) { c1.receivedBytes().isNotEmpty() })
        rules.replace(listOf("a4.wf-test.example"))
        r.fwd.reloadVeto()
        val c2 = client(r, server)
        assertTrue(c2.connect()); c2.sendData(hello)
        assertTrue(c2.pump(3000) { c2.gotRst })
        assertEquals(1, r.counters["veto_reloads"])
    }

    // ---- port policy

    @Test fun tcp53IsRefusedWithRst() {
        val server = LoopbackServer().track()
        val r = rig(server, "none")
        val c = SimClient(r.fwd, r.tun, LOOPBACK, 53)
        assertFalse(c.connect())
        assertTrue(c.gotRstAfterSyn)
        assertEquals(1, r.counters["tcp53_refused"])
        assertEquals(0, server.accepted.get())
    }

    // The test server's port stands in for 853; the allowed DoT host is a name of the sample hellos. The veto blocks a1 and is
    // never asked for DoT: a1 as the allowed host still relays.
    private fun dotRig(server: LoopbackServer, allowed: String = "a2.wf-test.example") =
        rig(server, "none", mut = { it.copy(tlsPorts = emptySet(), dotPorts = setOf(server.port), dotAllowedHost = allowed) })

    @Test fun port853IsRelayedOnlyWhenTheSniIsTheDevicesPrivateDnsHost() {
        val server = LoopbackServer(reply = { "DOT-REPLY".toByteArray() }).track()
        val r = dotRig(server)
        val hello = Samples.sni["a2.wf-test.example"]!!
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendSplit(hello, 1360)
        assertTrue(c.pump(3000) { String(c.receivedBytes()) == "DOT-REPLY" })
        assertArrayEquals(hello, server.receivedBytes())
        assertEquals(1, r.counters["tcp853_relayed"]); assertEquals(0, r.counters["tcp853_blocked"])
    }

    @Test fun port853WithAnotherProviderSniIsResetAndNothingReachesTheServer() {
        val server = LoopbackServer().track()
        val r = dotRig(server)
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendSplit(Samples.sni["a3.wf-test.example"]!!, 1360)
        assertTrue(c.pump(3000) { c.gotRst })
        Thread.sleep(200)
        assertEquals(0, server.receivedBytes().size)
        assertEquals(1, r.counters["tcp853_blocked"]); assertEquals(0, r.counters["tcp853_relayed"])
    }

    @Test fun port853WithoutAnSniOrNotTlsIsReset() {
        for (bytes in Samples.noSni + listOf("not tls at all, padded to look like data".toByteArray())) {
            val server = LoopbackServer().track()
            val r = dotRig(server)
            val c = client(r, server)
            assertTrue(c.connect())
            c.sendData(bytes)
            assertTrue(c.pump(3000) { c.gotRst })
            Thread.sleep(100)
            assertEquals(0, server.receivedBytes().size)
            assertEquals(1, r.counters["tcp853_blocked"])
        }
    }

    @Test fun port853DecisionDoesNotAskTheVetoSoAPauseCannotOpenOtherProviders() {
        val server = LoopbackServer().track()
        val r = rig(server, "none", veto = SuffixListVeto(emptyList()),
            mut = { it.copy(tlsPorts = emptySet(), dotPorts = setOf(server.port), dotAllowedHost = "a2.wf-test.example") })
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendSplit(Samples.sni["a4.wf-test.example"]!!, 1360) // the veto allows every name, DoT still resets it
        assertTrue(c.pump(3000) { c.gotRst })
        assertEquals(0, r.counters["allowed"])
    }

    @Test fun realPort853IsInspectedAndTheDefaultHostIsTheDevicesDnsHost() {
        val cfg = ForwarderConfig()
        assertTrue(853 in cfg.dotPorts)
        assertFalse(853 in cfg.tcpRefusedPorts); assertFalse(853 in cfg.tlsPorts); assertFalse(853 in cfg.httpPorts)
        assertEquals("family.cloudflare-dns.com", cfg.dotAllowedHost)
        assertTrue(53 in cfg.tcpRefusedPorts); assertTrue(443 in cfg.udpRejectedPorts)
    }

    @Test fun connectionRefusedUpstreamGivesTheAppAnRst() {
        val server = LoopbackServer().track()
        val port = server.port
        server.close()
        val r = rig(server, "none")
        val c = SimClient(r.fwd, r.tun, LOOPBACK, port)
        assertFalse(c.connect())
        assertTrue(c.gotRstAfterSyn)
        assertTrue(r.counters["tcp_connect_fail"] >= 1)
    }

    // ---- data path

    @Test fun largeDownloadArrivesIntactWithBackpressure() {
        val payload = ByteArray(3_000_000).also { Random(7).nextBytes(it) }
        val server = LoopbackServer(reply = { payload }).track()
        val r = rig(server, "none")
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendData("go".toByteArray())
        assertTrue(c.pump(30000) { c.received.size() == payload.size })
        assertArrayEquals(md5(payload), md5(c.receivedBytes()))
    }

    @Test fun largeUploadArrivesIntact() {
        val payload = ByteArray(1_500_000).also { Random(9).nextBytes(it) }
        val server = LoopbackServer().track()
        val r = rig(server, "none")
        val c = client(r, server)
        assertTrue(c.connect())
        var sent = 0
        // the app obeys the window we advertise: feed in slices and let the engine drain
        while (sent < payload.size) {
            val n = minOf(32 * 1460, payload.size - sent)
            c.sendData(payload.copyOfRange(sent, sent + n))
            sent += n
            c.pump(2000) { server.receivedBytes().size >= sent - 60000 }
        }
        assertTrue(waitFor(15000) { server.receivedBytes().size == payload.size })
        assertArrayEquals(md5(payload), md5(server.receivedBytes()))
    }

    @Test fun halfCloseClientFinThenServerAnswersAndCloses() {
        val server = LoopbackServer(reply = { "bye".toByteArray() }, closeAfterReply = false).track()
        val r = rig(server, "none")
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendData("req".toByteArray())
        c.sendFin()
        assertTrue(c.pump(3000) { c.receivedBytes().size == 3 })
        assertTrue("server sees the FIN as end of input", waitFor { server.peerClosedInput })
    }

    @Test fun serverCloseSendsFinAndTheFlowEndsWhenTheClientClosesToo() {
        val server = LoopbackServer(reply = { "bye".toByteArray() }, closeAfterReply = true).track()
        val r = rig(server, "none")
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendData("req".toByteArray())
        assertTrue(c.pump(3000) { c.gotFin })
        assertEquals("bye", String(c.receivedBytes()))
        c.sendFin()
        c.pump(500)
        assertTrue(waitFor { r.fwd.tcpFlowCount == 0 })
    }

    @Test fun lostSegmentToTheAppIsRetransmitted() {
        val server = LoopbackServer(reply = { "payload-data".toByteArray() }).track()
        val r = rig(server, "none")
        val c = client(r, server)
        assertTrue(c.connect())
        c.dropData = 1
        c.sendData("go".toByteArray())
        assertTrue(c.pump(5000) { c.receivedBytes().size == 12 })
        assertTrue(r.counters["tcp_retx"] >= 1)
        assertEquals("payload-data", String(c.receivedBytes()))
    }

    @Test fun outOfOrderSegmentIsNotAcceptedAndTheGapGetsADuplicateAck() {
        val server = LoopbackServer().track()
        val r = rig(server, "none")
        val c = client(r, server)
        assertTrue(c.connect())
        val skipped = c.seq
        c.seq += 5 // a segment "lost": the next one arrives with a gap
        c.sendData("later".toByteArray())
        c.pump(300)
        assertEquals(0, server.receivedBytes().size)
        c.seq = skipped
        c.sendData("first".toByteArray())
        c.sendData("later".toByteArray())
        assertTrue(waitFor { server.receivedBytes().size == 10 })
        assertEquals("firstlater", String(server.receivedBytes()))
    }

    @Test fun duplicateSynRetransmitGetsTheSynAckAgain() {
        val server = LoopbackServer().track()
        val r = rig(server, "none")
        val c = client(r, server)
        assertTrue(c.connect())
        c.resendSyn() // the app never saw our SYN-ACK
        val p = r.tun.poll(2000)!!
        val s = Packets.parseTcp(p)!!
        assertTrue(s.has(FLAG_SYN) && s.has(FLAG_ACK))
        assertEquals(1, r.fwd.tcpFlowCount)
    }

    @Test fun clientRstClosesTheUpstream() {
        val server = LoopbackServer().track()
        val r = rig(server, "none")
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendData("x".toByteArray())
        c.sendRst()
        assertTrue(waitFor { r.fwd.tcpFlowCount == 0 })
        assertTrue(waitFor { server.peerClosedInput })
    }

    @Test fun segmentsForUnknownFlowsGetRst() {
        val server = LoopbackServer().track()
        val r = rig(server, "none")
        val p = Packets.buildTcp(4, byteArrayOf(10, 8, 0, 2), 55555, LOOPBACK, server.port, 100, 200, FLAG_ACK, 100, 0, "x".toByteArray(), 0, 1)
        r.fwd.submit(p)
        val reply = r.tun.poll(2000)
        assertNotNull(reply)
        assertTrue(Packets.parseTcp(reply!!)!!.has(FLAG_RST))
    }

    @Test fun flowCapRejectsNewConnections() {
        val server = LoopbackServer().track()
        val r = rig(server, "none", mut = { it.copy(maxTcpFlows = 2) })
        val a = client(r, server); val b = client(r, server); val c = client(r, server)
        assertTrue(a.connect()); assertTrue(b.connect())
        assertFalse(c.connect())
        assertEquals(1, r.counters["flow_cap_rejected"])
    }

    @Test fun idleFlowsAreClosedWithAnRst() {
        val server = LoopbackServer().track()
        val r = rig(server, "none", mut = { it.copy(tcpIdleMs = 400) })
        val c = client(r, server)
        assertTrue(c.connect())
        assertTrue(c.pump(3000) { c.gotRst })
        assertTrue(waitFor { r.fwd.tcpFlowCount == 0 })
    }

    @Test fun ipv6FlowsAreForwardedAndInspectedToo() {
        assumeTrue(java.net.InetSocketAddress(0).isLoopbackV6Available())
        val server = LoopbackServer(reply = { "v6".toByteArray() }, bind = "::1").track()
        val r = rig(server, "tls")
        val ok = SimClient(r.fwd, r.tun, LOOPBACK6, server.port, src = ByteArray(16).also { it[0] = 0xfd.toByte(); it[15] = 2 })
        assertTrue(ok.connect())
        ok.sendSplit(Samples.sni["a2.wf-test.example"]!!, 1360)
        assertTrue(ok.pump(3000) { String(ok.receivedBytes()) == "v6" })
        val bad = SimClient(r.fwd, r.tun, LOOPBACK6, server.port, src = ByteArray(16).also { it[0] = 0xfd.toByte(); it[15] = 2 })
        assertTrue(bad.connect())
        bad.sendSplit(Samples.sni["a1.wf-test.example"]!!, 1360)
        assertTrue(bad.pump(3000) { bad.gotRst })
    }

    // ---- protect rule

    @Test fun whenProtectFailsNothingIsEverConnected() {
        val server = LoopbackServer().track()
        val failing = object : Protector {
            override fun protect(socket: java.net.Socket) = false
            override fun protect(socket: DatagramSocket) = false
        }
        val r = rig(server, "none", protector = failing)
        val c = client(r, server)
        assertFalse(c.connect())
        assertTrue(c.gotRstAfterSyn)
        Thread.sleep(200)
        assertEquals(0, server.accepted.get())
        assertEquals(1, r.counters["protect_failed"])
    }

    @Test fun everyUpstreamSocketIsProtectedBeforeItConnects() {
        val server = LoopbackServer(reply = { "x".toByteArray() }).track()
        val seen = mutableListOf<Boolean>() // was the socket bound when protect() was called
        val spy = object : Protector {
            override fun protect(socket: java.net.Socket): Boolean { seen += socket.isBound && !socket.isConnected; return true }
            override fun protect(socket: DatagramSocket): Boolean { seen += socket.isBound && !socket.isConnected; return true }
        }
        val r = rig(server, "none", protector = spy)
        val c = client(r, server)
        assertTrue(c.connect())
        c.sendData("a".toByteArray())
        c.pump(1000) { c.receivedBytes().isNotEmpty() }
        assertEquals(listOf(true), seen)
    }

    // ---- UDP

    @Test fun udp443IsRejectedWithIcmpPortUnreachableAndNoSocketIsOpened() {
        val server = LoopbackServer().track()
        val r = rig(server, "none")
        val raw = Packets.buildUdp(4, byteArrayOf(10, 8, 0, 2), 50001, LOOPBACK, 443, ByteArray(1200), 0, 1200)
        r.fwd.submit(raw)
        val reply = r.tun.poll(2000)!!
        assertEquals(PROTO_ICMP, reply.proto)
        assertEquals(3, reply.buf[reply.l4Off].toInt()); assertEquals(3, reply.buf[reply.l4Off + 1].toInt())
        assertEquals(1, r.counters["udp443_rejected"])
        assertEquals(0, r.fwd.udpFlowCount)
    }

    @Test fun udp443OverIpv6IsRejectedWithIcmpv6() {
        val server = LoopbackServer().track()
        val r = rig(server, "none")
        val src = ByteArray(16).also { it[0] = 0xfd.toByte(); it[15] = 2 }
        r.fwd.submit(Packets.buildUdp(6, src, 50001, LOOPBACK6, 443, ByteArray(100), 0, 100))
        val reply = r.tun.poll(2000)!!
        assertEquals(PROTO_ICMPV6, reply.proto)
        assertTrue(Packets.l4Valid(reply))
        assertEquals(1, r.counters["udp443_rejected"])
    }

    @Test fun udpIsRelayedBothWays() {
        val echo = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).track()
        val t = Thread {
            val buf = ByteArray(2000)
            while (!echo.isClosed) {
                val p = DatagramPacket(buf, buf.size)
                try { echo.receive(p) } catch (e: Exception) { break }
                echo.send(DatagramPacket(p.data, 0, p.length, p.socketAddress))
            }
        }.apply { isDaemon = true; start() }
        val server = LoopbackServer().track()
        val r = rig(server, "none")
        val data = "udp payload".toByteArray()
        r.fwd.submit(Packets.buildUdp(4, byteArrayOf(10, 8, 0, 2), 50002, LOOPBACK, echo.localPort, data, 0, data.size))
        val reply = r.tun.poll(3000)!!
        val u = Packets.parseUdp(reply)!!
        assertEquals("udp payload", String(reply.buf, u.dataOff, u.dataLen))
        assertEquals(50002, u.dstPort); assertEquals(echo.localPort, u.srcPort)
        assertTrue(Packets.l4Valid(reply))
        assertArrayEquals(LOOPBACK, reply.src)
        assertEquals(1, r.fwd.udpFlowCount)
        t.interrupt()
    }

    // ---- DNS: every UDP datagram to port 53 goes to the family resolver

    /** A stand-in for a family resolver: answers "FAMILY:<query>" (or stays silent), and counts the queries it saw. */
    private inner class FakeResolver(bind: String, port: Int = 0, val silent: Boolean = false) {
        val socket = DatagramSocket(port, InetAddress.getByName(bind)).track()
        val queries = java.util.concurrent.atomic.AtomicInteger()
        init {
            Thread {
                val buf = ByteArray(512)
                while (!socket.isClosed) {
                    val p = DatagramPacket(buf, buf.size)
                    try { socket.receive(p) } catch (e: Exception) { break }
                    queries.incrementAndGet()
                    if (silent) continue
                    val ans = "FAMILY:".toByteArray() + p.data.copyOf(p.length)
                    socket.send(DatagramPacket(ans, ans.size, p.socketAddress))
                }
            }.apply { isDaemon = true; start() }
        }
        val port: Int get() = socket.localPort
    }

    private val appV4 = byteArrayOf(10, 8, 0, 2)

    private fun dnsRig(resolvers: List<InetAddress>, port: Int, idleMs: Long = 5000): Rig {
        val server = LoopbackServer().track()
        return rig(server, "none", mut = { it.copy(familyDns = resolvers, dnsUpstreamPort = port, dnsIdleMs = idleMs) })
    }

    private fun answer(r: Rig): Pair<String, IpPacket> {
        val reply = r.tun.poll(3000)!!
        val u = Packets.parseUdp(reply)!!
        return String(reply.buf, u.dataOff, u.dataLen) to reply
    }

    @Test fun dnsToTheVirtualDnsAddressGoesToTheFamilyResolverAndTheAnswerComesFromTheAskedAddress() {
        val family = FakeResolver("127.0.0.1")
        val r = dnsRig(listOf(InetAddress.getByName("127.0.0.1")), family.port)
        val tunDns = byteArrayOf(10, 8, 0, 1)
        r.fwd.submit(Packets.buildUdp(4, appV4, 50004, tunDns, 53, "q1".toByteArray(), 0, 2))
        val (text, reply) = answer(r)
        assertEquals("FAMILY:q1", text)
        assertArrayEquals(tunDns, reply.src)
        assertEquals(53, Packets.parseUdp(reply)!!.srcPort)
        assertEquals(1, family.queries.get())
    }

    @Test fun dnsToAnyOtherAddressIsRedirectedToTheFamilyResolverToo() {
        val family = FakeResolver("127.0.0.1")
        val r = dnsRig(listOf(InetAddress.getByName("127.0.0.1")), family.port)
        val google = byteArrayOf(8, 8, 8, 8)
        val chosen = byteArrayOf(9, 9, 9, 9)
        r.fwd.submit(Packets.buildUdp(4, appV4, 50010, google, 53, "g".toByteArray(), 0, 1))
        r.fwd.submit(Packets.buildUdp(4, appV4, 50011, chosen, 53, "c".toByteArray(), 0, 1))
        val seen = mutableMapOf<String, ByteArray>()
        repeat(2) { val (t, p) = answer(r); seen[t] = p.src }
        assertArrayEquals(google, seen["FAMILY:g"])
        assertArrayEquals(chosen, seen["FAMILY:c"])
        assertEquals(2, family.queries.get())
    }

    @Test fun dnsToAnIpv6AddressIsRedirectedAndAnsweredFromThatAddress() {
        val family = FakeResolver("127.0.0.1")
        val r = dnsRig(listOf(InetAddress.getByName("127.0.0.1")), family.port)
        val src = ByteArray(16).also { it[0] = 0xfd.toByte(); it[15] = 2 }
        val dst = InetAddress.getByName("2001:4860:4860::8888").address
        r.fwd.submit(Packets.buildUdp(6, src, 50012, dst, 53, "v6".toByteArray(), 0, 2))
        val (text, reply) = answer(r)
        assertEquals("FAMILY:v6", text)
        assertArrayEquals(dst, reply.src)
        assertTrue(Packets.l4Valid(reply))
    }

    @Test fun theDefaultResolversAreTheFamilyAddressesOfTheDeviceDnsProvider() {
        val cfg = ForwarderConfig()
        assertEquals(listOf("1.1.1.3", "1.0.0.3", "2606:4700:4700:0:0:0:0:1113", "2606:4700:4700:0:0:0:0:1003"),
            cfg.familyDns.map { it.hostAddress })
        assertEquals(53, cfg.dnsUpstreamPort)
    }

    @Test fun aResolverThatNeverAnswersMakesTheNextQueriesUseTheNextAddress() {
        val silent = FakeResolver("127.0.0.1", silent = true)
        val second = FakeResolver("127.0.0.2", silent.port)
        val r = dnsRig(listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("127.0.0.2")), silent.port, idleMs = 300)
        val tunDns = byteArrayOf(10, 8, 0, 1)
        r.fwd.submit(Packets.buildUdp(4, appV4, 50020, tunDns, 53, "a".toByteArray(), 0, 1))
        assertTrue(waitFor { silent.queries.get() == 1 })
        assertTrue(waitFor { r.counters["dns_failover"] == 1L })
        r.fwd.submit(Packets.buildUdp(4, appV4, 50021, tunDns, 53, "b".toByteArray(), 0, 1))
        assertEquals("FAMILY:b", answer(r).first)
        assertEquals(1, second.queries.get())
    }

    @Test fun udpToOtherPortsIsStillRelayedToTheAskedAddress() {
        val echo = FakeResolver("127.0.0.1")
        val family = FakeResolver("127.0.0.1")
        val r = dnsRig(listOf(InetAddress.getByName("127.0.0.1")), family.port)
        r.fwd.submit(Packets.buildUdp(4, appV4, 50030, LOOPBACK, echo.port, "x".toByteArray(), 0, 1))
        assertEquals("FAMILY:x", answer(r).first)
        assertEquals(0, family.queries.get())
    }

    @Test fun udpToAClosedPortReturnsIcmpPortUnreachable() {
        val closed = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).also { it.close() }
        val server = LoopbackServer().track()
        val r = rig(server, "none")
        val raw = Packets.buildUdp(4, byteArrayOf(10, 8, 0, 2), 50005, LOOPBACK, closed.localPort, ByteArray(10), 0, 10)
        r.fwd.submit(raw)
        // the first datagram opens the flow; the ICMP error surfaces on a later write or read
        Thread.sleep(200)
        r.fwd.submit(raw)
        val reply = r.tun.poll(3000)
        assertNotNull(reply)
        assertEquals(PROTO_ICMP, reply!!.proto)
    }

    @Test fun multicastAndMalformedPacketsAreDropped() {
        val server = LoopbackServer().track()
        val r = rig(server, "none")
        r.fwd.submit(Packets.buildUdp(4, byteArrayOf(10, 8, 0, 2), 5353, byteArrayOf(224.toByte(), 0, 0, 251.toByte()), 5353, ByteArray(10), 0, 10))
        r.fwd.submit(ByteArray(7) { 0x45 })
        assertTrue(waitFor { r.counters["dropped_nonunicast"] == 1L && r.counters["dropped_malformed"] == 1L })
        assertEquals(0, r.fwd.udpFlowCount)
    }

    @Test fun idleUdpFlowsExpire() {
        val echo = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).track()
        val server = LoopbackServer().track()
        val r = rig(server, "none", mut = { it.copy(udpIdleMs = 300) })
        r.fwd.submit(Packets.buildUdp(4, byteArrayOf(10, 8, 0, 2), 50006, LOOPBACK, echo.localPort, ByteArray(4), 0, 4))
        assertTrue(waitFor { r.fwd.udpFlowCount == 1 })
        assertTrue(waitFor { r.fwd.udpFlowCount == 0 })
    }

    private fun waitFor(ms: Long = 3000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (cond()) return true
            Thread.sleep(25)
        }
        return cond()
    }

    private fun md5(b: ByteArray) = MessageDigest.getInstance("MD5").digest(b)
}
