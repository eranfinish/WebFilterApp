package com.webfilter.core.urls

import com.webfilter.core.model.PatternType
import com.webfilter.core.text.Net
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * How specific a match is (README section 5). Higher wins: tier first (Prefix 4 > exact host 3 > subdomain/wildcard 2 >
 * regex 1), then the number of labels in the pattern host, then the prefix path length.
 */
data class Specificity(val tier: Int, val labels: Int, val pathLength: Int) : Comparable<Specificity> {
    override fun compareTo(other: Specificity): Int = when {
        tier != other.tier -> tier.compareTo(other.tier)
        labels != other.labels -> labels.compareTo(other.labels)
        else -> pathLength.compareTo(other.pathLength)
    }

    companion object {
        const val REGEX_TIER = 1
        const val SUBDOMAIN_TIER = 2
        const val EXACT_HOST_TIER = 3
        const val PREFIX_TIER = 4
    }
}

/** A rule pattern compiled once and matched many times. */
sealed class CompiledPattern {
    abstract val type: PatternType

    /** The pattern in canonical form (normalized host, lowercase path for prefix rules). */
    abstract val canonical: String

    abstract fun matches(url: NormalizedUrl): Specificity?

    override fun toString(): String = "$type:$canonical"
}

/** Base for patterns keyed by a host, so the evaluator can index them by host suffix. */
sealed class HostPattern(val host: String, val hostKind: HostKind) : CompiledPattern() {
    val labels: Int = if (hostKind == HostKind.IPv6) 1 else host.count { it == '.' } + 1
}

class DomainPattern(host: String, kind: HostKind) : HostPattern(host, kind) {
    override val type get() = PatternType.Domain
    override val canonical get() = host

    override fun matches(url: NormalizedUrl): Specificity? {
        val m = PatternMatcher.hostMatches(host, hostKind, url) ?: return null
        return Specificity(if (m) Specificity.EXACT_HOST_TIER else Specificity.SUBDOMAIN_TIER, labels, 0)
    }
}

class WildcardPattern(baseHost: String) : HostPattern(baseHost, HostKind.Domain) {
    override val type get() = PatternType.Wildcard
    override val canonical get() = "*.$host"

    override fun matches(url: NormalizedUrl): Specificity? {
        val exact = PatternMatcher.hostMatches(host, HostKind.Domain, url)
        if (exact == null || exact) return null
        return Specificity(Specificity.SUBDOMAIN_TIER, labels, 0)
    }
}

class PrefixPattern(host: String, kind: HostKind, /** Lowercase, starts with '/'. */ val path: String) : HostPattern(host, kind) {
    override val type get() = PatternType.Prefix
    override val canonical get() = (if (hostKind == HostKind.IPv6) "[$host]" else host) + path

    override fun matches(url: NormalizedUrl): Specificity? {
        if (PatternMatcher.hostMatches(host, hostKind, url) == null || !pathMatches(url.path)) return null
        return Specificity(Specificity.PREFIX_TIER, labels, path.length)
    }

    private fun pathMatches(urlPath: String): Boolean {
        if (!urlPath.regionMatches(0, path, 0, path.length, ignoreCase = true)) return false
        // Segment boundary: "/r/learn" matches "/r/learn" and "/r/learn/x", not "/r/learnmore". The query is not in the path.
        return path[path.length - 1] == '/' || urlPath.length == path.length || urlPath[path.length] == '/'
    }
}

class RegexPattern(private val source: String, private val regex: Pattern) : CompiledPattern() {
    override val type get() = PatternType.Regex
    override val canonical get() = source

    fun isMatch(href: String): Boolean = regex.matcher(href).find()

    override fun matches(url: NormalizedUrl): Specificity? =
        if (isMatch(url.href)) Specificity(Specificity.REGEX_TIER, 0, 0) else null
}

sealed class CompileResult {
    data class Ok(val pattern: CompiledPattern) : CompileResult()
    data class Error(val message: String) : CompileResult()
}

/** Compiles rule patterns (README section 5). Port of the C# `PatternMatcher`. */
class PatternMatcher(private val urls: UrlNormalizer) {

    fun tryCompile(pattern: String?, type: PatternType): CompileResult {
        val text = Net.trim(pattern ?: "")
        if (text.isEmpty()) return CompileResult.Error("The pattern is empty.")
        when (type) {
            PatternType.Domain -> {
                if (text.contains('*')) return CompileResult.Error("'$text' contains '*'. Use a wildcard pattern such as *.example.com.")
                val (host, kind) = urls.tryNormalizeHost(text) ?: return CompileResult.Error("'$text' is not a valid domain or IP address.")
                return CompileResult.Ok(DomainPattern(host, kind))
            }
            PatternType.Wildcard -> {
                if (!text.startsWith("*.") || text.indexOf('*', 1) >= 0)
                    return CompileResult.Error("'$text' is not a wildcard pattern. Write it as *.example.com.")
                val base = urls.tryNormalizeHost(text.substring(2))
                if (base == null || base.second != HostKind.Domain) return CompileResult.Error("'${text.substring(2)}' is not a valid domain.")
                return CompileResult.Ok(WildcardPattern(base.first))
            }
            PatternType.Prefix -> return compilePrefix(text)
            PatternType.Regex -> {
                if (!Re2Subset.isCompatible(text)) return CompileResult.Error("The regular expression uses a feature RE2 does not support.")
                val java = Re2Subset.toJava(text) ?: return CompileResult.Error("The regular expression uses a construct this engine does not translate.")
                return try {
                    CompileResult.Ok(RegexPattern(text, Pattern.compile(java, REGEX_FLAGS)))
                } catch (e: PatternSyntaxException) {
                    CompileResult.Error("Invalid regular expression: ${e.description}")
                }
            }
        }
    }

    fun compile(pattern: String, type: PatternType): CompiledPattern =
        when (val r = tryCompile(pattern, type)) {
            is CompileResult.Ok -> r.pattern
            is CompileResult.Error -> throw IllegalArgumentException(r.message)
        }

    private fun compilePrefix(input: String): CompileResult {
        var text = input
        for (scheme in listOf("http://", "https://")) {
            if (text.startsWith(scheme, ignoreCase = true)) { text = text.substring(scheme.length); break }
        }
        val cut = text.indexOfFirst { it == '?' || it == '#' }
        if (cut >= 0) text = text.substring(0, cut)

        val slash = text.indexOfFirst { it == '/' || it == '\\' }
        val hostText = if (slash < 0) text else text.substring(0, slash)
        if (hostText.contains('*')) return CompileResult.Error("'$text' contains '*'. Prefix patterns take a plain host.")
        val (host, kind) = urls.tryNormalizeHost(hostText) ?: return CompileResult.Error("'$hostText' is not a valid domain or IP address.")
        val path = Net.lowerInvariant(UrlNormalizer.normalizePath(if (slash < 0) "" else text.substring(slash)))
        return CompileResult.Ok(PrefixPattern(host, kind, path))
    }

    companion object {
        // CASE_INSENSITIVE|UNICODE_CASE like RegexOptions.IgnoreCase|CultureInvariant; UNIX_LINES so only '\n' is a line
        // terminator for '.' and '$' (as in .NET); UNICODE_CHARACTER_CLASS so \w \d \s \b are Unicode (as in .NET).
        private const val REGEX_FLAGS =
            Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE or Pattern.UNIX_LINES or Pattern.UNICODE_CHARACTER_CLASS

        /**
         * Domain-rule host match: equal, or (for domains) a subdomain at a label boundary. IPs match only themselves.
         * Returns null for no match, true for an exact match, false for a subdomain match.
         */
        fun hostMatches(patternHost: String, patternKind: HostKind, url: NormalizedUrl): Boolean? {
            if (url.hostKind != patternKind) return null
            val host = url.host
            if (host.length == patternHost.length) return if (host == patternHost) true else null
            val sub = patternKind == HostKind.Domain && host.length > patternHost.length + 1 &&
                host[host.length - patternHost.length - 1] == '.' && host.endsWith(patternHost)
            return if (sub) false else null
        }
    }
}

/**
 * What a rule's regex may use: the check of the C# `DnrPatterns.IsRe2Compatible` (no lookaround, backreferences, atomic
 * groups, possessive quantifiers), which is what `RuleValidator` enforces on entry. A rule that fails it never matches.
 */
object Re2Subset {
    fun isCompatible(pattern: String): Boolean {
        if (pattern.isEmpty()) return false
        var inClass = false
        var i = 0
        while (i < pattern.length) {
            val c = pattern[i]
            val next = if (i + 1 < pattern.length) pattern[i + 1] else '\u0000'
            if (c == '\\') {
                if (next == '\u0000' || next in '1'..'9' || next == 'k' || next == 'g' || next == 'Z' || next == 'G') return false
                i += 2
                continue
            }
            if (inClass) {
                if (c == ']') inClass = false
                i++
                continue
            }
            when {
                c == '[' -> {
                    inClass = true
                    if (next == '^') i++
                    if (i + 1 < pattern.length && pattern[i + 1] == ']') i++
                }
                c == '(' && next == '?' -> {
                    val kind = if (i + 2 < pattern.length) pattern[i + 2] else '\u0000'
                    val after = if (i + 3 < pattern.length) pattern[i + 3] else '\u0000'
                    if (kind == '=' || kind == '!' || kind == '>' || kind == '#' || (kind == '<' && (after == '=' || after == '!'))) return false
                }
                (c == '*' || c == '+' || c == '?' || c == '}') && next == '+' -> return false
            }
            i++
        }
        return !inClass
    }

    private val QUANTIFIER = Regex("""\{(\d+)(,(\d*))?}""")
    private const val MAX_REPEAT = 1000

    /**
     * Translates a pattern written for .NET/RE2 into Java syntax, or returns null for what is not translated. Java and .NET
     * disagree on constructs that would silently change what a rule matches: a `{` that does not start a quantifier is a
     * literal in .NET and an error in Java; `&&` and a nested `[` inside a class are literals in .NET but operators in Java;
     * Java has escapes (`\h`, `\R`, `\Q`) that .NET and RE2 do not. Not translated (the rule then never matches): class
     * subtraction (`[a-z-[aeiou]]`), the inline option `n`, `(?P<name>`, unknown escapes, repeat counts above 1000.
     */
    fun toJava(pattern: String): String? {
        val sb = StringBuilder(pattern.length + 8)
        var inClass = false
        var i = 0
        while (i < pattern.length) {
            val c = pattern[i]
            if (c == '\\') {
                if (i + 1 >= pattern.length) return null
                val n = pattern[i + 1]
                when {
                    n in '0'..'9' -> return null
                    isAsciiLetter(n) -> when (n) {
                        'd', 'D', 'w', 'W', 's', 'S', 'A', 'z', 't', 'n', 'r', 'f', 'e', 'a' -> sb.append('\\').append(n)
                        'b', 'B' -> { if (inClass) return null; sb.append('\\').append(n) }
                        'v' -> sb.append("\\x0B")
                        'x' -> { if (!hex(pattern, i + 2, 2)) return null; sb.append(pattern, i, i + 4); i += 2 }
                        'u' -> { if (!hex(pattern, i + 2, 4)) return null; sb.append(pattern, i, i + 6); i += 4 }
                        'c' -> { if (i + 2 >= pattern.length || !isAsciiLetter(pattern[i + 2])) return null; sb.append(pattern, i, i + 3); i += 1 }
                        'p', 'P' -> {
                            val close = if (i + 2 < pattern.length && pattern[i + 2] == '{') pattern.indexOf('}', i + 3) else -1
                            if (close < 0) return null
                            sb.append(pattern, i, close + 1)
                            i = close - 1
                        }
                        else -> return null
                    }
                    else -> sb.append('\\').append(n)
                }
                i += 2
                continue
            }
            if (inClass) {
                when {
                    c == ']' -> { inClass = false; sb.append(c) }
                    c == '[' -> sb.append("\\[")
                    c == '&' -> sb.append("\\&")
                    c == '-' && i + 1 < pattern.length && pattern[i + 1] == '[' -> return null
                    else -> sb.append(c)
                }
                i++
                continue
            }
            when (c) {
                '[' -> {
                    inClass = true
                    sb.append('[')
                    if (i + 1 < pattern.length && pattern[i + 1] == '^') { sb.append('^'); i++ }
                    if (i + 1 < pattern.length && pattern[i + 1] == ']') { sb.append("\\]"); i++ }
                }
                '{' -> {
                    val m = QUANTIFIER.matchAt(pattern, i)
                    if (m == null) sb.append("\\{")
                    else {
                        val low = m.groupValues[1]
                        val high = m.groupValues[3].ifEmpty { low }
                        if (low.length > 4 || high.length > 4 || low.toInt() > MAX_REPEAT || high.toInt() > MAX_REPEAT) return null
                        sb.append(m.value)
                        i += m.value.length - 1
                    }
                }
                '(' -> {
                    if (i + 1 < pattern.length && pattern[i + 1] == '?') {
                        val rest = pattern.substring(i + 2)
                        when {
                            rest.startsWith("P<") -> return null
                            rest.startsWith("'") -> {
                                val end = rest.indexOf('\'', 1)
                                if (end < 2) return null
                                sb.append("(?<").append(rest, 1, end).append('>')
                                i += 2 + end
                            }
                            else -> {
                                val opt = Regex("^[a-z]*(-[a-z]*)?[:)]").find(rest)
                                if (opt != null && opt.value.contains('n')) return null
                                sb.append("(?")
                                i++
                            }
                        }
                    } else sb.append(c)
                }
                else -> sb.append(c)
            }
            i++
        }
        return if (inClass) null else sb.toString()
    }

    private fun isAsciiLetter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'

    private fun hex(s: String, from: Int, count: Int): Boolean =
        from + count <= s.length && (from until from + count).all { s[it] in '0'..'9' || s[it] in 'a'..'f' || s[it] in 'A'..'F' }
}
