package com.webfilter.spike.a026

import com.webfilter.spike.a026.dns.BlockRules
import com.webfilter.spike.a026.dns.DotMode
import com.webfilter.spike.a026.dns.NoName
import com.webfilter.spike.a026.dns.Policy
import com.webfilter.spike.a026.dns.TunnelConfig
import com.webfilter.spike.a026.net.FlowInspector
import com.webfilter.spike.a026.net.Http
import com.webfilter.spike.a026.net.Tls
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A0.27 veto layers. The ClientHello samples are real: captured from Edge (Chromium) on the dev PC by
 * tools/capture-hello.mjs (1740-1772 bytes, random extension order, server name "www1.veto-test.example").
 */
class VetoTest {
    private val name = "www1.veto-test.example"

    private fun samples(): List<Pair<String, ByteArray>> {
        val dir = listOf(File("app/src/test/resources/hello"), File("src/test/resources/hello")).first { it.isDirectory }
        return dir.listFiles()!!.filter { it.name.endsWith(".hex") }.sortedBy { it.name }.map { f ->
            val hex = f.readText().trim()
            f.name to ByteArray(hex.length / 2) { i -> hex.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
        }
    }

    /** Offset of the server_name extension in a ClientHello record (test helper, independent of Tls.sni). */
    private fun sniOffset(b: ByteArray): Int {
        fun u16(o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
        var o = 9 + 2 + 32
        o += 1 + (b[o].toInt() and 0xFF)
        o += 2 + u16(o)
        o += 1 + (b[o].toInt() and 0xFF)
        val end = o + 2 + u16(o)
        o += 2
        while (o + 4 <= end) {
            if (u16(o) == 0) return o
            o += 4 + u16(o + 2)
        }
        return -1
    }

    @AfterTest
    fun reset() {
        Policy.sni = false; Policy.http = false; Policy.noName = NoName.ALLOW
        BlockRules.blockedDomains = BlockRules.DEFAULT
    }

    @Test
    fun realChromiumHellosAreLargerThanOneSegment() {
        val s = samples()
        assertEquals(6, s.size)
        for ((f, b) in s) assertTrue(b.size > 1360, "$f is ${b.size} bytes, more than one 1360-byte segment (tun MTU 1400)")
        // At least one sample has its server name past the first segment: the first-segment check would miss it.
        assertTrue(s.any { (_, b) -> sniOffset(b) > 1360 }, "some sample has SNI after byte 1360")
    }

    @Test
    fun firstSegmentAloneMissesTheNameInSomeSamples() {
        var missed = 0
        for ((_, b) in samples()) if (Tls.sni(b, 1360) == null) missed++
        assertTrue(missed > 0, "the old first-segment check misses $missed of 6")
    }

    @Test
    fun inspectorReadsTheNameFromEverySampleWholeOrSplit() {
        for ((f, b) in samples()) {
            for (cut in listOf(1, 5, 100, 1000, 1360, 1400, b.size - 1)) {
                val insp = FlowInspector(FlowInspector.Kind.TLS)
                assertEquals(FlowInspector.Verdict.NeedMore, insp.add(b.copyOfRange(0, cut)), "$f cut $cut: first part")
                val v = assertIs<FlowInspector.Verdict.Done>(insp.add(b.copyOfRange(cut, b.size)), "$f cut $cut")
                assertEquals(name, v.name, "$f cut $cut")
                assertEquals("sni", v.why)
                assertEquals(b.size, v.bytes)
                assertEquals(2, v.segments)
            }
            val whole = assertIs<FlowInspector.Verdict.Done>(FlowInspector(FlowInspector.Kind.TLS).add(b))
            assertEquals(name, whole.name)
            assertEquals(1, whole.segments)
        }
    }

    @Test
    fun inspectorAcceptsThreeSegmentsAndExtraBytesAfterTheRecord() {
        val b = samples().first().second
        val insp = FlowInspector(FlowInspector.Kind.TLS)
        assertEquals(FlowInspector.Verdict.NeedMore, insp.add(b.copyOfRange(0, 600)))
        assertEquals(FlowInspector.Verdict.NeedMore, insp.add(b.copyOfRange(600, 1200)))
        val v = assertIs<FlowInspector.Verdict.Done>(insp.add(b.copyOfRange(1200, b.size) + byteArrayOf(0x14, 0x03, 0x03)))
        assertEquals(name, v.name)
        assertEquals(3, v.segments)
    }

    @Test
    fun nonTlsOn443IsDecidedAtOnceWithNoName() {
        val v = assertIs<FlowInspector.Verdict.Done>(FlowInspector(FlowInspector.Kind.TLS).add("GET / HTTP/1.1\r\n".toByteArray()))
        assertNull(v.name)
        assertEquals("not-tls", v.why)
    }

    @Test
    fun recordThatNeverCompletesStopsAtTheCap() {
        val insp = FlowInspector(FlowInspector.Kind.TLS, cap = 2000)
        val head = byteArrayOf(0x16, 0x03, 0x01, 0x3F, 0xFF.toByte()) // claims a 16383-byte record
        assertEquals(FlowInspector.Verdict.NeedMore, insp.add(head + ByteArray(1000)))
        val v = assertIs<FlowInspector.Verdict.Done>(insp.add(ByteArray(1000)))
        assertEquals("too-big", v.why)
        assertNull(v.name)
    }

    @Test
    fun httpHostIsReadAcrossSegments() {
        val req = "GET /wiki/X HTTP/1.1\r\nUser-Agent: t\r\nHost: En.Wikipedia.org:80\r\nAccept: */*\r\n\r\n".toByteArray()
        val insp = FlowInspector(FlowInspector.Kind.HTTP)
        assertEquals(FlowInspector.Verdict.NeedMore, insp.add(req.copyOfRange(0, 30)))
        val v = assertIs<FlowInspector.Verdict.Done>(insp.add(req.copyOfRange(30, req.size)))
        assertEquals("en.wikipedia.org", v.name)
        assertEquals("host", v.why)
    }

    @Test
    fun httpHeadWithoutHostGivesNoName() {
        val v = assertIs<FlowInspector.Verdict.Done>(FlowInspector(FlowInspector.Kind.HTTP).add("GET / HTTP/1.0\r\n\r\n".toByteArray()))
        assertNull(v.name)
        assertEquals("no-host", v.why)
        assertEquals("[::1]", Http.host("GET / HTTP/1.1\r\nHost: [::1]:8080\r\n"))
        assertNull(Http.host("not a request\r\nHost: x\r\n"))
    }

    @Test
    fun vetoBlocksListedNamesAndSubdomainsAndFollowsNoNamePolicy() {
        BlockRules.blockedDomains = listOf("veto-test.example")
        assertTrue(BlockRules.vetoBlocks(name))
        assertTrue(BlockRules.vetoBlocks("veto-test.example"))
        assertFalse(BlockRules.vetoBlocks("notveto-test.example"))
        assertFalse(BlockRules.vetoBlocks(null))
        Policy.noName = NoName.BLOCK
        assertTrue(BlockRules.vetoBlocks(null))
    }

    @Test
    fun tunnelConfigRoundTripsTheVetoSettings() {
        val c = TunnelConfig(DotMode.RELAY, addDns = true, sni = true, http = true, noName = NoName.BLOCK,
            block = listOf("wikipedia.org", "crypto.cloudflare.com"))
        assertEquals(c, TunnelConfig.parse(c.toText()))
        val old = TunnelConfig.parse("dot853=relay\naddDns=true\n") // an A0.26 file: veto off, default list
        assertFalse(old.sni)
        assertEquals(NoName.ALLOW, old.noName)
        assertEquals(BlockRules.DEFAULT, old.block)
        assertEquals(listOf("a.example", "b.example"), TunnelConfig.parseList(" A.example. , b.example,,"))
    }
}
