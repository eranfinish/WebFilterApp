package com.webfilter.agent.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random

class TunnelStatsTest {
    @Test fun renderAndParseRoundTrip() {
        val m = mapOf("allowed" to 3L, "up" to 1L, "heartbeat_ms" to 1000L)
        assertEquals(m, TunnelStats.parse(TunnelStats.render(m)))
    }

    @Test fun parseIgnoresGarbageLines() {
        assertEquals(mapOf("a" to 1L), TunnelStats.parse("a=1\nnonsense\n=5\nb=x\n"))
    }

    @Test fun upNeedsAFreshHeartbeat() {
        val s = mapOf("up" to 1L, "heartbeat_ms" to 10_000L)
        assertTrue(TunnelStats.isUp(s, 11_000))
        assertFalse(TunnelStats.isUp(s, 20_000)) // the process died without writing up=0
        assertFalse(TunnelStats.isUp(mapOf("up" to 0L, "heartbeat_ms" to 10_000L), 10_500))
        assertFalse(TunnelStats.isUp(emptyMap(), 10_500))
    }

    @Test fun writerWritesAtomicallyAndStops() {
        val f = File.createTempFile("wfstats", ".txt")
        val c = Counters(); c.inc("x", 5)
        val w = TunnelStats.Writer(f, c)
        w.flush()
        val m = TunnelStats.parse(f.readText())
        assertEquals(5L, m["x"]); assertTrue(m["heartbeat_ms"]!! > 0)
        assertFalse(File(f.parentFile, f.name + ".tmp").exists())
        f.delete()
    }
}

/** Informational throughput on loopback through the engine. The simulated app stack is part of the cost, so this is a floor. */
class ThroughputTest {
    @Test fun loopbackDownloadThroughput() {
        val payload = ByteArray(24_000_000).also { Random(3).nextBytes(it) }
        LoopbackServer(reply = { payload }).use { server ->
            val (fwd, tun, _) = newForwarder(config = ForwarderConfig())
            try {
                val c = SimClient(fwd, tun, LOOPBACK, server.port)
                assertTrue(c.connect())
                c.sendData("go".toByteArray())
                val t0 = System.nanoTime()
                assertTrue(c.pump(60_000) { c.received.size() == payload.size })
                val secs = (System.nanoTime() - t0) / 1e9
                val mbps = payload.size / 1e6 / secs
                println("THROUGHPUT loopback download: %.1f MB/s (%d MB in %.2f s)".format(mbps, payload.size / 1_000_000, secs))
                assertTrue("throughput $mbps MB/s", mbps > 2.0)
            } finally { fwd.close() }
        }
    }

    @Test fun manyShortFlowsDoNotLeakFlowsOrSockets() {
        LoopbackServer(reply = { "ok".toByteArray() }, closeAfterReply = true).use { server ->
            val (fwd, tun, counters) = newForwarder()
            try {
                repeat(200) {
                    val c = SimClient(fwd, tun, LOOPBACK, server.port)
                    assertTrue(c.connect())
                    c.sendData("x".toByteArray())
                    assertTrue(c.pump(3000) { c.gotFin })
                    c.sendFin()
                    c.pump(100)
                }
                val end = System.currentTimeMillis() + 5000
                while (fwd.tcpFlowCount > 0 && System.currentTimeMillis() < end) Thread.sleep(50)
                assertEquals(0, fwd.tcpFlowCount)
                assertEquals(200, counters["tcp_flows_opened"].toInt())
            } finally { fwd.close() }
        }
    }
}
