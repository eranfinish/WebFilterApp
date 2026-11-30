package com.webfilter.spike.a026.net

import java.io.ByteArrayOutputStream

/**
 * Collects the first client bytes of one TCP flow until the host name can be read (A0.27).
 *  - TLS (port 443): the whole first TLS record, i.e. the full ClientHello. A Chromium ClientHello is about 1.7 KB
 *    (post-quantum key share) and its extension order is random, so the SNI is often past the first segment.
 *  - HTTP (port 80): the request head, up to the empty line, for its Host header.
 * The caller holds these bytes back from the server until [add] returns a [Verdict.Done].
 */
class FlowInspector(val kind: Kind, private val cap: Int = if (kind == Kind.TLS) 16389 else 8192) {
    enum class Kind { TLS, HTTP }

    sealed class Verdict {
        object NeedMore : Verdict()
        /** [name] is null when no host name could be read; [why] says why (for logs and the no-name policy). */
        data class Done(val name: String?, val why: String, val bytes: Int, val segments: Int) : Verdict()
    }

    private val buf = ByteArrayOutputStream()
    var segments = 0
        private set

    fun add(data: ByteArray): Verdict {
        segments++
        buf.write(data)
        val b = buf.toByteArray()
        return when (kind) {
            Kind.TLS -> tls(b)
            Kind.HTTP -> http(b)
        }
    }

    private fun done(name: String?, why: String, n: Int) = Verdict.Done(name, why, n, segments)

    private fun tls(b: ByteArray): Verdict {
        if ((b[0].toInt() and 0xFF) != 0x16) return done(null, "not-tls", b.size)
        if (b.size < 5) return Verdict.NeedMore
        val need = 5 + Be.u16(b, 3)
        if (b.size < need) return if (b.size >= cap) done(null, "too-big", b.size) else Verdict.NeedMore
        val name = Tls.sni(b, need)
        return done(name, if (name != null) "sni" else "no-sni", need)
    }

    private fun http(b: ByteArray): Verdict {
        val end = indexOf(b, HEAD_END)
        if (end < 0) return if (b.size >= cap) done(null, "too-big", b.size) else Verdict.NeedMore
        val host = Http.host(String(b, 0, end, Charsets.ISO_8859_1))
        return done(host, if (host != null) "host" else "no-host", end + 4)
    }

    private fun indexOf(b: ByteArray, pat: ByteArray): Int {
        outer@ for (i in 0..b.size - pat.size) {
            for (j in pat.indices) if (b[i + j] != pat[j]) continue@outer
            return i
        }
        return -1
    }

    companion object {
        private val HEAD_END = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

        /** Which inspector, if any, a new flow to [dstPort] gets. */
        fun forPort(dstPort: Int): FlowInspector? = when (dstPort) {
            443 -> FlowInspector(Kind.TLS)
            80 -> FlowInspector(Kind.HTTP)
            else -> null
        }
    }
}

object Http {
    /** The Host header of an HTTP/1.x request head (without the port), lowercased; null if there is none. */
    fun host(head: String): String? {
        val lines = head.split("\r\n")
        if (lines.isEmpty() || !lines[0].contains(" HTTP/")) return null
        for (line in lines.drop(1)) {
            val i = line.indexOf(':')
            if (i <= 0) continue
            if (!line.substring(0, i).trim().equals("host", ignoreCase = true)) continue
            val v = line.substring(i + 1).trim().lowercase()
            val h = if (v.startsWith("[")) v.substringBefore(']').plus("]") else v.substringBefore(':')
            return h.ifEmpty { null }
        }
        return null
    }
}
