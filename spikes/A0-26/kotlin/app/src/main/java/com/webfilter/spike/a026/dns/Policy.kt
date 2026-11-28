package com.webfilter.spike.a026.dns

/**
 * Switches read by the forwarder in the :vpn process.
 *  - dot853 / addDns: set from [TunnelConfig] at every tunnel start (A0.26 matrix).
 *  - dohNames / dohIp / sni: DoH layers from A0.20. Off by default and not used by the A0.26 matrix.
 */
object Policy {
    @Volatile var dot853: DotMode = DotMode.RELAY
    @Volatile var addDns: Boolean = true
    @Volatile var dohNames = false
    @Volatile var dohIp = false
    @Volatile var sni = false
    @Volatile var dohIps: Set<String> = emptySet()

    val dohHosts: List<String> = listOf("dns.google", "cloudflare-dns.com", "dns.quad9.net")

    fun summary(): String = "dot853=${dot853.name.lowercase()} addDns=$addDns dohNames=$dohNames dohIp=$dohIp sni=$sni dohIps=${dohIps.sorted()}"
}
