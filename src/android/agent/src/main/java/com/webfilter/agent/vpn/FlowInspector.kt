package com.webfilter.agent.vpn

/** Why a flow got (or did not get) a name. Counter names are `verdict_<key>`. */
enum class NameSource(val key: String) {
    SNI("sni"),
    NO_SNI("no-sni"),
    NOT_TLS("not-tls"),
    TOO_BIG("too-big"),
    HOST("host"),
    NO_HOST("no-host"),
    FIN_BEFORE_NAME("fin-before-name"),

    /** Not in the spike's list: no verdict within the hold time (a server-speaks-first protocol, or a stalled client). */
    TIMEOUT("timeout"),
}

sealed interface Inspection {
    /** Keep holding the client's bytes. */
    object NeedMore : Inspection

    /** The decision can be made. [host] is normalized, or null when there is no usable name. */
    data class Done(val source: NameSource, val host: String?) : Inspection
}

/**
 * Finds the name a connection is meant for, exactly as spike A0.27 found it necessary:
 *  - port 443: hold the client's bytes until the whole first TLS record has arrived (up to 5 + 16384 bytes). Chrome's
 *    ClientHello is 1.5-2.3 KB and leaves in two segments, so looking at the first segment alone fails open.
 *  - port 80: hold until the whole HTTP head (up to 8192 bytes), then read `Host`.
 * It decides once. The owner keeps the held bytes; this class keeps its own copy of the first ones.
 */
class FlowInspector(private val kind: Kind) {
    enum class Kind { TLS, HTTP }

    private val buf = ByteArray(if (kind == Kind.TLS) MAX_TLS_RECORD else MAX_HTTP_HEAD)
    private var len = 0
    private var result: Inspection.Done? = null

    val decided: Boolean get() = result != null

    fun feed(data: ByteArray, off: Int, n: Int): Inspection {
        result?.let { return it }
        // Bytes beyond the buffer cannot change an outcome that needs them all, so they are only counted.
        val take = minOf(n, buf.size - len)
        System.arraycopy(data, off, buf, len, take)
        len += take
        val r = if (kind == Kind.TLS) inspectTls(n > take) else inspectHttp(n > take)
        if (r is Inspection.Done) result = r
        return r
    }

    /** The client closed its side before any name was found. */
    fun clientFin(): Inspection.Done = result ?: Inspection.Done(NameSource.FIN_BEFORE_NAME, null).also { result = it }

    fun timeout(): Inspection.Done = result ?: Inspection.Done(NameSource.TIMEOUT, null).also { result = it }

    // ---- TLS -------------------------------------------------------------------------------------------------------

    private fun inspectTls(overflow: Boolean): Inspection {
        if (len >= 1 && buf[0].toInt() != 0x16) return done(NameSource.NOT_TLS)
        if (len >= 2 && buf[1].toInt() != 0x03) return done(NameSource.NOT_TLS)
        if (len < 5) return Inspection.NeedMore
        val recLen = Packets.u16(buf, 3)
        if (recLen > 16384) return done(NameSource.TOO_BIG)
        if (len < 5 + recLen) return if (overflow) done(NameSource.TOO_BIG) else Inspection.NeedMore
        return parseClientHello(5, 5 + recLen)
    }

    private fun parseClientHello(start: Int, end: Int): Inspection {
        try {
            var p = start
            if (end - p < 4 || buf[p].toInt() != 0x01) return done(NameSource.NOT_TLS)
            val hsLen = ((buf[p + 1].toInt() and 0xff) shl 16) or Packets.u16(buf, p + 2)
            p += 4
            // A ClientHello continued in a second record cannot be read from one record: the name may be in the rest.
            if (hsLen > end - p) return done(NameSource.TOO_BIG)
            val hsEnd = p + hsLen
            p += 2 + 32 // version, random
            p += 1 + (buf[p].toInt() and 0xff) // session id
            p += 2 + Packets.u16(buf, p) // cipher suites
            p += 1 + (buf[p].toInt() and 0xff) // compression methods
            if (p == hsEnd) return done(NameSource.NO_SNI) // no extensions at all
            val extEnd = p + 2 + Packets.u16(buf, p)
            p += 2
            if (extEnd > hsEnd) return done(NameSource.NOT_TLS)
            while (p + 4 <= extEnd) {
                val type = Packets.u16(buf, p)
                val l = Packets.u16(buf, p + 2)
                p += 4
                if (p + l > extEnd) return done(NameSource.NOT_TLS)
                if (type == 0) return parseServerName(p, p + l)
                p += l
            }
            return done(NameSource.NO_SNI)
        } catch (e: IndexOutOfBoundsException) {
            return done(NameSource.NOT_TLS)
        }
    }

    private fun parseServerName(start: Int, end: Int): Inspection {
        var p = start
        if (end - p < 2) return done(NameSource.NO_SNI)
        val listEnd = p + 2 + Packets.u16(buf, p)
        p += 2
        if (listEnd > end) return done(NameSource.NO_SNI)
        while (p + 3 <= listEnd) {
            val nameType = buf[p].toInt() and 0xff
            val l = Packets.u16(buf, p + 1)
            p += 3
            if (p + l > listEnd) return done(NameSource.NO_SNI)
            if (nameType == 0) {
                val name = HostNames.normalize(String(buf, p, l, Charsets.ISO_8859_1), allowPort = false)
                return if (name == null) done(NameSource.NO_SNI) else Inspection.Done(NameSource.SNI, name).also { result = it }
            }
            p += l
        }
        return done(NameSource.NO_SNI)
    }

    // ---- HTTP ------------------------------------------------------------------------------------------------------

    private fun inspectHttp(overflow: Boolean): Inspection {
        // A request line starts with an upper-case method token. Anything else on port 80 will never carry a Host.
        if (len >= 1 && buf[0].toInt().toChar() !in 'A'..'Z') return done(NameSource.NO_HOST)
        val headEnd = indexOfHeadEnd()
        if (headEnd < 0) return if (overflow || len >= buf.size) done(NameSource.TOO_BIG) else Inspection.NeedMore
        val text = String(buf, 0, headEnd, Charsets.ISO_8859_1)
        val lines = text.split("\r\n")
        val request = lines[0].split(' ')
        if (request.size < 3 || !request[0].all { it in 'A'..'Z' }) return done(NameSource.NO_HOST)
        var host: String? = null
        var conflict = false
        val target = request[1]
        if (target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true)) {
            // Absolute form: the authority of the target wins over the Host header (RFC 9112 section 3.2.2).
            val rest = target.substring(target.indexOf("://") + 3)
            val auth = rest.takeWhile { it != '/' && it != '?' && it != '#' }.substringAfterLast('@')
            host = HostNames.normalize(auth, allowPort = true)
            if (host == null) return done(NameSource.NO_HOST)
        }
        val absolute = host != null
        val headerHosts = mutableSetOf<String?>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon <= 0 || !line.substring(0, colon).equals("host", ignoreCase = true)) continue
            headerHosts += HostNames.normalize(line.substring(colon + 1).trim(), allowPort = true)
        }
        // Two different Host headers are a smuggling shape: no usable name. An unusable one likewise.
        if (headerHosts.size > 1 || (headerHosts.isNotEmpty() && null in headerHosts && !absolute)) conflict = true
        if (conflict) return done(NameSource.NO_HOST)
        if (host == null) host = headerHosts.firstOrNull()
        return if (host == null) done(NameSource.NO_HOST) else Inspection.Done(NameSource.HOST, host).also { result = it }
    }

    private fun indexOfHeadEnd(): Int {
        for (i in 0..len - 4) {
            if (buf[i].toInt() == 13 && buf[i + 1].toInt() == 10 && buf[i + 2].toInt() == 13 && buf[i + 3].toInt() == 10) return i
        }
        return -1
    }

    private fun done(s: NameSource): Inspection.Done = Inspection.Done(s, null).also { result = it }

    companion object {
        const val MAX_TLS_RECORD = 5 + 16384
        const val MAX_HTTP_HEAD = 8192
    }
}

object HostNames {
    /**
     * Lower-cases, strips a trailing dot, a port and brackets. Null when the text is not a usable name
     * (empty, too long, or characters outside the LDH set plus `_`, so IDNs must arrive as punycode).
     */
    fun normalize(raw: String, allowPort: Boolean): String? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("[")) {
            val close = s.indexOf(']')
            if (close < 0) return null
            val inner = s.substring(1, close)
            val tail = s.substring(close + 1)
            if (tail.isNotEmpty() && !(allowPort && tail.matches(Regex(":\\d{1,5}")))) return null
            s = inner
            if (s.isEmpty() || !s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return null
            return s.lowercase()
        }
        if (allowPort) {
            val colon = s.lastIndexOf(':')
            if (colon >= 0) {
                if (!s.substring(colon + 1).matches(Regex("\\d{1,5}"))) return null
                s = s.substring(0, colon)
            }
        }
        s = s.trimEnd('.').lowercase()
        if (s.isEmpty() || s.length > 253) return null
        for (c in s) if (!(c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '.' || c == '_')) return null
        if (s.startsWith(".") || s.contains("..")) return null
        return s
    }
}
