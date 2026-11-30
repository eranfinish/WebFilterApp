package com.webfilter.hubclient

import java.net.URLDecoder
import java.util.Locale

/** The pairing code as the hub's `HubPairing` reads it: upper-case, only the 32-letter alphabet, 12 characters. */
object PairingCode {
    private const val ALPHABET = "ABCDEFGHJKMNPQRSTVWXYZ0123456789"
    const val LENGTH = 12

    /** `HubPairing.Normalize`: drops dashes, spaces and letters outside the alphabet. This is the HMAC key. */
    fun normalize(code: String): String = code.uppercase(Locale.ROOT).filter { it in ALPHABET }

    /** The normalized code, or null when it is not 12 characters (a typo, or a cut-off scan). */
    fun parse(code: String): String? = normalize(code).takeIf { it.length == LENGTH }
}

/**
 * Where to pair and with which code. [hosts] are "host:port" in the order they are tried; [hubName] is only shown to the user.
 */
class PairingTarget(val hosts: List<String>, val hubName: String?, val code: String) {
    init {
        require(hosts.isNotEmpty()) { "No hub address" }
        require(PairingCode.parse(code) != null) { "The pairing code is not valid" }
    }

    companion object {
        /** Typed by hand: one address ("192.168.1.5" or "192.168.1.5:47800") and the code. */
        fun manual(address: String, code: String): PairingTarget {
            val (host, port) = HubAddress.split(address.trim())
            return PairingTarget(listOf(HubAddress.format(host, port)), null, code)
        }
    }
}

/** "host:port" strings: IPv4 or names as they are, IPv6 in brackets. */
object HubAddress {
    fun format(host: String, port: Int): String = if (':' in host) "[$host]:$port" else "$host:$port"

    /** Splits "host", "host:port", "[v6]" and "[v6]:port" (port defaults to the hub's 47800). */
    fun split(address: String): Pair<String, Int> {
        require(address.isNotEmpty()) { "Empty address" }
        if (address.startsWith("[")) {
            val end = address.indexOf(']')
            require(end > 0) { "Bad address: $address" }
            val host = address.substring(1, end)
            val rest = address.substring(end + 1)
            return host to when {
                rest.isEmpty() -> HubPaths.DEFAULT_PORT
                rest.startsWith(":") -> port(rest.substring(1))
                else -> throw IllegalArgumentException("Bad address: $address")
            }
        }
        val colons = address.count { it == ':' }
        return when {
            colons == 0 -> address to HubPaths.DEFAULT_PORT
            colons == 1 -> address.substringBefore(':') to port(address.substringAfter(':'))
            else -> address to HubPaths.DEFAULT_PORT // a bare IPv6 literal
        }.also { require(it.first.isNotEmpty()) { "Bad address: $address" } }
    }

    fun port(text: String): Int {
        val port = text.toIntOrNull()
        require(port != null && port in 1..65535) { "Bad port: $text" }
        return port
    }

    private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

    fun isIpLiteral(text: String): Boolean = IPV4.matches(text) || (':' in text && text.all { it in "0123456789abcdefABCDEF:." })
}

/** The QR string the parents' computer shows beside the code: `webfilter://pair?h=<ip1>,<ip2>,<name>&p=47800&c=<code>`. */
object PairingUri {
    private const val PREFIX = "webfilter://pair?"

    /**
     * Parses the QR text. In `h` the entries up to the last are the addresses to try, in order; the last is the hub's name
     * unless it is itself an IP address (a QR without a name). Throws [IllegalArgumentException] with a reason for anything else.
     */
    fun parse(text: String): PairingTarget {
        val trimmed = text.trim()
        require(trimmed.regionMatches(0, PREFIX, 0, PREFIX.length, ignoreCase = true)) { "Not a WebFilter pairing code" }
        val query = trimmed.substring(PREFIX.length)
        val values = HashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val key = pair.substringBefore('=')
            val value = if ('=' in pair) pair.substringAfter('=') else ""
            // A literal plus is a plus here, not a space: only %XX escapes are decoded.
            values.putIfAbsent(key, URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8))
        }
        val entries = (values["h"] ?: throw IllegalArgumentException("The pairing code has no address")).split(',').map { it.trim().removeSurrounding("[", "]") }.filter { it.isNotEmpty() }
        val port = values["p"]?.let { HubAddress.port(it) } ?: HubPaths.DEFAULT_PORT
        val code = values["c"] ?: throw IllegalArgumentException("The pairing code has no code")
        require(PairingCode.parse(code) != null) { "The pairing code is not valid" }

        val name = entries.lastOrNull()?.takeUnless { HubAddress.isIpLiteral(it) }
        val addresses = if (name != null) entries.dropLast(1) else entries
        require(addresses.isNotEmpty()) { "The pairing code has no address" }
        for (a in addresses) require(HubAddress.isIpLiteral(a)) { "Not an IP address: $a" }
        return PairingTarget(addresses.map { HubAddress.format(it, port) }, name, code)
    }
}
