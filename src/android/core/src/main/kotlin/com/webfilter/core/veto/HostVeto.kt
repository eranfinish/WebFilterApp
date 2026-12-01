package com.webfilter.core.veto

import com.webfilter.core.decisions.ReasonCode
import com.webfilter.core.model.EffectiveUrlPolicy
import com.webfilter.core.model.FamilyConfig
import com.webfilter.core.model.FilterMode
import com.webfilter.core.model.PatternType
import com.webfilter.core.model.Rule
import com.webfilter.core.model.RuleAction
import com.webfilter.core.model.YouTubeMode
import com.webfilter.core.urls.CompileResult
import com.webfilter.core.urls.DomainPattern
import com.webfilter.core.urls.HostKind
import com.webfilter.core.urls.PatternMatcher
import com.webfilter.core.urls.PrefixPattern
import com.webfilter.core.urls.RuleEvaluator
import com.webfilter.core.urls.UrlNormalizer
import com.webfilter.core.urls.WildcardPattern
import com.webfilter.core.youtube.YouTubeUrlParser
import java.time.Instant

/** What the tunnel does with a connection that carries no readable name (TLS without SNI, HTTP without Host, an IP literal that is not a name). */
enum class NoNamePolicy { Block, Allow }

enum class VetoReason {
    Allowed,

    /** No name: [HostVetoOptions.noName] decided. */
    NoName,

    /** A name that does not parse as a host: treated as no name. */
    InvalidName,

    /** The device's own DNS host: never vetoed. */
    DeviceDnsHost,

    /** A known DoH/DoT provider ([KnownDnsProviders]). */
    KnownDnsProvider,

    /** A host-level rule, a category or a host-level built-in block of the member blocks the host. */
    BlockedHost,

    /** An IP-literal name that no rule allows (the engine's IP-literal gate). */
    IpLiteral,

    /** The member's YouTube mode is off. */
    YouTubeOff,
}

class VetoDecision private constructor(val block: Boolean, val reason: VetoReason) {
    override fun toString() = (if (block) "block/" else "allow/") + reason

    companion object {
        internal val ALLOWED = VetoDecision(false, VetoReason.Allowed)
        internal val DEVICE_DNS = VetoDecision(false, VetoReason.DeviceDnsHost)
        internal val NO_NAME_BLOCK = VetoDecision(true, VetoReason.NoName)
        internal val NO_NAME_ALLOW = VetoDecision(false, VetoReason.NoName)
        internal val INVALID_BLOCK = VetoDecision(true, VetoReason.InvalidName)
        internal val INVALID_ALLOW = VetoDecision(false, VetoReason.InvalidName)
        internal val DNS_PROVIDER = VetoDecision(true, VetoReason.KnownDnsProvider)
        internal val BLOCKED_HOST = VetoDecision(true, VetoReason.BlockedHost)
        internal val IP_LITERAL = VetoDecision(true, VetoReason.IpLiteral)
        internal val YOUTUBE_OFF = VetoDecision(true, VetoReason.YouTubeOff)
    }
}

class HostVetoOptions(
    val noName: NoNamePolicy = NoNamePolicy.Block,
    /** The private-DNS host the device itself uses; exempt from every veto (it is a subdomain of a listed provider). */
    val deviceDnsHost: String = "family.cloudflare-dns.com",
    val dnsProviders: Set<String> = KnownDnsProviders.HOSTS,
)

/**
 * The tunnel's veto on a connection's name (the SNI of port 443, the `Host` header of port 80), compiled once from a
 * member's effective URL policy. Pure and thread-safe; [check] does one hash lookup per label of the name and consults the
 * engine only for a name that a rule could block.
 *
 * What it decides (ANDROID-PLAN section 3, the parent veto of 2026-11-29): a name is vetoed only when the family DNS has
 * already let it pass and our rules still block it at host level, so the layer only ever adds blocks. A name is vetoed when
 *  - it is a known DoH/DoT provider (never the device's own DNS host), or
 *  - the engine blocks `https://name/` and the winning rule is host-level: a domain or wildcard rule, a category, a built-in
 *    domain block, or a prefix rule with the path `/`; never a regex or a path rule, whose scope a name cannot show, or
 *  - it is an IP literal that no rule allows (the engine's IP-literal gate, applied to the name as to a URL), or
 *  - the member's YouTube mode is off (YouTube hosts except Google's sign-in host).
 *
 * What it leaves alone, on purpose:
 *  - **Path rules.** A rule on `host/path` cannot be seen in a name; Chrome's URL policy carries it ([com.webfilter.core.chrome]).
 *  - **A host with a path allow.** An active prefix allow `host/path` (path other than `/`) of the member or the family that
 *    matches the name keeps the name open, or the veto would cut the very page the rule allows. Regex allows are NOT
 *    consulted: a name blocked at host level stays vetoed whatever a regex allows (stricter; Chrome cannot express a regex allow either).
 *  - **The allowlist-mode default** (a name that no rule allows): the family DNS and the member's apps decide (ANDROID-PLAN section 3).
 *  - **Time-up and pause**: not vetoed here; packages are suspended and Chrome blocks everything.
 *  - **YouTube channel-allowlist mode**: not vetoed; the channels screen of the child's own user needs it.
 *
 * An unrestricted member (or the parents' baseline) gets a veto that allows everything, a nameless connection included.
 */
class HostVeto private constructor(
    private val policy: EffectiveUrlPolicy?,
    private val options: HostVetoOptions,
    private val urls: UrlNormalizer,
    private val flags: Map<String, Int>,
    private val prefixAllowHosts: Set<String>,
    private val hostLevelRuleIds: Set<String>,
) {
    private val evaluator = RuleEvaluator(PatternMatcher(urls), urls)
    private val youtube = YouTubeUrlParser(urls)
    private val deviceDns = options.deviceDnsHost.trim().lowercase().trimEnd('.')
    private val noName = if (options.noName == NoNamePolicy.Block) VetoDecision.NO_NAME_BLOCK else VetoDecision.NO_NAME_ALLOW
    private val invalid = if (options.noName == NoNamePolicy.Block) VetoDecision.INVALID_BLOCK else VetoDecision.INVALID_ALLOW

    /** [name]: an SNI, or a `Host` header value (a port and brackets are accepted); null or blank for a connection with no name. */
    fun check(name: String?): VetoDecision {
        val p = policy ?: return VetoDecision.ALLOWED
        if (name == null) return noName
        val parsed = parse(name) ?: return if (name.isBlank()) noName else invalid
        val host = parsed.first
        val kind = parsed.second
        if (host == deviceDns) return VetoDecision.DEVICE_DNS

        if (kind != HostKind.Domain) return decideRule(p, host, kind)

        var hit = 0
        var suffix = host
        while (true) {
            hit = hit or (flags[suffix] ?: 0)
            val dot = suffix.indexOf('.')
            if (dot < 0) break
            suffix = suffix.substring(dot + 1)
        }
        if (hit == 0) return VetoDecision.ALLOWED
        if (hit and DNS != 0) return VetoDecision.DNS_PROVIDER
        if (hit and YT != 0 && !youtube.isSignInHost(host)) return VetoDecision.YOUTUBE_OFF
        if (hit and RULE != 0) return decideRule(p, host, kind)
        return VetoDecision.ALLOWED
    }

    private fun decideRule(p: EffectiveUrlPolicy, host: String, kind: HostKind): VetoDecision {
        if (kind == HostKind.Domain && youtube.isYouTubeHost(host)) return VetoDecision.ALLOWED // the YouTube mode decides, not the rules
        val url = urls.tryNormalize("https://" + (if (kind == HostKind.IPv6) "[$host]" else host) + "/") ?: return invalid
        val result = evaluator.builtinBlock(p, url) ?: evaluator.evaluate(p, url)
        if (result.isAllowed) return VetoDecision.ALLOWED
        return when (result.reason) {
            ReasonCode.BlockedIpLiteral -> VetoDecision.IP_LITERAL
            ReasonCode.BlockedCategory ->
                if (hasPathAllow(host)) VetoDecision.ALLOWED else VetoDecision.BLOCKED_HOST
            ReasonCode.BlockedRule, ReasonCode.BlockedImageSearch ->
                if (result.ruleId in hostLevelRuleIds && !hasPathAllow(host)) VetoDecision.BLOCKED_HOST else VetoDecision.ALLOWED
            else -> VetoDecision.ALLOWED // the allowlist default, and anything else a name cannot show
        }
    }

    private fun hasPathAllow(host: String): Boolean {
        if (prefixAllowHosts.isEmpty()) return false
        var suffix = host
        while (true) {
            if (suffix in prefixAllowHosts) return true
            val dot = suffix.indexOf('.')
            if (dot < 0) return false
            suffix = suffix.substring(dot + 1)
        }
    }

    /** The host (lowercase, no port, no trailing dot) and its kind, or null when [raw] is not a host. */
    private fun parse(raw: String): Pair<String, HostKind>? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        if (s[0] == '[') {
            val close = s.indexOf(']')
            if (close < 0) return null
            val rest = s.substring(close + 1)
            if (rest.isNotEmpty() && !(rest[0] == ':' && rest.length > 1 && rest.substring(1).all { it in '0'..'9' })) return null
            s = s.substring(0, close + 1)
        } else {
            val first = s.indexOf(':')
            if (first >= 0 && first == s.lastIndexOf(':')) {
                val port = s.substring(first + 1)
                if (port.isEmpty() || !port.all { it in '0'..'9' }) return null
                s = s.substring(0, first)
            }
        }
        if (s.endsWith('.') && s.length > 1) s = s.dropLast(1)
        if (isPlainDomain(s)) return s to HostKind.Domain
        return urls.tryNormalizeHost(s)
    }

    /** Lowercase letters, digits, '-', '_' and '.', ending in a letter: needs no further normalization and cannot be an IP address. */
    private fun isPlainDomain(s: String): Boolean {
        if (s.isEmpty() || s[s.length - 1] !in 'a'..'z') return false
        for (c in s) if (c !in 'a'..'z' && c !in '0'..'9' && c != '.' && c != '-' && c != '_') return false
        return !s.startsWith('.') && !s.contains("..")
    }

    companion object {
        private const val DNS = 1
        private const val RULE = 2
        private const val YT = 4

        fun compile(config: FamilyConfig, memberId: String, now: Instant, options: HostVetoOptions = HostVetoOptions(), urls: UrlNormalizer = UrlNormalizer()): HostVeto =
            compile(EffectiveUrlPolicy.forMember(config, memberId, now), options, urls)

        fun compile(policy: EffectiveUrlPolicy, options: HostVetoOptions = HostVetoOptions(), urls: UrlNormalizer = UrlNormalizer()): HostVeto {
            if (policy.mode == FilterMode.Unrestricted || policy.baseline)
                return HostVeto(null, options, urls, emptyMap(), emptySet(), emptySet())
            val matcher = PatternMatcher(urls)
            val flags = HashMap<String, Int>()
            fun flag(host: String, bit: Int) { flags[host] = (flags[host] ?: 0) or bit }

            for (h in options.dnsProviders) urls.tryNormalizeHost(h)?.let { if (it.second == HostKind.Domain) flag(it.first, DNS) }
            if (policy.youTube == YouTubeMode.Off) for (h in listOf("youtube.com", "youtube-nocookie.com", "youtu.be")) flag(h, YT)

            val hostLevelIds = HashSet<String>()
            val prefixAllows = HashSet<String>()

            /** Notes the rule's host as a veto candidate when it is a host-level block; returns whether it is host-level. */
            fun note(rule: Rule, builtin: Boolean) {
                val compiled = (matcher.tryCompile(rule.pattern, rule.type) as? CompileResult.Ok)?.pattern ?: return
                val host = when (compiled) {
                    is DomainPattern -> compiled.host to compiled.hostKind
                    is WildcardPattern -> compiled.host to HostKind.Domain
                    is PrefixPattern -> if (compiled.path == "/") compiled.host to compiled.hostKind else null
                    else -> null
                }
                if (rule.action == RuleAction.Block || builtin) {
                    if (host != null) {
                        hostLevelIds.add(rule.id)
                        if (host.second == HostKind.Domain) flag(host.first, RULE)
                    }
                } else if (compiled is PrefixPattern && compiled.path != "/") prefixAllows.add(compiled.host)
            }
            for (b in policy.builtinBlocks) note(b.rule, builtin = true)
            for (r in policy.memberRules) note(r, builtin = false)
            for (r in policy.globalRules) note(r, builtin = false)
            for (c in policy.categoryDomains) {
                if (c.action != RuleAction.Block) continue
                urls.tryNormalizeHost(c.domain)?.let { if (it.second == HostKind.Domain) flag(it.first, RULE) }
            }
            return HostVeto(policy, options, urls, flags, prefixAllows, hostLevelIds)
        }
    }
}
