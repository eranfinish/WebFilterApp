package com.webfilter.core.chrome

import com.webfilter.core.model.BuiltinBlock
import com.webfilter.core.model.EffectiveUrlPolicy
import com.webfilter.core.model.FamilyConfig
import com.webfilter.core.model.FilterMode
import com.webfilter.core.model.PatternType
import com.webfilter.core.model.Role
import com.webfilter.core.model.Rule
import com.webfilter.core.model.RuleAction
import com.webfilter.core.model.YouTubeMode
import com.webfilter.core.text.Net
import com.webfilter.core.urls.DomainPattern
import com.webfilter.core.urls.CompileResult
import com.webfilter.core.urls.HostKind
import com.webfilter.core.urls.NormalizedUrl
import com.webfilter.core.urls.PatternMatcher
import com.webfilter.core.urls.PrefixPattern
import com.webfilter.core.urls.RegexPattern
import com.webfilter.core.urls.RuleEvaluator
import com.webfilter.core.urls.UrlNormalizer
import com.webfilter.core.urls.WildcardPattern
import com.webfilter.core.youtube.YouTubeUrlParser
import java.time.Instant

/**
 * Compiles a member's effective URL policy into the Chrome managed policies of ANDROID-PLAN section 3: the counterpart of
 * the C# `DnrCompiler`, with Chrome's much smaller filter language.
 *
 * Rules of the compilation:
 *  - A block rule is never silently lost. It becomes the filter that means the same thing ([ChromeEnforcement.Exact]),
 *    a wider filter ([ChromeEnforcement.Stricter]), or it is reported ([ChromeEnforcement.Partial] or
 *    [ChromeEnforcement.NotEnforceable]) with the reason. A block is never narrowed.
 *  - An allow is written only if Chrome would not open a URL the engine blocks. Chrome ranks filters by specificity and lets
 *    the allow win a tie, while the engine ranks a member's rules above the global ones: the result is checked against the
 *    engine on representative URLs ([ChromeUrlFilterModel]), and an allow that lets a blocked URL through is narrowed to the
 *    exact host, or left out, which is only ever stricter.
 *  - The engine is the oracle: [RuleEvaluator], [UrlNormalizer] and the YouTube parser of this module.
 *
 * Not compiled (the caller decides): a paused member, homework mode.
 */
class ChromePolicyCompiler(
    private val urls: UrlNormalizer = UrlNormalizer(),
    private val maxEntriesPerList: Int = MAX_ENTRIES_PER_LIST,
) {
    private val matcher = PatternMatcher(urls)
    private val evaluator = RuleEvaluator(matcher, urls)
    private val youtube = YouTubeUrlParser(urls)

    /** The member's policy at [now]; [timeUp] is the state of an expired daily limit or a closed schedule window. */
    fun compile(config: FamilyConfig, memberId: String, now: Instant, timeUp: Boolean = false): ChromeCompilation =
        compile(EffectiveUrlPolicy.forMember(config, memberId, now), config.member(memberId).role, timeUp)

    fun compile(policy: EffectiveUrlPolicy, role: Role, timeUp: Boolean = false): ChromeCompilation {
        // An unrestricted member, and the parents' baseline, get no managed policy from this compiler.
        if (policy.mode == FilterMode.Unrestricted || policy.baseline) return ChromeCompilation(ChromePolicySet.None, emptyList())
        return Run(policy, role, timeUp).run()
    }

    /** One rule, or one fixed part of the policy, on its way to Chrome. */
    private class Entry(val ruleId: String?, val origin: RuleOrigin, val type: PatternType?, val pattern: String, val action: RuleAction?) {
        var filters: List<ChromeUrlFilter> = emptyList()
        var original: List<ChromeUrlFilter> = emptyList()
        var enforcement = ChromeEnforcement.Exact
        var reason = ChromeFindingReason.Translated
        var unverified = false
        var note = ""
        var narrowed = false
        /** A page approval written as a plain prefix: the sibling paths it also opens are accepted ([ChromeEnforcement.Wider]). */
        var opensSiblings = false
        val isAllow get() = action == RuleAction.Allow
        val isBlock get() = action == RuleAction.Block

        fun set(filters: List<ChromeUrlFilter>, enforcement: ChromeEnforcement, reason: ChromeFindingReason, unverified: Boolean = false, note: String = "") {
            this.filters = filters
            this.original = filters
            this.enforcement = enforcement
            this.reason = reason
            this.unverified = unverified
            this.note = note
        }
    }

    private inner class Run(val policy: EffectiveUrlPolicy, val role: Role, val timeUp: Boolean) {
        val entries = ArrayList<Entry>()
        val matchAll = timeUp || policy.mode == FilterMode.Allowlist

        fun run(): ChromeCompilation {
            if (timeUp) buildTimeUp() else buildNormal()
            verifyAllows()
            return finish()
        }

        // ---- building ----

        fun buildNormal() {
            // The mode entry comes first: the limit must never push out the filter that blocks everything.
            if (policy.mode == FilterMode.Allowlist) {
                entries.add(Entry(null, RuleOrigin.Mode, null, "*", RuleAction.Block).also {
                    it.set(listOf(ChromeUrlFilter.MatchAll), ChromeEnforcement.Exact, ChromeFindingReason.AllowlistModeBlocksEverything)
                })
            } else {
                entries.add(Entry(null, RuleOrigin.Mode, null, "IP-literal URLs that no rule allows", RuleAction.Block).also {
                    it.set(emptyList(), ChromeEnforcement.NotEnforceable, ChromeFindingReason.IpLiteralGateNotExpressible,
                        note = "Blocklist mode blocks an IP-literal URL unless a rule allows it; Chrome has no filter for 'any IP address'. The tunnel's host veto applies the gate by name.")
                })
            }
            policy.builtinBlocks.forEach(::addBuiltin)
            policy.memberRules.forEach { addRule(it, RuleOrigin.Member) }
            policy.globalRules.forEach { addRule(it, RuleOrigin.Global) }
            for (c in policy.categoryDomains) addPattern(null, RuleOrigin.Category, PatternType.Domain, c.domain, c.action)
            addYouTube()
        }

        fun buildTimeUp() {
            entries.add(Entry(null, RuleOrigin.Mode, null, "*", RuleAction.Block).also {
                it.set(listOf(ChromeUrlFilter.MatchAll), ChromeEnforcement.Exact, ChromeFindingReason.TimeUpBlocksEverything)
            })
            policy.builtinBlocks.forEach(::addBuiltin)
            val always = (policy.memberRules.map { it to RuleOrigin.Member } + policy.globalRules.map { it to RuleOrigin.Global })
                .filter { (r, _) -> r.alwaysAllowed && r.action == RuleAction.Allow }
            for ((r, origin) in always) addRule(r, origin)
        }

        fun addRule(rule: Rule, origin: RuleOrigin) = addPattern(rule.id, origin, rule.type, rule.pattern, rule.action)

        fun addBuiltin(b: BuiltinBlock) {
            val translation = BuiltinFilters.forRuleId(b.rule.id)
            if (translation == null) {
                addPattern(b.rule.id, RuleOrigin.Builtin, b.rule.type, b.rule.pattern, RuleAction.Block)
                return
            }
            val e = Entry(b.rule.id, RuleOrigin.Builtin, b.rule.type, b.rule.pattern, RuleAction.Block)
            val filters = translation.filters.map { ChromeUrlFilter.parse(it) ?: error("Built-in filter '$it' does not parse") }
            e.set(filters, if (translation.coversEveryCountryDomain) ChromeEnforcement.Exact else ChromeEnforcement.Partial,
                if (translation.coversEveryCountryDomain) ChromeFindingReason.Translated else ChromeFindingReason.BuiltinOnlyListedCountryDomains,
                unverified = true, note = "Query and path matching of these filters follow the A0.3b spike (udm=2 on google.com); other hosts are unchecked.")
            entries.add(e)
        }

        fun addPattern(ruleId: String?, origin: RuleOrigin, type: PatternType, pattern: String, action: RuleAction) {
            val e = Entry(ruleId, origin, type, pattern, action)
            entries.add(e)
            when (val compiled = matcher.tryCompile(pattern, type)) {
                is CompileResult.Error -> e.set(emptyList(), ChromeEnforcement.Exact, ChromeFindingReason.InvalidPatternNeverMatches, note = compiled.message)
                is CompileResult.Ok -> translate(e, compiled.pattern, action)
            }
            // The engine decides a YouTube host by the YouTube mode alone and never reads a URL rule on it (normal state).
            if (!timeUp && e.filters.isNotEmpty() && e.filters.all { it.hostKind == HostKind.Domain && youtube.isYouTubeHost(it.host) }) {
                e.set(emptyList(), ChromeEnforcement.Exact, ChromeFindingReason.UrlRuleOnYouTubeHostIgnoredByEngine)
            }
        }

        fun translate(e: Entry, p: com.webfilter.core.urls.CompiledPattern, action: RuleAction) {
            when (p) {
                is DomainPattern -> e.set(listOf(ChromeUrlFilter(p.host, p.hostKind)), ChromeEnforcement.Exact, ChromeFindingReason.Translated)
                is WildcardPattern ->
                    if (action == RuleAction.Block)
                        e.set(listOf(ChromeUrlFilter(p.host)), ChromeEnforcement.Stricter, ChromeFindingReason.WildcardBlockWidenedToBaseHost,
                            note = "Chrome cannot match subdomains only: ${p.host} itself is blocked too.")
                    else
                        // Written as the host and its subdomains and then checked: kept only if the engine allows the base host too.
                        e.set(listOf(ChromeUrlFilter(p.host)), ChromeEnforcement.Exact, ChromeFindingReason.Translated)
                is PrefixPattern -> translatePrefix(e, p, action)
                is RegexPattern ->
                    if (action == RuleAction.Block)
                        e.set(emptyList(), ChromeEnforcement.NotEnforceable, ChromeFindingReason.RegexBlockNotExpressible,
                            note = "Chrome's URL filters have no regular expressions.")
                    else
                        e.set(emptyList(), ChromeEnforcement.Stricter, ChromeFindingReason.RegexAllowNotExpressible,
                            note = "The URLs this regex allows stay blocked in Chrome.")
            }
        }

        /**
         * The path as the parents wrote it, normalized like the engine's path but not lowercased (non-ASCII characters are
         * percent-encoded with upper-case hex digits, as a browser sends them); null when it is not the engine's path. Chrome
         * compares paths case-sensitively (checked in real Chrome, 2026-12-01: a filter `/wiki/roblox` blocked `/wiki/roblox` and
         * let `/wiki/Roblox` and `/wiki/ROBLOX` through), so the spelling of the real page matters.
         */
        fun writtenPath(pattern: String, lowercasePath: String): String? {
            // The same cuts as PatternMatcher.tryCompile/compilePrefix: trim, scheme, then query and fragment, then the host.
            var text = Net.trim(pattern)
            for (scheme in listOf("http://", "https://")) {
                if (text.startsWith(scheme, ignoreCase = true)) { text = text.substring(scheme.length); break }
            }
            val cut = text.indexOfFirst { it == '?' || it == '#' }
            if (cut >= 0) text = text.substring(0, cut)
            val slash = text.indexOfFirst { it == '/' || it == '\\' }
            if (slash < 0) return null
            return UrlNormalizer.normalizePath(text.substring(slash)).takeIf { Net.lowerInvariant(it) == lowercasePath }
        }

        /**
         * The spellings a path rule is written in: the parents' spelling, the engine's lowercase path, and each with its `%xx`
         * escapes in upper case (the engine lowercases them, a browser sends `/wiki/%D7%A9`, not `/wiki/%d7%a9`).
         */
        fun pathSpellings(pattern: String, lowercasePath: String): List<String> {
            val written = writtenPath(pattern, lowercasePath)
            fun upperEscapes(s: String) = ESCAPE.replace(s) { it.value.uppercase() }
            return listOfNotNull(written, written?.let(::upperEscapes), upperEscapes(lowercasePath), lowercasePath).distinct()
        }

        /**
         * A path rule. The engine matches the path case-insensitively at a segment boundary; Chrome matches a case-sensitive plain
         * text prefix. The path is written twice, as the parents wrote it and in lowercase (the parents' decision, 2026-12-01).
         * A block whose path has letters is then [ChromeEnforcement.Partial]: other mixes of case escape Chrome (the tunnel sees
         * host names only). An allow opens only those two spellings, which is safe.
         */
        fun translatePrefix(e: Entry, p: PrefixPattern, action: RuleAction) {
            val path = p.path
            fun filter(pathText: String) = ChromeUrlFilter(p.host, p.hostKind, path = pathText)
            if (path == "/") { e.set(listOf(filter("")), ChromeEnforcement.Exact, ChromeFindingReason.Translated); return }
            val spellings = pathSpellings(e.pattern, path)
            val cased = path.any { it.lowercaseChar() != it.uppercaseChar() }
            if (action == RuleAction.Block) {
                val filters = spellings.map(::filter)
                when {
                    cased -> e.set(filters, ChromeEnforcement.Partial, ChromeFindingReason.PathCaseSensitiveInChrome,
                        note = "Chrome compares paths case-sensitively: written as ${spellings.joinToString(" and ")}; other mixes of upper and lower case are not blocked in Chrome.")
                    path.endsWith("/") -> e.set(filters, ChromeEnforcement.Exact, ChromeFindingReason.Translated)
                    else -> e.set(filters, ChromeEnforcement.Stricter, ChromeFindingReason.PathBlockIsAPrefixInChrome,
                        note = "The engine stops at a path-segment boundary; Chrome's filter is a plain prefix (checked in real Chrome, 2026-12-01) and also blocks ${path}x.")
                }
            } else {
                val filters = spellings.map(::filter)
                val caseNote = if (cased) " Chrome compares paths case-sensitively: only ${spellings.joinToString(" and ")} open." else ""
                if (path.endsWith("/")) e.set(filters, if (cased) ChromeEnforcement.Stricter else ChromeEnforcement.Exact, ChromeFindingReason.Translated, note = caseNote.trim())
                else {
                    e.set(filters, ChromeEnforcement.Wider, ChromeFindingReason.PathAllowAlsoOpensSiblings,
                        note = "Chrome's prefix also opens ${path}x (paths of this host that continue $path without a '/').$caseNote")
                    e.opensSiblings = true
                }
            }
        }

        fun addYouTube() {
            fun yt(pattern: String, action: RuleAction, enforcement: ChromeEnforcement, reason: ChromeFindingReason, vararg hosts: String) {
                entries.add(Entry(null, RuleOrigin.YouTubeMode, PatternType.Domain, pattern, action).also {
                    it.set(hosts.map { h -> ChromeUrlFilter(h) }, enforcement, reason)
                })
            }
            val hosts = arrayOf("youtube.com", "youtube-nocookie.com", "youtu.be")
            when (policy.youTube) {
                YouTubeMode.Off -> {
                    yt("YouTube (mode off)", RuleAction.Block, ChromeEnforcement.Exact, ChromeFindingReason.YouTubeOffBlocked, *hosts)
                    yt("YouTube sign-in host", RuleAction.Allow, ChromeEnforcement.Exact, ChromeFindingReason.YouTubeOffBlocked, YouTubeUrlParser.SIGN_IN_HOST)
                }
                YouTubeMode.Allowlist -> {
                    // The engine allows these pages and decides per channel from the page; Chrome cannot see the channel (ANDROID-PLAN section 3).
                    yt("YouTube (channels mode)", RuleAction.Block, ChromeEnforcement.Stricter, ChromeFindingReason.YouTubeChannelAllowlistBlocksHosts, *hosts)
                    yt("YouTube sign-in host", RuleAction.Allow, ChromeEnforcement.Exact, ChromeFindingReason.YouTubeOffBlocked, YouTubeUrlParser.SIGN_IN_HOST)
                }
                YouTubeMode.Restricted, YouTubeMode.Unrestricted ->
                    // Allowlist mode of the URL rules would block YouTube, which the engine always lets through in these modes.
                    if (policy.mode == FilterMode.Allowlist)
                        yt("YouTube (mode ${policy.youTube})", RuleAction.Allow, ChromeEnforcement.Exact, ChromeFindingReason.YouTubeHostsAllowedInAllowlistMode, *hosts)
            }
        }

        // ---- the engine as the oracle ----

        fun engineAllows(url: NormalizedUrl): Boolean {
            if (evaluator.builtinBlock(policy, url) != null) return false
            if (timeUp) return evaluator.matchingAlwaysAllowed(policy, url) != null
            if (youtube.isYouTubeHost(url.host)) return !(policy.youTube == YouTubeMode.Off && !youtube.isSignInHost(url.host))
            return evaluator.evaluate(policy, url).isAllowed
        }

        fun blockFilters() = entries.filter { it.isBlock }.flatMap { it.filters }
        fun allowFilters() = entries.filter { it.isAllow }.flatMap { it.filters }

        /** Probe URLs for the allows and for the blocks near them (same host, a parent host or a subdomain of an allow's host). */
        fun probes(blocks: List<ChromeUrlFilter>, allows: List<ChromeUrlFilter>): Set<NormalizedUrl> {
            val allowHosts = allows.map { it.host }.toSet()
            val allowSuffixes = HashSet<String>()
            for (h in allowHosts) {
                var s = h
                while (true) { allowSuffixes.add(s); val dot = s.indexOf('.'); if (dot < 0) break; s = s.substring(dot + 1) }
            }
            val related = blocks.filter { b -> !b.matchesAll && (b.host in allowSuffixes || hasSuffixIn(b.host, allowHosts)) }
            val out = LinkedHashSet<NormalizedUrl>()
            for (f in allows + related) for (u in probeUrls(f)) urls.tryNormalize(u)?.let(out::add)
            // Where an allow and a block overlap, the URLs of the overlap are the ones the two rank against each other: an allow
            // on a subdomain with a path or query block on the parent, for one. Neither filter's own probes reach them.
            for (a in allows) {
                if (a.matchesAll) continue
                for (b in related) ChromeUrlFilter.intersect(a, b)?.let { i -> for (u in probeUrls(i)) urls.tryNormalize(u)?.let(out::add) }
            }
            return out
        }

        fun hasSuffixIn(host: String, set: Set<String>): Boolean {
            var s = host
            while (true) {
                if (s in set) return true
                val dot = s.indexOf('.')
                if (dot < 0) return false
                s = s.substring(dot + 1)
            }
        }

        fun probeUrls(f: ChromeUrlFilter): List<String> {
            if (f.matchesAll) return emptyList()
            val hosts = if (f.exactHost || f.hostKind != HostKind.Domain) listOf(f.host) else listOf(f.host, "zzprobe.${f.host}")
            val paths = when {
                f.path.isEmpty() -> listOf("/")
                f.path.endsWith("/") -> listOf(f.path, f.path + "zzx")
                else -> listOf(f.path, f.path + "/zzx", f.path + "zzx")
            }
            val query = if (f.query.isEmpty()) "" else "?" + f.query.joinToString("&")
            val port = if (f.port == null) "" else ":${f.port}"
            return hosts.flatMap { h -> paths.map { p -> "https://" + (if (f.hostKind == HostKind.IPv6) "[$h]" else h) + port + p + query } }
        }

        /** True when [url] is a sibling path that the page approval behind [allow] opens by the accepted widening, and only that. */
        fun opensAsSibling(allow: ChromeUrlFilter, url: NormalizedUrl): Boolean =
            ChromeUrlFilter.isSiblingPath(allow, url.path) && entries.any { it.opensSiblings && allow in it.filters }

        /**
         * Narrows or drops every allow that lets Chrome open a URL the engine blocks, until none does. A narrowed allow is the
         * exact host (Chrome ranks it above the same host with subdomains); an allow that still leaks is dropped.
         */
        fun verifyAllows() {
            while (true) {
                val blocks = blockFilters()
                val allows = allowFilters()
                if (allows.isEmpty()) return
                val model = ChromeUrlFilterModel(blocks, allows)
                // The engine's rules ignore case: the block that should have won is found as if Chrome ignored case too. Without
                // it, an allow `/Foo/` that opens `/Foo/bar` past a block `/foo/bar` would be charged to `*` and dropped.
                val anyCase = ChromeUrlFilterModel(blocks, allows, pathCaseSensitive = false)
                val leaks = LinkedHashMap<ChromeUrlFilter, MutableSet<ChromeUrlFilter>>()
                for (url in probes(blocks, allows)) {
                    if (engineAllows(url)) continue
                    val verdict = model.evaluate(url)
                    if (verdict.blocked) continue
                    // The one widening that is accepted: a page approval opening its sibling paths. Any other URL is a leak.
                    if (verdict.decidingAllows.all { opensAsSibling(it, url) }) continue
                    val shouldWin = anyCase.evaluate(url).strongestBlocks.ifEmpty { verdict.strongestBlocks }
                    for (a in verdict.decidingAllows) leaks.getOrPut(a) { LinkedHashSet() }.addAll(shouldWin)
                }
                if (leaks.isEmpty()) return

                // First choice: keep the allow and add, to the block that should have won, the part of it that overlaps the allow.
                // It only repeats what the block already covers, so nothing is widened and the allow keeps what the engine gives it.
                val culprits = HashSet<ChromeUrlFilter>()
                for ((a, bs) in leaks) {
                    val additions = ArrayList<Pair<Entry, ChromeUrlFilter>>()
                    var complete = bs.isNotEmpty()
                    for (b in bs) {
                        val i = ChromeUrlFilter.intersect(a, b)?.takeIf { ChromeUrlFilterModel.moreSpecific(it, a) }
                        val owner = if (i == null) null else entries.firstOrNull { e -> e.isBlock && b in e.filters }
                        if (i == null || owner == null || i in owner.filters) { complete = false; break }
                        additions.add(owner to i)
                    }
                    if (!complete) { culprits.add(a); continue }
                    for ((owner, i) in additions) if (i !in owner.filters) owner.filters = owner.filters + i
                }

                // Otherwise the allow is narrowed to the exact host (Chrome ranks it above the same host with subdomains) or left out.
                if (culprits.isEmpty()) continue
                for (e in entries) {
                    if (!e.isAllow || e.filters.none { it in culprits }) continue
                    e.filters = e.filters.mapNotNull { f ->
                        if (f !in culprits) f
                        else if (!e.narrowed && !f.exactHost && f.hostKind == HostKind.Domain && f.path.isEmpty() && f.query.isEmpty()) f.withExactHost(true)
                        else null
                    }
                    e.narrowed = true
                }
            }
        }

        /** After [verifyAllows]: classifies the allows that were changed by whether the engine allowed anything they would have opened. */
        fun classifyChangedAllows() {
            val model = ChromeUrlFilterModel(blockFilters(), allowFilters())
            for (e in entries) {
                if (!e.isAllow || e.filters == e.original) continue
                val loses = e.original.flatMap(::probeUrls).mapNotNull(urls::tryNormalize).any { engineAllows(it) && model.evaluate(it).blocked }
                e.enforcement = if (loses) ChromeEnforcement.Stricter else ChromeEnforcement.Exact
                e.reason = if (loses) ChromeFindingReason.AllowNarrowedOrDropped else ChromeFindingReason.AllowChangedWithoutLoss
                e.note = (if (e.filters.isEmpty()) "Left out" else "Written as the exact host") + ": Chrome would have opened a URL the engine blocks."
            }
        }

        // ---- the result ----

        fun finish(): ChromeCompilation {
            classifyChangedAllows()
            val blockSeen = LinkedHashSet<String>()
            val allowSeen = LinkedHashSet<String>()
            val findings = ArrayList<ChromeFinding>()
            for (e in entries) {
                if (e.filters.isNotEmpty()) {
                    val seen = if (e.isAllow) allowSeen else blockSeen
                    val kept = e.filters.filter { f -> val t = f.text(); t in seen || (seen.size < maxEntriesPerList).also { if (it) seen.add(t) } }
                    if (kept.size < e.filters.size) {
                        e.enforcement = if (e.isAllow) ChromeEnforcement.Stricter else if (kept.isEmpty()) ChromeEnforcement.NotEnforceable else ChromeEnforcement.Partial
                        e.reason = ChromeFindingReason.OverEntryLimit
                        e.note = "Chrome keeps at most $maxEntriesPerList entries per list; ${e.filters.size - kept.size} of ${e.filters.size} did not fit."
                        e.filters = kept
                    }
                }
                findings.add(ChromeFinding(e.ruleId, e.origin, e.type, e.pattern, e.action, e.enforcement, e.reason, e.unverified,
                    e.filters.map { it.text() }, e.note))
            }
            val youTubeRestrict = if (policy.youTube == YouTubeMode.Unrestricted) 0 else if (role == Role.Child) 2 else 1
            val policies = ChromePolicySet(
                restricted = true,
                urlBlocklist = blockSeen.toList(),
                urlAllowlist = allowSeen.toList(),
                incognitoModeAvailability = 1,
                dnsOverHttpsMode = "off",
                encryptedClientHelloEnabled = false,
                forceGoogleSafeSearch = true,
                forceYouTubeRestrict = youTubeRestrict,
            )
            return ChromeCompilation(policies, findings)
        }
    }

    companion object {
        /**
         * Chrome's limit on the entries of a URL list. ASSUMPTION: it applies to each of `URLBlocklist` and `URLAllowlist`
         * separately (Chromium's documentation says 1,000 entries per policy); whether it is per list or combined is not
         * verified on a device. Entries beyond it are reported, never silently dropped.
         */
        const val MAX_ENTRIES_PER_LIST = 1000

        private val ESCAPE = Regex("%[0-9a-fA-F]{2}")
    }
}
