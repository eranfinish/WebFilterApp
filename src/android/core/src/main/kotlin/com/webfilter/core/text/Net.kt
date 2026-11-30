package com.webfilter.core.text

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * Text helpers with the exact semantics of the .NET calls the C# engine uses (the JDK's differ: whitespace, lone
 * surrogates, percent-decoding). Written to match the differential corpus.
 */
object Net {
    /** `char.IsWhiteSpace` of .NET: Unicode space, line and paragraph separators, U+0009..U+000D and U+0085. */
    fun isWhiteSpace(c: Char): Boolean {
        val code = c.code
        if (code in 9..13 || code == 0x85) return true
        val type = Character.getType(c)
        return type == Character.SPACE_SEPARATOR.toInt() || type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt()
    }

    fun trim(s: String): String {
        var start = 0
        var end = s.length
        while (start < end && isWhiteSpace(s[start])) start++
        while (end > start && isWhiteSpace(s[end - 1])) end--
        return s.substring(start, end)
    }

    /**
     * `ToLowerInvariant`: simple one-to-one case mapping per code point (no special casing: the JDK's `lowercase` turns
     * U+0130 into two characters), and U+0130 itself stays as it is, as in .NET's invariant culture.
     */
    fun lowerInvariant(s: String): String {
        var plain = true
        for (c in s) if (c.code >= 0x80 || c in 'A'..'Z') { plain = false; break }
        if (plain) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            sb.appendCodePoint(if (cp == 0x130) cp else Character.toLowerCase(cp))
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    /** UTF-8 of `length` chars at `index`; a lone surrogate encodes as U+FFFD, like .NET. */
    fun utf8(input: String, index: Int, length: Int): ByteArray {
        if (length == 1 && input[index].isSurrogate()) return byteArrayOf(0xEF.toByte(), 0xBF.toByte(), 0xBD.toByte())
        return input.substring(index, index + length).toByteArray(Charsets.UTF_8)
    }

    /** UTF-8 decoding that replaces malformed input with U+FFFD. */
    fun decodeUtf8(bytes: ByteArray): String =
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
            .replaceWith("�").decode(ByteBuffer.wrap(bytes)).toString()

    private fun hex(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun escapedByte(s: String, i: Int): Int =
        if (i + 2 < s.length && s[i] == '%' && hex(s[i + 1]) >= 0 && hex(s[i + 2]) >= 0) hex(s[i + 1]) * 16 + hex(s[i + 2]) else -1

    /**
     * `Uri.UnescapeDataString`: decodes %XX; a run of escapes that is a valid UTF-8 sequence becomes its character, an
     * invalid sequence stays escaped as written. `+` is not special.
     */
    fun unescapeDataString(s: String): String {
        if (!s.contains('%')) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val b = escapedByte(s, i)
            if (b < 0) { sb.append(s[i]); i++; continue }
            if (b < 0x80) { sb.append(b.toChar()); i += 3; continue }
            val need = when (b) { in 0xC2..0xDF -> 2; in 0xE0..0xEF -> 3; in 0xF0..0xF4 -> 4; else -> 0 }
            var consumed = 0
            if (need > 0) {
                val bytes = ByteArray(need)
                bytes[0] = b.toByte()
                var ok = true
                for (k in 1 until need) {
                    val n = escapedByte(s, i + 3 * k)
                    if (n < 0 || n and 0xC0 != 0x80) { ok = false; break }
                    bytes[k] = n.toByte()
                }
                if (ok) {
                    val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    val text = try { decoder.decode(ByteBuffer.wrap(bytes)).toString() } catch (e: java.nio.charset.CharacterCodingException) { null }
                    if (text != null) { sb.append(text); consumed = 3 * need }
                }
            }
            if (consumed > 0) i += consumed else { sb.append(s, i, i + 3); i += 3 }
        }
        return sb.toString()
    }
}
