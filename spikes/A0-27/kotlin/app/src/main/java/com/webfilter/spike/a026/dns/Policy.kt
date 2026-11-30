package com.webfilter.spike.a026.dns

/**
 * Switches read by the forwarder in the :vpn process.
 *  - dot853 / addDns: set from [TunnelConfig] at every tunnel start (A0.26 matrix).
 *  - dohNames / dohIp: DoH layers from A0.20. Off by default.
 *  - sni / http / noName: the A0.27 veto layers, also from [TunnelConfig]. sni blocks TLS on 443 by the ClientHello's
 *    server name (the whole ClientHello, not only the first segment); http blocks port 80 by the Host header; noName
 *    is what happens to a 443/80 flow whose host name cannot be read while that layer is on.
 */
object Policy {
    @Volatile var dot853: DotMode = DotMode.RELAY
    @Volatile var addDns: Boolean = true
    @Volatile var dohNames = false
    @Volatile var dohIp = false
    @Volatile var sni = false
    @Volatile var dohIps: Set<String> = emptySet()
    @Volatile var http = false
    @Volatile var noName: NoName = NoName.ALLOW

    val dohHosts: List<String> = listOf("dns.google", "cloudflare-dns.com", "dns.quad9.net")

    fun summary(): String = "dot853=${dot853.name.lowercase()} addDns=$addDns dohNames=$dohNames dohIp=$dohIp sni=$sni http=$http noName=${noName.name.lowercase()} block=${BlockRules.blockedDomains} dohIps=${dohIps.sorted()}"
}

/** A 443/80 flow with no readable host name: let it through (fail open) or reset it (fail closed). */
enum class NoName {
    ALLOW, BLOCK;

    companion object {
        fun parse(s: String?): NoName = if (s?.trim()?.lowercase() == "block") BLOCK else ALLOW
    }
}
