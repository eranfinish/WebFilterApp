package com.webfilter.core.chrome

import com.webfilter.core.urls.HostKind
import com.webfilter.core.urls.NormalizedUrl

/**
 * One entry of Chrome's `URLBlocklist` / `URLAllowlist`: `[.]host[:port][/path][?key=value&...]`, or `*` for every URL.
 * A host without a leading dot also matches its subdomains; with it, the host only. No scheme is written (Chrome then
 * matches every scheme, which is only ever stricter than the engine's http/https).
 */
data class ChromeUrlFilter(
    /** Lowercase ASCII host; IPv6 without brackets. Empty for the match-all filter. */
    val host: String,
    val hostKind: HostKind = HostKind.Domain,
    /** True: the host itself only (written with a leading dot). */
    val exactHost: Boolean = false,
    /** Empty (any path) or starts with '/'. */
    val path: String = "",
    /** `key=value` pairs, all of which must be present in the URL's query (any order). */
    val query: List<String> = emptyList(),
    val port: Int? = null,
) {
    val matchesAll: Boolean get() = host.isEmpty()

    fun text(): String {
        if (matchesAll) return "*"
        val sb = StringBuilder()
        if (exactHost) sb.append('.')
        sb.append(if (hostKind == HostKind.IPv6) "[$host]" else host)
        if (port != null) sb.append(':').append(port)
        if (path.isNotEmpty() || query.isNotEmpty()) sb.append(path.ifEmpty { "/" })
        if (query.isNotEmpty()) sb.append('?').append(query.joinToString("&"))
        return sb.toString()
    }

    override fun toString(): String = text()

    /** The host and path-or-query part of the filter as a URL-ish form for probing. */
    internal fun withExactHost(exact: Boolean) = copy(exactHost = exact)

    companion object {
        val MatchAll = ChromeUrlFilter("")

        /**
         * True when [path] continues [filter]'s path without a `/` (`/explorex` for `/explore`): a URL the plain prefix matches
         * but the engine's segment-bounded prefix does not. False for a filter whose path is empty or ends with `/`.
         */
        fun isSiblingPath(filter: ChromeUrlFilter, path: String): Boolean {
            val p = filter.path
            return p.isNotEmpty() && !p.endsWith("/") && path.length > p.length && path.startsWith(p) && path[p.length] != '/'
        }

        /**
         * The filter that matches the URLs [a] matches in Chrome and [b] matches as the engine reads it, as far as one filter can
         * say it, or null when there are none. The more specific host wins and the queries are united. The path is the longer of
         * two paths that are prefixes of each other ignoring case (the engine's rules ignore case, Chrome's filters do not), kept
         * in [a]'s spelling over [a]'s length: an allow `/Foo/` and a block `/foo/bar` give `/Foo/bar`, which Chrome's allow opens.
         */
        internal fun intersect(a: ChromeUrlFilter, b: ChromeUrlFilter): ChromeUrlFilter? {
            if (a.matchesAll) return b
            if (b.matchesAll) return a
            if (a.hostKind != b.hostKind) return null
            val (longer, shorter) = if (a.host.length >= b.host.length) a to b else b to a
            val sameHost = a.host == b.host
            if (!sameHost) {
                if (longer.hostKind != HostKind.Domain || !longer.host.endsWith("." + shorter.host) || shorter.exactHost) return null
            }
            val exact = if (sameHost) a.exactHost || b.exactHost else longer.exactHost
            val path = when {
                a.path.startsWith(b.path, ignoreCase = true) -> a.path
                b.path.startsWith(a.path, ignoreCase = true) -> a.path + b.path.substring(a.path.length)
                else -> return null
            }
            val port = if (a.port != null && b.port != null && a.port != b.port) return null else a.port ?: b.port
            return ChromeUrlFilter(longer.host, longer.hostKind, exact, path, (a.query + b.query).distinct(), port)
        }

        /** Parses a filter in the form [text] writes. Null when the text is not in that form (no scheme support). */
        fun parse(text: String): ChromeUrlFilter? {
            if (text == "*") return MatchAll
            if (text.isEmpty() || text.contains("://")) return null
            var rest = text
            val exact = rest.startsWith('.')
            if (exact) rest = rest.substring(1)
            val queryAt = rest.indexOf('?')
            val query = if (queryAt < 0) emptyList() else rest.substring(queryAt + 1).split('&').filter { it.isNotEmpty() }
            if (queryAt >= 0) rest = rest.substring(0, queryAt)
            val slash = rest.indexOf('/')
            val path = if (slash < 0) "" else rest.substring(slash)
            var authority = if (slash < 0) rest else rest.substring(0, slash)
            var kind = HostKind.Domain
            var port: Int? = null
            if (authority.startsWith('[')) {
                val close = authority.indexOf(']')
                if (close < 0) return null
                val after = authority.substring(close + 1)
                if (after.startsWith(':')) port = after.substring(1).toIntOrNull() ?: return null
                authority = authority.substring(1, close)
                kind = HostKind.IPv6
            } else {
                val colon = authority.lastIndexOf(':')
                if (colon >= 0) {
                    port = authority.substring(colon + 1).toIntOrNull() ?: return null
                    authority = authority.substring(0, colon)
                }
                if (authority.isNotEmpty() && authority.all { it in '0'..'9' || it == '.' } && authority.count { it == '.' } == 3) kind = HostKind.IPv4
            }
            if (authority.isEmpty()) return null
            return ChromeUrlFilter(authority, kind, exact, path, query, port)
        }
    }
}

/**
 * A model of how Chrome applies `URLBlocklist` and `URLAllowlist` to a URL, used to check a compilation (and by the tests).
 *
 * What the spikes proved (spikes/A0-3, A0-3b, Chrome 91 and 145): `*` blocks everything, a more specific allow beats a
 * block (host over `*`, path over host), the same filter in both lists is allowed, a host filter also matches subdomains,
 * a port in the filter scopes it, a `?key=value` filter matches the exact pair in any order and position (`udm=21` does
 * not match `udm=2`).
 *
 * Checked in real Chrome on the tablet emulator (2026-12-01): a path filter is a plain, case-sensitive text prefix
 * ([pathPrefix], [pathCaseSensitive]; `tiktok.com/explore` matched `/explorex`, `/wiki/roblox` did not match `/wiki/Roblox`).
 * ASSUMED and not proved: that a filter without a leading dot never beats one with it only when it is less specific.
 *
 * Precedence is deliberately pessimistic towards the blocks: a block wins only when it is at least as specific as every
 * matching allow in every dimension (exact host, host length, path length, query pairs) and strictly more specific in one;
 * in every other case, a tie included, the allow wins. Chromium's real order is a total order over the same dimensions, so
 * whatever it picks, a block this model reports as blocking is blocked there too.
 */
class ChromeUrlFilterModel(
    blocks: List<ChromeUrlFilter>,
    allows: List<ChromeUrlFilter>,
    private val pathPrefix: Boolean = true,
    private val pathCaseSensitive: Boolean = true,
) {
    /** The filters of the verdict that decided it, for diagnostics and for fixing a compilation. */
    class Verdict(val blocked: Boolean, val matchingBlocks: List<ChromeUrlFilter>, val matchingAllows: List<ChromeUrlFilter>) {
        /** The matching blocks that no other matching block beats. */
        val strongestBlocks: List<ChromeUrlFilter> = matchingBlocks.filter { b -> matchingBlocks.none { o -> o !== b && ChromeUrlFilterModel.moreSpecific(o, b) } }

        /** The allows that no strongest block beats: what lets the URL through. */
        val decidingAllows: List<ChromeUrlFilter> =
            if (blocked || matchingBlocks.isEmpty()) emptyList() else matchingAllows.filter { a -> strongestBlocks.none { b -> ChromeUrlFilterModel.moreSpecific(b, a) } }
    }

    private class Indexed(val filter: ChromeUrlFilter, val allow: Boolean)

    private val byHost = HashMap<String, MutableList<Indexed>>()
    private val matchAll = ArrayList<Indexed>()

    init {
        for (b in blocks) add(Indexed(b, false))
        for (a in allows) add(Indexed(a, true))
    }

    private fun add(i: Indexed) {
        if (i.filter.matchesAll) matchAll.add(i) else byHost.getOrPut(i.filter.host) { ArrayList() }.add(i)
    }

    fun evaluate(url: NormalizedUrl): Verdict {
        val blocks = ArrayList<ChromeUrlFilter>()
        val allows = ArrayList<ChromeUrlFilter>()
        fun take(i: Indexed) { if (matches(i.filter, url)) (if (i.allow) allows else blocks).add(i.filter) }
        matchAll.forEach(::take)
        var suffix = url.host
        while (true) {
            byHost[suffix]?.forEach(::take)
            val dot = if (url.hostKind == HostKind.Domain) suffix.indexOf('.') else -1
            if (dot < 0) break
            suffix = suffix.substring(dot + 1)
        }
        val blocked = blocks.isNotEmpty() && blocks.any { b -> allows.all { a -> moreSpecific(b, a) } }
        return Verdict(blocked, blocks, allows)
    }

    private fun matches(f: ChromeUrlFilter, url: NormalizedUrl): Boolean {
        if (f.matchesAll) return true
        if (f.hostKind != url.hostKind) return false
        if (f.exactHost && f.host != url.host) return false
        if (f.port != null && f.port != (url.port ?: if (url.scheme == "https") 443 else 80)) return false
        if (f.path.isNotEmpty()) {
            val ok = if (pathPrefix) url.path.startsWith(f.path, ignoreCase = !pathCaseSensitive) else url.path.equals(f.path, ignoreCase = !pathCaseSensitive)
            if (!ok) return false
        }
        if (f.query.isNotEmpty()) {
            val pairs = url.query.split('&').toSet()
            if (!f.query.all { it in pairs }) return false
        }
        return true
    }

    companion object {
        /** [block] dominates [allow]: at least as specific in every dimension, strictly in one. A tie is the allow's. */
        internal fun moreSpecific(block: ChromeUrlFilter, allow: ChromeUrlFilter): Boolean {
            val exact = (if (block.exactHost) 1 else 0) - (if (allow.exactHost) 1 else 0)
            val host = block.host.length - allow.host.length
            val path = block.path.length - allow.path.length
            val query = block.query.size - allow.query.size
            val all = intArrayOf(exact, host, path, query)
            return all.all { it >= 0 } && all.any { it > 0 }
        }
    }
}
