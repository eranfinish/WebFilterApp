package com.webfilter.agent.vpn

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PacketsTest {
    private val a4 = byteArrayOf(10, 8, 0, 2)
    private val b4 = byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)
    private val a6 = ByteArray(16).also { it[0] = 0xfd.toByte(); it[15] = 2 }
    private val b6 = ByteArray(16).also { it[0] = 0x26; it[1] = 0x06; it[15] = 0x11 }

    @Test fun tcpRoundTripV4AndV6WithValidChecksums() {
        for ((s, d, ver) in listOf(Triple(a4, b4, 4), Triple(a6, b6, 6))) {
            val data = "hello world".toByteArray()
            val raw = Packets.buildTcp(ver, s, 1234, d, 443, -5, 77, FLAG_SYN or FLAG_ACK, 4000, 1460, data, 0, data.size)
            val ip = Packets.parse(raw, raw.size)!!
            assertEquals(ver, ip.version)
            assertArrayEquals(s, ip.src); assertArrayEquals(d, ip.dst)
            assertTrue("checksum v$ver", Packets.l4Valid(ip))
            val t = Packets.parseTcp(ip)!!
            assertEquals(1234, t.srcPort); assertEquals(443, t.dstPort)
            assertEquals(-5, t.seq); assertEquals(77, t.ack); assertEquals(4000, t.window); assertEquals(1460, t.mss)
            assertTrue(t.has(FLAG_SYN) && t.has(FLAG_ACK) && !t.has(FLAG_FIN))
            assertEquals("hello world", String(raw, t.dataOff, t.dataLen))
        }
    }

    @Test fun udpRoundTripAndChecksumV4V6() {
        for ((s, d, ver) in listOf(Triple(a4, b4, 4), Triple(a6, b6, 6))) {
            val data = ByteArray(33) { it.toByte() }
            val raw = Packets.buildUdp(ver, s, 5353, d, 53, data, 0, data.size)
            val ip = Packets.parse(raw, raw.size)!!
            assertTrue(Packets.l4Valid(ip))
            val u = Packets.parseUdp(ip)!!
            assertEquals(5353, u.srcPort); assertEquals(53, u.dstPort)
            assertArrayEquals(data, raw.copyOfRange(u.dataOff, u.dataOff + u.dataLen))
        }
    }

    @Test fun ipv4HeaderChecksumVerifies() {
        val raw = Packets.buildTcp(4, a4, 1, b4, 2, 0, 0, FLAG_ACK, 10, 0, null, 0, 0)
        assertEquals(0, Packets.fold(Packets.sum(raw, 0, 20)))
    }

    @Test fun portUnreachableForUdpV4QuotesTheOriginal() {
        val raw = Packets.buildUdp(4, a4, 50000, b4, 443, ByteArray(40), 0, 40)
        val orig = Packets.parse(raw, raw.size)!!
        val icmp = Packets.buildPortUnreachable(orig)
        val ip = Packets.parse(icmp, icmp.size)!!
        assertEquals(PROTO_ICMP, ip.proto)
        assertArrayEquals(b4, ip.src); assertArrayEquals(a4, ip.dst)
        assertEquals(3, icmp[ip.l4Off].toInt()); assertEquals(3, icmp[ip.l4Off + 1].toInt())
        assertEquals(0, Packets.fold(Packets.sum(icmp, ip.l4Off, ip.l4Len)))
        // quoted: original IP header + first 8 bytes of UDP
        assertArrayEquals(raw.copyOfRange(0, 28), icmp.copyOfRange(ip.l4Off + 8, ip.l4Off + 8 + 28))
    }

    @Test fun portUnreachableForUdpV6HasValidChecksum() {
        val raw = Packets.buildUdp(6, a6, 50000, b6, 443, ByteArray(40), 0, 40)
        val icmp = Packets.buildPortUnreachable(Packets.parse(raw, raw.size)!!)
        val ip = Packets.parse(icmp, icmp.size)!!
        assertEquals(PROTO_ICMPV6, ip.proto)
        assertEquals(1, icmp[ip.l4Off].toInt()); assertEquals(4, icmp[ip.l4Off + 1].toInt())
        assertTrue(Packets.l4Valid(ip))
        assertArrayEquals(a6, ip.dst)
    }

    @Test fun malformedAndFragmentedPacketsAreRecognized() {
        assertNull(Packets.parse(ByteArray(0), 0))
        assertNull(Packets.parse(byteArrayOf(0x45, 0, 0, 20), 4))
        assertNull(Packets.parse(ByteArray(40) { 0x20 }, 40)) // version 2
        val raw = Packets.buildUdp(4, a4, 1, b4, 2, ByteArray(10), 0, 10)
        raw[6] = (raw[6].toInt() or 0x20).toByte() // MF
        assertTrue(Packets.parse(raw, raw.size)!!.fragment)
        val truncated = Packets.buildUdp(4, a4, 1, b4, 2, ByteArray(10), 0, 10)
        assertNull(Packets.parse(truncated, truncated.size - 3))
    }

    @Test fun ipv6ExtensionHeadersAreSkipped() {
        val tcp = Packets.buildTcp(6, a6, 1, b6, 2, 0, 0, FLAG_SYN, 100, 0, null, 0, 0)
        // insert an 8-byte destination-options header (60) between the IPv6 header and TCP
        val withExt = ByteArray(tcp.size + 8)
        System.arraycopy(tcp, 0, withExt, 0, 40)
        withExt[6] = 60
        withExt[40] = PROTO_TCP.toByte() // next header
        withExt[41] = 0 // length: 8 bytes
        System.arraycopy(tcp, 40, withExt, 48, tcp.size - 40)
        Packets.put16(withExt, 4, tcp.size - 40 + 8)
        val ip = Packets.parse(withExt, withExt.size)!!
        assertEquals(PROTO_TCP, ip.proto)
        assertEquals(48, ip.l4Off)
        assertNotNull(Packets.parseTcp(ip))
    }

    @Test fun tcpWithoutMssOptionParsesAsZero() {
        val raw = Packets.buildTcp(4, a4, 1, b4, 2, 0, 0, FLAG_ACK, 100, 0, null, 0, 0)
        assertEquals(0, Packets.parseTcp(Packets.parse(raw, raw.size)!!)!!.mss)
    }
}

class FlowInspectorTest {
    private fun tls(bytes: ByteArray, vararg cuts: Int): Inspection {
        val ins = FlowInspector(FlowInspector.Kind.TLS)
        val pts = (listOf(0) + cuts.toList() + listOf(bytes.size)).distinct().sorted()
        var r: Inspection = Inspection.NeedMore
        for (i in 0 until pts.size - 1) {
            r = ins.feed(bytes, pts[i], pts[i + 1] - pts[i])
            if (i < pts.size - 2) assertEquals("no early verdict at cut $i", Inspection.NeedMore, r)
        }
        return r
    }

    private fun http(text: String): Inspection =
        FlowInspector(FlowInspector.Kind.HTTP).let { val b = text.toByteArray(Charsets.ISO_8859_1); it.feed(b, 0, b.size) }

    @Test fun everyRealClientHelloYieldsItsSni() {
        for ((name, bytes) in Samples.sni) {
            assertEquals(Inspection.Done(NameSource.SNI, name), tls(bytes))
        }
    }

    @Test fun samplesAreInTheSizeRangeThatNeedsReassembly() {
        // Chrome/Edge hellos are > 1 MSS-ish of a first segment in practice: they need more than one segment (A0.27).
        for (b in Samples.sni.values) assertTrue(b.size in 1500..2400)
    }

    @Test fun clientHelloSplitAtManyOffsetsGivesNoEarlyVerdict() {
        for ((name, bytes) in Samples.sni) {
            val cuts = listOf(1, 2, 5, 6, 9, 43, 100, 169, 700, 1360, bytes.size - 1)
            for (c in cuts) assertEquals("$name cut $c", Inspection.Done(NameSource.SNI, name), tls(bytes, c))
            // every pair of cuts around the SNI region
            assertEquals(Inspection.Done(NameSource.SNI, name), tls(bytes, 1360, bytes.size - 1))
        }
    }

    @Test fun oneByteAtATimeNeverDecidesBeforeTheLastByte() {
        val (name, bytes) = Samples.sni.entries.first()
        val ins = FlowInspector(FlowInspector.Kind.TLS)
        for (i in bytes.indices) {
            val r = ins.feed(bytes, i, 1)
            if (i < bytes.size - 1) assertEquals("byte $i", Inspection.NeedMore, r)
            else assertEquals(Inspection.Done(NameSource.SNI, name), r)
        }
    }

    @Test fun firstSegmentOnlyIsNotEnough() {
        // The A0.27 finding: reading only the first segment would have let this through.
        val (_, bytes) = Samples.sni.entries.first()
        val ins = FlowInspector(FlowInspector.Kind.TLS)
        assertEquals(Inspection.NeedMore, ins.feed(bytes, 0, 1400))
    }

    @Test fun helloWithoutSniIsNoSni() {
        for (b in Samples.noSni) assertEquals(Inspection.Done(NameSource.NO_SNI, null), tls(b, 1360))
    }

    @Test fun nonTlsBytesAreDecidedAtTheFirstByte() {
        val ins = FlowInspector(FlowInspector.Kind.TLS)
        assertEquals(Inspection.Done(NameSource.NOT_TLS, null), ins.feed("GET / HTTP/1.1\r\n".toByteArray(), 0, 4))
        val ins2 = FlowInspector(FlowInspector.Kind.TLS)
        assertEquals(Inspection.Done(NameSource.NOT_TLS, null), ins2.feed(byteArrayOf(0x16, 0x01), 0, 2))
        val ins3 = FlowInspector(FlowInspector.Kind.TLS)
        assertEquals(Inspection.NeedMore, ins3.feed(byteArrayOf(0x16, 0x03), 0, 2))
    }

    @Test fun nonClientHelloHandshakeIsNotTls() {
        val rec = byteArrayOf(0x16, 0x03, 0x03, 0x00, 0x04, 0x02, 0x00, 0x00, 0x00) // ServerHello type
        assertEquals(Inspection.Done(NameSource.NOT_TLS, null), tls(rec))
    }

    @Test fun recordLargerThanTheLimitIsTooBig() {
        val hdr = byteArrayOf(0x16, 0x03, 0x01, 0x40, 0x01) // 16385
        assertEquals(Inspection.Done(NameSource.TOO_BIG, null), FlowInspector(FlowInspector.Kind.TLS).feed(hdr, 0, 5))
    }

    @Test fun helloContinuedInASecondRecordIsTooBig() {
        val b = Samples.sni.values.first().copyOf()
        // shrink the record length so the handshake message is longer than its record
        Packets.put16(b, 3, Packets.u16(b, 3) - 100)
        assertEquals(Inspection.Done(NameSource.TOO_BIG, null), tls(b.copyOf(5 + Packets.u16(b, 3))))
    }

    @Test fun maximumSizeRecordWaitsForAllBytes() {
        val ins = FlowInspector(FlowInspector.Kind.TLS)
        val b = ByteArray(5 + 16384)
        b[0] = 0x16; b[1] = 0x03; b[2] = 0x01; Packets.put16(b, 3, 16384); b[5] = 0x01
        assertEquals(Inspection.NeedMore, ins.feed(b, 0, b.size - 1))
        val last = ins.feed(b, b.size - 1, 1)
        assertTrue(last is Inspection.Done) // handshake length 0 > payload -> parse result, but it decided
    }

    @Test fun truncatedStructuresDoNotThrow() {
        val src = Samples.sni.values.first()
        for (cut in listOf(10, 50, 60, 120, 400)) {
            // a record whose length covers only `cut` bytes: the parser must reach a verdict without exceptions
            val b = src.copyOf(5 + cut)
            Packets.put16(b, 3, cut)
            val r = tls(b)
            assertTrue("cut $cut: $r", r is Inspection.Done)
        }
    }

    @Test fun finBeforeNameAndTimeoutAreVerdicts() {
        val ins = FlowInspector(FlowInspector.Kind.TLS)
        ins.feed(byteArrayOf(0x16, 0x03, 0x01), 0, 3)
        assertEquals(Inspection.Done(NameSource.FIN_BEFORE_NAME, null), ins.clientFin())
        assertEquals(Inspection.Done(NameSource.TIMEOUT, null), FlowInspector(FlowInspector.Kind.TLS).timeout())
    }

    @Test fun decidesOnceAndKeepsTheVerdict() {
        val (name, bytes) = Samples.sni.entries.first()
        val ins = FlowInspector(FlowInspector.Kind.TLS)
        ins.feed(bytes, 0, bytes.size)
        assertEquals(Inspection.Done(NameSource.SNI, name), ins.feed(byteArrayOf(1, 2, 3), 0, 3))
        assertEquals(Inspection.Done(NameSource.SNI, name), ins.clientFin())
    }

    // ---- HTTP

    @Test fun realBrowserRequestYieldsHost() {
        val ins = FlowInspector(FlowInspector.Kind.HTTP)
        assertEquals(Inspection.Done(NameSource.HOST, "h.wf-test.example"), ins.feed(Samples.http, 0, Samples.http.size))
    }

    @Test fun httpHeadSplitAtEveryOffsetWaitsForTheWholeHead() {
        val b = Samples.http
        val end = String(b, Charsets.ISO_8859_1).indexOf("\r\n\r\n") + 4
        for (cut in 1 until end) {
            val ins = FlowInspector(FlowInspector.Kind.HTTP)
            assertEquals("cut $cut", Inspection.NeedMore, ins.feed(b, 0, cut))
            assertEquals(Inspection.Done(NameSource.HOST, "h.wf-test.example"), ins.feed(b, cut, b.size - cut))
        }
    }

    @Test fun hostHeaderVariants() {
        assertEquals(Inspection.Done(NameSource.HOST, "example.org"), http("GET / HTTP/1.1\r\nhOsT:   Example.ORG:8080 \r\n\r\n"))
        assertEquals(Inspection.Done(NameSource.HOST, "example.org"), http("GET / HTTP/1.1\r\nHost: example.org.\r\n\r\n"))
        assertEquals(Inspection.Done(NameSource.HOST, "2001:db8::1"), http("GET / HTTP/1.1\r\nHost: [2001:db8::1]:80\r\n\r\n"))
        assertEquals(Inspection.Done(NameSource.HOST, "93.184.216.34"), http("GET / HTTP/1.1\r\nHost: 93.184.216.34\r\n\r\n"))
    }

    @Test fun absoluteFormTargetWinsOverHostHeader() {
        assertEquals(
            Inspection.Done(NameSource.HOST, "blocked.example"),
            http("GET http://blocked.example/x HTTP/1.1\r\nHost: allowed.example\r\n\r\n"),
        )
        assertEquals(
            Inspection.Done(NameSource.HOST, "proxy.example"),
            http("CONNECT proxy.example:443 HTTP/1.1\r\nHost: proxy.example:443\r\n\r\n"),
        )
    }

    @Test fun missingOrConflictingHostIsNoHost() {
        assertEquals(Inspection.Done(NameSource.NO_HOST, null), http("GET / HTTP/1.0\r\n\r\n"))
        assertEquals(Inspection.Done(NameSource.NO_HOST, null), http("GET / HTTP/1.1\r\nHost: a.example\r\nHost: b.example\r\n\r\n"))
        assertEquals(Inspection.Done(NameSource.NO_HOST, null), http("GET / HTTP/1.1\r\nHost: bad host!\r\n\r\n"))
        assertEquals(Inspection.Done(NameSource.NO_HOST, null), http("GET / HTTP/1.1\r\nHost:\r\n\r\n"))
    }

    @Test fun twoEqualHostHeadersAreFine() {
        assertEquals(Inspection.Done(NameSource.HOST, "a.example"), http("GET / HTTP/1.1\r\nHost: a.example\r\nHost: A.example\r\n\r\n"))
    }

    @Test fun nonHttpOnPort80IsNoHostImmediately() {
        val ins = FlowInspector(FlowInspector.Kind.HTTP)
        assertEquals(Inspection.Done(NameSource.NO_HOST, null), ins.feed(byteArrayOf(0x16, 0x03, 0x01), 0, 3))
        assertEquals(Inspection.Done(NameSource.NO_HOST, null), http("hello\r\n\r\n"))
    }

    @Test fun oversizeHeadIsTooBig() {
        val ins = FlowInspector(FlowInspector.Kind.HTTP)
        val head = ("GET / HTTP/1.1\r\nX: " + "a".repeat(9000)).toByteArray()
        assertEquals(Inspection.Done(NameSource.TOO_BIG, null), ins.feed(head, 0, head.size))
    }

    @Test fun headJustUnderTheLimitStillWorks() {
        val pad = "a".repeat(8192 - "GET / HTTP/1.1\r\nHost: x.example\r\nX: \r\n\r\n".length)
        val text = "GET / HTTP/1.1\r\nHost: x.example\r\nX: $pad\r\n\r\n"
        assertEquals(8192, text.length)
        assertEquals(Inspection.Done(NameSource.HOST, "x.example"), http(text))
    }

    @Test fun hostNormalization() {
        assertEquals("a.b-c_d.example", HostNames.normalize("A.B-c_d.Example.", false))
        assertNull(HostNames.normalize("", false))
        assertNull(HostNames.normalize("exa mple.com", false))
        assertNull(HostNames.normalize("bücher.example", false))
        assertNull(HostNames.normalize("a..b", false))
        assertNull(HostNames.normalize(".a", false))
        assertNull(HostNames.normalize("a".repeat(254), false))
        assertNull(HostNames.normalize("host:abc", true))
        assertNull(HostNames.normalize("[::1", true))
        assertFalse(HostNames.normalize("host:80", false) != null) // a port is not part of an SNI
    }
}

class VerdictPolicyTest {
    private fun policy(veto: HostVeto, noName: Boolean = true) = VerdictPolicy(veto, noName, Counters())

    @Test fun vetoDecidesNamedConnections() {
        val p = policy(SuffixListVeto(listOf("blocked.example")))
        assertTrue(p.blocks(Inspection.Done(NameSource.SNI, "blocked.example")))
        assertTrue(p.blocks(Inspection.Done(NameSource.SNI, "www.blocked.example")))
        assertFalse(p.blocks(Inspection.Done(NameSource.SNI, "notblocked.example")))
        assertFalse(p.blocks(Inspection.Done(NameSource.HOST, "ok.example")))
    }

    @Test fun nameless_blocksUnlessConfiguredOtherwise() {
        for (s in listOf(NameSource.NO_SNI, NameSource.NOT_TLS, NameSource.TOO_BIG, NameSource.NO_HOST, NameSource.FIN_BEFORE_NAME, NameSource.TIMEOUT)) {
            assertTrue(s.name, policy(SuffixListVeto(emptyList())).blocks(Inspection.Done(s, null)))
            assertFalse(s.name, policy(SuffixListVeto(emptyList()), noName = false).blocks(Inspection.Done(s, null)))
        }
    }

    @Test fun aThrowingVetoBlocksAndIsCounted() {
        val c = Counters()
        val p = VerdictPolicy(object : HostVeto {
            override fun blocks(host: String): Boolean = throw IllegalStateException("not loaded")
            override fun reload() = Unit
        }, true, c)
        assertTrue(p.blocks(Inspection.Done(NameSource.SNI, "a.example")))
        assertEquals(1, c["veto_error"])
        assertEquals(1, c["blocked_veto"])
    }

    @Test fun countersNameTheVerdictsNotTheHosts() {
        val c = Counters()
        val p = VerdictPolicy(SuffixListVeto(listOf("x.example")), true, c)
        p.blocks(Inspection.Done(NameSource.SNI, "x.example"))
        p.blocks(Inspection.Done(NameSource.NO_SNI, null))
        assertEquals(1, c["verdict_sni"]); assertEquals(1, c["verdict_no-sni"]); assertEquals(1, c["blocked_noname"])
        assertTrue(c.snapshot().keys.none { it.contains("example") })
    }

    @Test fun failClosedVetoBlocksEverything() {
        assertTrue(FailClosedVeto.blocks("anything.example"))
    }

    @Test fun suffixListVetoReplaceTakesEffect() {
        val v = SuffixListVeto(listOf("a.example"))
        assertTrue(v.blocks("x.a.example")); assertFalse(v.blocks("b.example"))
        v.replace(listOf("B.example."))
        assertFalse(v.blocks("a.example")); assertTrue(v.blocks("b.example"))
    }

    @Test fun debugFileVetoIsFailClosedWithoutFileAndReloads() {
        val f = java.io.File.createTempFile("wfveto", ".txt")
        f.delete()
        val v = DebugFileVeto(f)
        assertTrue(v.blocks("anything.example")) // no file yet
        f.writeText("blocked.example\n\n")
        v.reload()
        assertTrue(v.blocks("blocked.example")); assertFalse(v.blocks("ok.example"))
        f.delete()
    }
}
