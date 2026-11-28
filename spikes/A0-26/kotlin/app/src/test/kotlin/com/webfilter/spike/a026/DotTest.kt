package com.webfilter.spike.a026

import com.webfilter.spike.a026.dns.DotMode
import com.webfilter.spike.a026.dns.FlowTally
import com.webfilter.spike.a026.dns.SynAction
import com.webfilter.spike.a026.dns.SynPolicy
import com.webfilter.spike.a026.dns.TunnelConfig
import com.webfilter.spike.a026.net.Tls
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A0.26: the 853 mode decision, SNI on port 853, the flow tallies and the tunnel config file. */
class DotTest {
    // ---- mode decision ----

    @Test
    fun port853FollowsTheMode() {
        assertEquals(SynAction.RELAY, SynPolicy.decide(853, DotMode.RELAY))
        assertEquals(SynAction.RST, SynPolicy.decide(853, DotMode.RST))
        assertEquals(SynAction.DROP, SynPolicy.decide(853, DotMode.DROP))
    }

    @Test
    fun tcp53IsAlwaysRefusedWhateverTheDotMode() {
        for (m in DotMode.entries) assertEquals(SynAction.RST, SynPolicy.decide(53, m), "mode $m")
    }

    @Test
    fun otherPortsAreRelayedWhateverTheDotMode() {
        for (m in DotMode.entries) {
            assertEquals(SynAction.RELAY, SynPolicy.decide(443, m))
            assertEquals(SynAction.RELAY, SynPolicy.decide(8853, m)) // not DoT: a plain port, relayed
        }
    }

    @Test
    fun modeParsingDefaultsToRelay() {
        assertEquals(DotMode.RELAY, DotMode.parse(null))
        assertEquals(DotMode.RELAY, DotMode.parse("relay"))
        assertEquals(DotMode.RELAY, DotMode.parse("nonsense"))
        assertEquals(DotMode.RST, DotMode.parse(" RST "))
        assertEquals(DotMode.DROP, DotMode.parse("drop"))
    }

    // ---- SNI on 853 ----

    @Test
    fun snilogIsWantedForDotAndHttps() {
        assertEquals(true, SynPolicy.logsSni(853))
        assertEquals(true, SynPolicy.logsSni(443))
        assertEquals(false, SynPolicy.logsSni(53))
    }

    @Test
    fun readsSniOfADotClientHello() {
        // A DoT session starts with a TLS ClientHello directly on the TCP stream (no length prefix).
        assertEquals("family.cloudflare-dns.com", Tls.sni(clientHello("family.cloudflare-dns.com"), clientHello("family.cloudflare-dns.com").size))
    }

    @Test
    fun dotPayloadWithoutHandshakeGivesNoSni() {
        val notTls = "GET / HTTP/1.1\r\n".toByteArray()
        assertNull(Tls.sni(notTls, notTls.size))
    }

    // ---- counters ----

    @Test
    fun flowTallyAddsFlowsAndBytesPerDirection() {
        val t = FlowTally()
        t.onFlow(); t.onFlow()
        t.onUp(517); t.onUp(64)
        t.onDown(1400)
        assertEquals(2L, t.flows())
        assertEquals(581L, t.up())
        assertEquals(1400L, t.down())
        assertEquals("flows=2 up=581 down=1400", t.line())
    }

    // ---- config file ----

    @Test
    fun configRoundTripsThroughItsTextForm() {
        val c = TunnelConfig(dot853 = DotMode.DROP, addDns = false)
        assertEquals(c, TunnelConfig.parse(c.toText()))
    }

    @Test
    fun missingConfigMeansRelayWithDns() {
        assertEquals(TunnelConfig(DotMode.RELAY, true), TunnelConfig.parse(null))
        assertEquals(TunnelConfig(DotMode.RELAY, true), TunnelConfig.parse(""))
    }

    @Test
    fun addDnsIsOffOnlyWhenWrittenAsFalse() {
        assertEquals(false, TunnelConfig.parse("dot853=rst\naddDns=false\n").addDns)
        assertEquals(true, TunnelConfig.parse("dot853=rst\naddDns=true\n").addDns)
        assertEquals(DotMode.RST, TunnelConfig.parse("dot853=rst\n").dot853)
    }

    /** A ClientHello whose only extension is server_name, the same shape the forwarder sees on port 853. */
    private fun clientHello(sni: String): ByteArray {
        val name = sni.toByteArray(Charsets.US_ASCII)
        val sniList = byteArrayOf(0x00) + u16(name.size) + name
        val ext = byteArrayOf(0x00, 0x00) + u16(sniList.size + 2) + u16(sniList.size) + sniList
        val exts = u16(ext.size) + ext
        val body = byteArrayOf(0x03, 0x03) + ByteArray(32) + byteArrayOf(0x00) +
            u16(2) + byteArrayOf(0x00, 0x2f) + byteArrayOf(0x01, 0x00) + exts
        val hs = byteArrayOf(0x01) + byteArrayOf((body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte()) + body
        return byteArrayOf(0x16, 0x03, 0x01) + u16(hs.size) + hs
    }

    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
}
