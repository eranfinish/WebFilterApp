package com.webfilter.agent.chrome

import com.webfilter.agent.child.ChildPolicyEngine
import com.webfilter.core.model.BaselineProtection
import com.webfilter.core.model.FilterMode
import com.webfilter.core.model.PatternType
import com.webfilter.core.model.RuleAction
import com.webfilter.core.urls.HostKind
import com.webfilter.core.urls.UrlNormalizer
import java.time.Instant

/**
 * Chrome's managed configuration for one child, as policy name to value (Boolean, Int, String, or a list of Strings).
 *
 * SWAP POINT: `com.webfilter.core.chrome.ChromePolicyCompiler` (written in :core in parallel) replaces
 * [PlaceholderChromePolicySource]. Implement this interface over it (or change [ChromePolicySources.default]) and delete the
 * placeholder; nothing else in :agent depends on how the map is made.
 */
fun interface ChromePolicySource {
    fun compile(engine: ChildPolicyEngine, now: Instant): Map<String, Any>
}

object ChromePolicies {
    const val DNS_OVER_HTTPS_MODE = "DnsOverHttpsMode"
    const val ECH_ENABLED = "EncryptedClientHelloEnabled"
    const val INCOGNITO_AVAILABILITY = "IncognitoModeAvailability"
    const val URL_BLOCKLIST = "URLBlocklist"
    const val URL_ALLOWLIST = "URLAllowlist"

    /** Always set, for every child, whatever the rules say (the ECH and DoH holes of the hybrid model, no private tabs). */
    val FIXED: Map<String, Any> = mapOf(
        DNS_OVER_HTTPS_MODE to "off",
        ECH_ENABLED to false,
        INCOGNITO_AVAILABILITY to 1,
    )

    /** Chrome reads at most this many entries of each list (policy documentation of URLBlocklist/URLAllowlist). */
    const val MAX_LIST_ENTRIES = 1000

    /**
     * Turns a map into what `setApplicationRestrictions` accepts: lists become `Array<String>` (A0-3: a `String[]` works), and
     * anything that is not a Boolean, Int, String or a collection of Strings is refused rather than silently dropped.
     */
    fun normalize(policies: Map<String, Any>): Map<String, Any> = policies.mapValues { (name, v) ->
        when (v) {
            is Boolean, is Int, is String -> v
            is Array<*> -> v.map { it as? String ?: throw IllegalArgumentException("$name: list entries must be strings") }.toTypedArray()
            is Collection<*> -> v.map { it as? String ?: throw IllegalArgumentException("$name: list entries must be strings") }.toTypedArray()
            else -> throw IllegalArgumentException("$name: unsupported policy value ${v::class.simpleName}")
        }
    }
}

/** Chrome's policy while nothing is known about the child: everything blocked, the fixed policies on (rule 4). */
object FailClosedChromePolicy {
    fun map(): Map<String, Any> = ChromePolicies.FIXED + (ChromePolicies.URL_BLOCKLIST to listOf("*"))
}

/**
 * PLACEHOLDER until `ChromePolicyCompiler` lands. It maps only what a URL filter can express by host:
 *  - unlinked account: block `*`, allow the always-allowed global domain rules (mirrors `Decider.unlinkedUrl`);
 *  - restricted member, blocklist mode: block the domain rules and the blocked categories' domains, allow the allow rules
 *    (that is how an approved request reaches Chrome: `HubCore.Approve` adds a `Domain` allow rule with the request's target key
 *    for a whole site, or a `Prefix` allow rule "host/path" for one page, expiring when the parent chose a duration);
 *  - restricted member, allowlist mode: block `*`, allow the domain allow rules and the allowed categories' domains;
 *  - unrestricted member: block the adult category when the family baseline says so;
 *  - paused (parent or local): no URL lists.
 * Known gaps, all for the real compiler: wildcard and regex rules, and prefix rules with a query (a blocked one is NOT blocked
 * here; an allowed one is not opened here); a prefix rule is Chrome's plain path prefix, which also matches "/pathfoo" where the
 * engine stops at a segment boundary; homework mode; time windows and daily limits; built-in blocks (image search, AI mode); YouTube modes;
 * SafeSearch/Restricted; the 1000-entry ceiling (entries beyond it are dropped, which fails open for a blocklist). The
 * [TunnelVeto][com.webfilter.agent.child.TunnelVeto] covers domain-level blocks in the tunnel meanwhile.
 */
class PlaceholderChromePolicySource(private val urls: UrlNormalizer = UrlNormalizer()) : ChromePolicySource {
    class Result(val policies: Map<String, Any>, val notes: List<String>)

    override fun compile(engine: ChildPolicyEngine, now: Instant): Map<String, Any> = compileWithNotes(engine, now).policies

    fun compileWithNotes(engine: ChildPolicyEngine, now: Instant): Result {
        val config = engine.snapshot.config
        val memberId = engine.memberId
        val notes = mutableListOf<String>()
        val block = linkedSetOf<String>()
        val allow = linkedSetOf<String>()

        fun host(pattern: String, ruleId: String): String? {
            val (h, kind) = urls.tryNormalizeHost(pattern.trim()) ?: run { notes += "rule $ruleId: '$pattern' is not a host"; return null }
            return if (kind == HostKind.Domain || kind == HostKind.IPv4) h else null.also { notes += "rule $ruleId: IPv6 host skipped" }
        }

        /** A prefix rule "host/path" (what a page-scope approval creates) as a Chrome filter: host and path prefix, nothing else. */
        fun prefix(pattern: String, ruleId: String): String? {
            val text = pattern.trim()
            val slash = text.indexOf('/')
            val hostPart = if (slash < 0) text else text.substring(0, slash)
            val path = if (slash < 0) "" else text.substring(slash)
            if (path.any { it == '?' || it == '#' || it == '*' || it == ' ' }) { notes += "rule $ruleId: prefix with query or wildcard not mapped"; return null }
            val h = host(hostPart, ruleId) ?: return null
            return h + path
        }

        fun categoryDomains(category: String, action: RuleAction) {
            val target = if (action == RuleAction.Block) block else allow
            config.categories[category]?.forEach { d -> host(d, "category:$category")?.let { target += it } }
        }

        val paused = memberId != null && engine.snapshot.runtime[memberId]?.isPaused(now) == true
        if (memberId == null) {
            // Unlinked non-admin account: only the always-allowed global rules open (Decider.unlinkedUrl).
            block += "*"
            config.rules.filter { it.memberId == null && it.alwaysAllowed && it.isActiveAt(now) && it.action == RuleAction.Allow }.forEach { r ->
                if (r.type == PatternType.Domain) host(r.pattern, r.id)?.let { allow += it } else notes += "rule ${r.id}: ${r.type} not mapped"
            }
        } else if (!paused) {
            val member = config.member(memberId)
            if (!member.isRestricted) {
                if (config.baseline.blockAdult) categoryDomains(BaselineProtection.ADULT_CATEGORY, RuleAction.Block)
            } else {
                val rules = config.rules.filter { (it.memberId == null || it.memberId == memberId) && it.isActiveAt(now) }
                for (r in rules) {
                    val h = when (r.type) {
                        PatternType.Domain -> host(r.pattern, r.id)
                        PatternType.Prefix -> prefix(r.pattern, r.id)
                        else -> { notes += "rule ${r.id}: ${r.type} not mapped"; null }
                    } ?: continue
                    if (r.action == RuleAction.Block) block += h else allow += h
                }
                for (mc in config.memberCategories.filter { it.memberId == memberId }) categoryDomains(mc.category, mc.action)
                if (member.filterMode == FilterMode.Allowlist) {
                    block.clear()
                    block += "*"
                }
            }
        }

        val policies = LinkedHashMap<String, Any>(ChromePolicies.FIXED)
        if (block.isNotEmpty()) policies[ChromePolicies.URL_BLOCKLIST] = capped(block, ChromePolicies.URL_BLOCKLIST, notes)
        if (allow.isNotEmpty() && block.isNotEmpty()) policies[ChromePolicies.URL_ALLOWLIST] = capped(allow, ChromePolicies.URL_ALLOWLIST, notes)
        return Result(policies, notes)
    }

    private fun capped(entries: Set<String>, name: String, notes: MutableList<String>): List<String> {
        if (entries.size > ChromePolicies.MAX_LIST_ENTRIES) notes += "$name: ${entries.size} entries, only ${ChromePolicies.MAX_LIST_ENTRIES} kept"
        // "*" first: it must survive the cut.
        return entries.sortedBy { it != "*" }.take(ChromePolicies.MAX_LIST_ENTRIES)
    }
}

object ChromePolicySources {
    /** The source the app uses. The one place to point at `ChromePolicyCompiler` (see [ChromePolicySource]). */
    fun default(urls: UrlNormalizer): ChromePolicySource = PlaceholderChromePolicySource(urls)
}
