package com.webfilter.spike.a026.dns

import java.util.concurrent.atomic.AtomicLong

/**
 * What the forwarder does with TCP port 853 (DNS over TLS) in this spike (A0.26). Set per tunnel start from
 * `tunnel.cfg` (see [TunnelConfig]):
 *  - RELAY: the SYN is relayed like any other TCP flow, so the DoT session leaves through the underlying network.
 *  - RST:   the SYN is refused at once (ECONNREFUSED for the app, as in A0.20/A0.21).
 *  - DROP:  the SYN is silently ignored (the app waits for its own connect timeout).
 */
enum class DotMode {
    RELAY, RST, DROP;

    companion object {
        fun parse(s: String?): DotMode = when (s?.trim()?.lowercase()) {
            "rst" -> RST
            "drop" -> DROP
            else -> RELAY
        }
    }
}

enum class SynAction { RELAY, RST, DROP }

object SynPolicy {
    /**
     * Port 853 follows [dot]. TCP 53 is always refused (no plain TCP DNS in this spike, as before).
     * Every other TCP port is relayed.
     */
    fun decide(dstPort: Int, dot: DotMode): SynAction = when (dstPort) {
        853 -> when (dot) {
            DotMode.RELAY -> SynAction.RELAY
            DotMode.RST -> SynAction.RST
            DotMode.DROP -> SynAction.DROP
        }
        53 -> SynAction.RST
        else -> SynAction.RELAY
    }

    /** The first client payload of a DoT or HTTPS flow is parsed for its SNI and logged (never blocked here). */
    fun logsSni(dstPort: Int): Boolean = dstPort == 853 || dstPort == 443
}

/** Flow and byte totals for one class of flows (here: relayed port-853 flows). Thread-safe. */
class FlowTally {
    private val flows = AtomicLong()
    private val up = AtomicLong()
    private val down = AtomicLong()

    fun onFlow() { flows.incrementAndGet() }
    fun onUp(n: Int) { up.addAndGet(n.toLong()) }
    fun onDown(n: Int) { down.addAndGet(n.toLong()) }

    fun flows(): Long = flows.get()
    fun up(): Long = up.get()
    fun down(): Long = down.get()

    fun line(): String = "flows=${flows.get()} up=${up.get()} down=${down.get()}"
}

/**
 * Settings the tunnel reads at every start, from a plain text file in the app's files directory. A file (not
 * SharedPreferences) because the DPC (main process) writes it and the tunnel (`:vpn` process) reads it, and a
 * long-lived process would keep a cached SharedPreferences map.
 *  - dot853: RELAY | RST | DROP
 *  - addDns: true = the tunnel advertises its own DNS server (addDnsServer); false = it does not
 *  - sni, http: the A0.27 veto layers (default off); noName: allow | block; block: comma-separated domains
 */
data class TunnelConfig(
    val dot853: DotMode = DotMode.RELAY,
    val addDns: Boolean = true,
    val sni: Boolean = false,
    val http: Boolean = false,
    val noName: NoName = NoName.ALLOW,
    val block: List<String> = BlockRules.DEFAULT,
) {
    fun toText(): String = "dot853=${dot853.name.lowercase()}\naddDns=$addDns\nsni=$sni\nhttp=$http\n" +
        "noName=${noName.name.lowercase()}\nblock=${block.joinToString(",")}\n"

    companion object {
        const val FILE = "tunnel.cfg"

        fun parse(text: String?): TunnelConfig {
            if (text == null) return TunnelConfig()
            val kv = text.lineSequence().map { it.trim() }.filter { it.contains('=') }
                .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
            return TunnelConfig(
                dot853 = DotMode.parse(kv["dot853"]),
                addDns = kv["addDns"]?.lowercase() != "false",
                sni = kv["sni"]?.lowercase() == "true",
                http = kv["http"]?.lowercase() == "true",
                noName = NoName.parse(kv["noName"]),
                block = parseList(kv["block"]) ?: BlockRules.DEFAULT,
            )
        }

        fun parseList(s: String?): List<String>? {
            if (s.isNullOrBlank()) return null
            return s.split(',').map { it.trim().lowercase().trimEnd('.') }.filter { it.isNotEmpty() }
        }
    }
}
