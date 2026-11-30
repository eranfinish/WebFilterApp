package com.webfilter.core.urls

import com.webfilter.core.text.Net

enum class HostKind { Domain, IPv4, IPv6 }

/**
 * A web URL after normalization (tests/simulation/README.md section 5): scheme http/https; host lowercase ASCII (IDN as
 * punycode), percent-decoded, no trailing dot; IPv4 dotted-decimal; IPv6 compressed lowercase without brackets; default
 * ports dropped; userinfo and fragment removed; dot segments resolved.
 */
data class NormalizedUrl(val scheme: String, val host: String, val hostKind: HostKind, val port: Int?, val path: String, val query: String) {
    val isIpLiteral: Boolean get() = hostKind != HostKind.Domain

    /** `scheme://host[:port]path[?query]` (IPv6 hosts in brackets), the string regex rules are matched against. */
    val href: String
        get() {
            val h = if (hostKind == HostKind.IPv6) "[$host]" else host
            val p = if (port == null) "" else ":$port"
            val q = if (query.isEmpty()) "" else "?$query"
            return "$scheme://$h$p$path$q"
        }

    override fun toString(): String = href
}

/**
 * UTS-46 domain-to-ASCII for hosts that are not plain ASCII. Implemented on the device by `android.icu.text.IDNA` and in
 * tests by ICU4J, with NONTRANSITIONAL_TO_ASCII, CHECK_CONTEXTJ and the error filter of spikes/A0-7/REPORT.md.
 * Returns null when the host is not valid. `java.net.IDN` is not UTS-46 and must not be used.
 */
fun interface IdnMapper {
    fun toAscii(host: String): String?

    companion object {
        /** Fails closed: no non-ASCII host can be normalized, so it is blocked. */
        val FailClosed = IdnMapper { null }
    }
}

/** A WHATWG-style URL parser reduced to what filtering needs (http/https only). Port of the C# `UrlNormalizer`. */
class UrlNormalizer(private val idn: IdnMapper = IdnMapper.FailClosed) {

    /** Only the scheme is checked: an unparseable http(s) URL is still a web URL, so callers can fail closed on it. */
    fun isWebUrl(input: String): Boolean {
        val s = clean(input)
        val scheme = readScheme(s) ?: return false
        return isWebScheme(scheme.first)
    }

    fun tryNormalize(input: String): NormalizedUrl? {
        val s = clean(input)
        val (scheme, afterColon) = readScheme(s) ?: return null
        if (!isWebScheme(scheme)) return null
        var i = afterColon
        while (i < s.length && (s[i] == '/' || s[i] == '\\')) i++

        var authorityEnd = s.length
        for (k in i until s.length) {
            if (s[k] == '/' || s[k] == '\\' || s[k] == '?' || s[k] == '#') { authorityEnd = k; break }
        }
        var authority = s.substring(i, authorityEnd)
        val at = authority.lastIndexOf('@')
        if (at >= 0) authority = authority.substring(at + 1)

        val colon = findPortSeparator(authority)
        val hostPart = if (colon < 0) authority else authority.substring(0, colon)
        var port: Int? = null
        if (colon >= 0 && colon + 1 < authority.length) {
            val value = parsePort(authority.substring(colon + 1)) ?: return null
            if (value != defaultPort(scheme)) port = value
        }

        val (host, kind) = parseHost(hostPart) ?: return null

        var rest = s.substring(authorityEnd)
        val hash = rest.indexOf('#')
        if (hash >= 0) rest = rest.substring(0, hash)
        val question = rest.indexOf('?')
        val path = normalizePath(if (question < 0) rest else rest.substring(0, question))
        val query = if (question < 0) "" else percentEncode(rest.substring(question + 1), inQuery = true)
        return NormalizedUrl(scheme, host, kind, port, path, query)
    }

    /** Normalizes a host as written in a rule pattern to the form [tryNormalize] produces. */
    fun tryNormalizeHost(host: String): Pair<String, HostKind>? {
        val span = Net.trim(host)
        if (span.isNotEmpty() && span[0] != '[' && span.contains(':')) {
            val pieces = parseIPv6(span) ?: return null
            return serializeIPv6(pieces) to HostKind.IPv6
        }
        return parseHost(span)
    }

    // ---- host ----

    private fun parseHost(input: String): Pair<String, HostKind>? {
        if (input.isEmpty()) return null
        if (input[0] == '[') {
            if (input.length < 2 || input[input.length - 1] != ']') return null
            val pieces = parseIPv6(input.substring(1, input.length - 1)) ?: return null
            return serializeIPv6(pieces) to HostKind.IPv6
        }

        var decoded = percentDecode(input)
        var strippedDot = false
        if (decoded.endsWith('.')) {
            decoded = decoded.substring(0, decoded.length - 1)
            strippedDot = true
        }

        var ascii: String
        if (decoded.all { it.code < 0x80 }) {
            ascii = Net.lowerInvariant(decoded)
        } else {
            ascii = Net.lowerInvariant(idn.toAscii(decoded) ?: return null)
            // UTS46 maps ideographic and fullwidth full stops to '.'.
            if (!strippedDot && ascii.endsWith('.')) ascii = ascii.substring(0, ascii.length - 1)
        }
        if (ascii.isEmpty()) return null
        if (ascii.any { isForbiddenDomainCodePoint(it) }) return null

        if (endsInNumber(ascii)) {
            val address = parseIPv4(ascii) ?: return null
            return "${address shr 24}.${(address shr 16) and 0xFF}.${(address shr 8) and 0xFF}.${address and 0xFF}" to HostKind.IPv4
        }
        return ascii to HostKind.Domain
    }

    private fun isForbiddenDomainCodePoint(c: Char) =
        c.code <= 0x20 || c.code == 0x7F || c in "#%/:<>?@[\\]^|"

    // ---- scheme / authority ----

    private fun isWebScheme(s: String) = s == "http" || s == "https"

    private fun defaultPort(scheme: String) = if (scheme == "https") 443 else 80

    /** Strips leading/trailing C0 controls and spaces and removes tabs and newlines. */
    private fun clean(input: String): String {
        var start = 0
        var end = input.length
        while (start < end && input[start] <= ' ') start++
        while (end > start && input[end - 1] <= ' ') end--
        val span = input.substring(start, end)
        if (span.none { it == '\t' || it == '\n' || it == '\r' }) return span
        return span.filter { it != '\t' && it != '\n' && it != '\r' }
    }

    private fun readScheme(s: String): Pair<String, Int>? {
        if (s.isEmpty() || !isAsciiLetter(s[0])) return null
        for (i in 1 until s.length) {
            val c = s[i]
            if (c == ':') return Net.lowerInvariant(s.substring(0, i)) to (i + 1)
            if (!isAsciiLetterOrDigit(c) && c != '+' && c != '-' && c != '.') return null
        }
        return null
    }

    private fun isAsciiLetter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'
    private fun isAsciiLetterOrDigit(c: Char) = isAsciiLetter(c) || c in '0'..'9'

    private fun findPortSeparator(authority: String): Int {
        var inBrackets = false
        for (k in authority.indices) {
            when (authority[k]) {
                '[' -> inBrackets = true
                ']' -> inBrackets = false
                ':' -> if (!inBrackets) return k
            }
        }
        return -1
    }

    private fun parsePort(text: String): Int? {
        var port = 0
        for (c in text) {
            if (c !in '0'..'9') return null
            port = port * 10 + (c - '0')
            if (port > 65535) return null
        }
        return port
    }

    // ---- IPv4 ----

    private fun endsInNumber(host: String): Boolean {
        var span = host
        if (span.endsWith('.')) {
            if (span.length == 1) return false
            span = span.substring(0, span.length - 1)
        }
        val last = span.substring(span.lastIndexOf('.') + 1)
        if (last.isEmpty()) return false
        if (last.all { it in '0'..'9' }) return true
        return last.length >= 2 && last[0] == '0' && (last[1] == 'x' || last[1] == 'X') && last.substring(2).all { hexValue(it) >= 0 }
    }

    private fun parseIPv4(host: String): Long? {
        val parts = host.split('.')
        var count = parts.size
        if (count > 1 && parts[count - 1].isEmpty()) count--
        if (count > 4) return null
        val numbers = LongArray(4)
        for (i in 0 until count) numbers[i] = parseIPv4Number(parts[i]) ?: return null
        for (i in 0 until count - 1) if (numbers[i] > 255) return null
        if (numbers[count - 1] >= 1L shl (8 * (5 - count))) return null
        var result = numbers[count - 1]
        for (i in 0 until count - 1) result += numbers[i] shl (8 * (3 - i))
        return result
    }

    private fun parseIPv4Number(text0: String): Long? {
        var text = text0
        if (text.isEmpty()) return null
        var radix = 10
        if (text.length >= 2 && text[0] == '0' && (text[1] == 'x' || text[1] == 'X')) {
            radix = 16
            text = text.substring(2)
        } else if (text.length >= 2 && text[0] == '0') {
            radix = 8
            text = text.substring(1)
        }
        var value = 0L
        for (c in text) {
            val digit = hexValue(c)
            if (digit < 0 || digit >= radix) return null
            // Saturate: anything this large fails the range checks anyway.
            value = if (value > (1L shl 40)) value else value * radix + digit
        }
        return value
    }

    // ---- IPv6 ----

    private fun at(s: String, index: Int): Char = if (index < s.length) s[index] else '\u0000'

    private fun parseIPv6(input: String): IntArray? {
        val address = IntArray(8)
        var pieceIndex = 0
        var compress: Int? = null
        var p = 0

        if (at(input, p) == ':') {
            if (at(input, p + 1) != ':') return null
            p += 2
            pieceIndex++
            compress = pieceIndex
        }

        while (p < input.length) {
            if (pieceIndex == 8) return null
            if (input[p] == ':') {
                if (compress != null) return null
                p++
                pieceIndex++
                compress = pieceIndex
                continue
            }

            var value = 0
            var length = 0
            while (length < 4 && p < input.length && hexValue(input[p]) >= 0) {
                value = value * 16 + hexValue(input[p])
                p++
                length++
            }

            if (at(input, p) == '.') {
                if (length == 0) return null
                p -= length
                if (pieceIndex > 6) return null
                var numbersSeen = 0
                while (p < input.length) {
                    var piece: Int? = null
                    if (numbersSeen > 0) {
                        if (input[p] == '.' && numbersSeen < 4) p++ else return null
                    }
                    if (at(input, p) !in '0'..'9') return null
                    while (at(input, p) in '0'..'9') {
                        val number = input[p] - '0'
                        piece = when {
                            piece == null -> number
                            piece == 0 -> return null
                            else -> piece * 10 + number
                        }
                        if (piece > 255) return null
                        p++
                    }
                    address[pieceIndex] = address[pieceIndex] * 0x100 + piece!!
                    numbersSeen++
                    if (numbersSeen == 2 || numbersSeen == 4) pieceIndex++
                }
                if (numbersSeen != 4) return null
                break
            }

            if (at(input, p) == ':') {
                p++
                if (p >= input.length) return null
            } else if (p < input.length) {
                return null
            }
            address[pieceIndex] = value
            pieceIndex++
        }

        if (compress != null) {
            var swaps = pieceIndex - compress
            pieceIndex = 7
            while (pieceIndex != 0 && swaps > 0) {
                val t = address[pieceIndex]
                address[pieceIndex] = address[compress + swaps - 1]
                address[compress + swaps - 1] = t
                pieceIndex--
                swaps--
            }
        } else if (pieceIndex != 8) {
            return null
        }
        return address
    }

    private fun serializeIPv6(address: IntArray): String {
        var compress = -1
        var bestLength = 1
        var i = 0
        while (i < 8) {
            if (address[i] != 0) { i++; continue }
            var j = i
            while (j < 8 && address[j] == 0) j++
            if (j - i > bestLength) { compress = i; bestLength = j - i }
            i = j
        }
        val sb = StringBuilder(39)
        var ignoreZero = false
        for (k in 0 until 8) {
            if (ignoreZero && address[k] == 0) continue
            ignoreZero = false
            if (k == compress) {
                sb.append(if (k == 0) "::" else ":")
                ignoreZero = true
                continue
            }
            sb.append(Integer.toHexString(address[k]))
            if (k != 7) sb.append(':')
        }
        return sb.toString()
    }

    private fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    // ---- percent-encoding ----

    private fun percentDecode(input: String): String {
        if (!input.contains('%')) return input
        val bytes = java.io.ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (c == '%' && i + 2 < input.length && hexValue(input[i + 1]) >= 0 && hexValue(input[i + 2]) >= 0) {
                bytes.write(hexValue(input[i + 1]) * 16 + hexValue(input[i + 2]))
                i += 3
                continue
            }
            val length = if (c.isHighSurrogate() && i + 1 < input.length && input[i + 1].isLowSurrogate()) 2 else 1
            bytes.write(Net.utf8(input, i, length))
            i += length
        }
        return Net.decodeUtf8(bytes.toByteArray())
    }

    private fun mustEncode(c: Char, inQuery: Boolean): Boolean =
        c.code < 0x20 || c.code > 0x7E || c == ' ' || c == '"' || c == '<' || c == '>' ||
            (if (inQuery) c == '\'' else (c == '`' || c == '{' || c == '}'))

    private fun percentEncode(input: String, inQuery: Boolean): String {
        if (input.none { mustEncode(it, inQuery) }) return input
        val sb = StringBuilder(input.length + 16)
        var i = 0
        while (i < input.length) {
            val c = input[i]
            if (!mustEncode(c, inQuery)) { sb.append(c); i++; continue }
            val length = if (c.isHighSurrogate() && i + 1 < input.length && input[i + 1].isLowSurrogate()) 2 else 1
            for (b in Net.utf8(input, i, length)) sb.append('%').append("%02X".format(b.toInt() and 0xFF))
            i += length
        }
        return sb.toString()
    }

    companion object {
        /**
         * Path normalization shared with prefix patterns: backslashes act as '/', dot segments (also percent-encoded) are
         * resolved, characters a browser would percent-encode are encoded, existing escapes are kept. Empty gives "/".
         */
        fun normalizePath(raw: String): String {
            if (raw.isEmpty()) return "/"
            val normalizer = UrlNormalizer()
            val segments = ArrayList<String>()
            var start = if (raw[0] == '/' || raw[0] == '\\') 1 else 0
            var k = start
            while (k <= raw.length) {
                if (k < raw.length && raw[k] != '/' && raw[k] != '\\') { k++; continue }
                val segment = raw.substring(start, k)
                val isLast = k == raw.length
                when {
                    isDoubleDot(segment) -> {
                        if (segments.isNotEmpty()) segments.removeAt(segments.size - 1)
                        if (isLast) segments.add("")
                    }
                    isSingleDot(segment) -> if (isLast) segments.add("")
                    else -> segments.add(normalizer.percentEncode(segment, inQuery = false))
                }
                start = k + 1
                k++
            }
            return "/" + segments.joinToString("/")
        }

        private fun isSingleDot(s: String) = s == "." || s.equals("%2e", ignoreCase = true)

        private fun isDoubleDot(s: String) =
            s == ".." || s.equals(".%2e", ignoreCase = true) || s.equals("%2e.", ignoreCase = true) || s.equals("%2e%2e", ignoreCase = true)
    }
}
