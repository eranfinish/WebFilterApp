package com.webfilter.core.chrome

import com.webfilter.core.model.PatternType
import com.webfilter.core.model.RuleAction

/** How Chrome's enforcement of one rule compares with the engine's decision for the URLs the rule is about. */
enum class ChromeEnforcement {
    /** Chrome decides the same as the engine for every URL the rule decides (up to what [ChromeFinding.dependsOnUnverifiedChrome] says). */
    Exact,

    /** Chrome blocks more than the engine: a block that also catches URLs the engine allows, or an allow that opens less. Safe. */
    Stricter,

    /** Some of the URLs the rule blocks are blocked in Chrome and some are not (a block that reaches only part of its URLs). */
    Partial,

    /** Chrome cannot express the rule at all: a block rule that Chrome does not enforce. The tunnel's host veto may still catch it. */
    NotEnforceable,

    /**
     * Chrome opens more than the engine, by the parents' decision (2026-12-01): an approved page `host/path` is written as the
     * plain prefix Chrome understands, so it also opens the same host's paths that continue `path` without a `/`
     * (`/explore` also opens `/explorex`). Only that; any other URL it would open beyond the engine is still narrowed or dropped.
     */
    Wider,
}

enum class ChromeFindingReason {
    /** The rule became the filter that means the same thing. */
    Translated,

    /** The pattern does not compile in the engine either, so it never matches anything. */
    InvalidPatternNeverMatches,

    /** `*.example.com` blocks the subdomains only; Chrome's `example.com` also blocks `example.com` itself. */
    WildcardBlockWidenedToBaseHost,

    /** A path block `host/path`: the engine stops at a segment boundary, Chrome's filter is a plain prefix (checked in real Chrome, 2026-12-01; the path's case is not). */
    PathBlockIsAPrefixInChrome,

    /**
     * A path block whose path has letters: Chrome compares paths case-sensitively (checked in real Chrome, 2026-12-01), the engine
     * does not. The path is written as the parents wrote it and in lowercase; other mixes of case are not blocked in Chrome.
     */
    PathCaseSensitiveInChrome,

    /**
     * A path allow `host/path` is written as is. Chrome's path filter is a plain text prefix (checked in real Chrome on
     * 2026-12-01: an allow `tiktok.com/explore` opened `/explore`, `/explore/x` and `/explorex`, not `/exploration`), so it
     * also opens the sibling paths that continue `path` without a `/`. Writing `host/path/` instead would keep the page
     * the parents approved closed, which is what a page approval is for.
     */
    PathAllowAlsoOpensSiblings,

    RegexBlockNotExpressible,
    RegexAllowNotExpressible,

    /** Blocklist mode blocks IP-literal URLs that no rule allows; Chrome has no "any IP address" filter. */
    IpLiteralGateNotExpressible,

    /** A built-in block written for a fixed list of Google or Yandex country domains; the engine's pattern covers every country code. */
    BuiltinOnlyListedCountryDomains,

    /** An allow whose filter would let Chrome open a URL the engine blocks: written narrower (the exact host) or left out. */
    AllowNarrowedOrDropped,

    /** An allow that was left out or narrowed, but the engine blocks everything it would have opened anyway. */
    AllowChangedWithoutLoss,

    /** The entry did not fit in Chrome's list. */
    OverEntryLimit,

    YouTubeOffBlocked,
    YouTubeChannelAllowlistBlocksHosts,
    YouTubeHostsAllowedInAllowlistMode,

    /** The engine decides YouTube hosts by the YouTube mode alone; a URL rule on them has no effect. */
    UrlRuleOnYouTubeHostIgnoredByEngine,

    AllowlistModeBlocksEverything,
    TimeUpBlocksEverything,
}

enum class RuleOrigin { Member, Global, Category, Builtin, YouTubeMode, Mode }

/** What happened to one rule (or one fixed part of the policy) when it was written for Chrome. */
data class ChromeFinding(
    val ruleId: String?,
    val origin: RuleOrigin,
    val patternType: PatternType?,
    val pattern: String,
    val action: RuleAction?,
    val enforcement: ChromeEnforcement,
    val reason: ChromeFindingReason,
    /** True when the classification rests on an assumption about Chrome that no spike has checked (path matching, case). */
    val dependsOnUnverifiedChrome: Boolean,
    /** The filters written for the rule, in Chrome's text form. */
    val filters: List<String>,
    val note: String = "",
)

/**
 * The Chrome managed policies for one child, as `setApplicationRestrictions` values: lists are `List<String>` (the Android
 * layer writes them as `String[]`, the form A0.3 proved), booleans are `Boolean`, the rest `Int` or `String`.
 * `BrowserSignin` is deliberately absent (an open decision, see the report).
 */
data class ChromePolicySet(
    /** False for an unrestricted member: nothing is set. */
    val restricted: Boolean,
    val urlBlocklist: List<String> = emptyList(),
    val urlAllowlist: List<String> = emptyList(),
    val incognitoModeAvailability: Int? = null,
    val dnsOverHttpsMode: String? = null,
    val encryptedClientHelloEnabled: Boolean? = null,
    val forceGoogleSafeSearch: Boolean? = null,
    val forceYouTubeRestrict: Int? = null,
) {
    fun toRestrictions(): Map<String, Any> {
        val m = LinkedHashMap<String, Any>()
        if (!restricted) return m
        m["URLBlocklist"] = urlBlocklist
        m["URLAllowlist"] = urlAllowlist
        incognitoModeAvailability?.let { m["IncognitoModeAvailability"] = it }
        dnsOverHttpsMode?.let { m["DnsOverHttpsMode"] = it }
        encryptedClientHelloEnabled?.let { m["EncryptedClientHelloEnabled"] = it }
        forceGoogleSafeSearch?.let { m["ForceGoogleSafeSearch"] = it }
        forceYouTubeRestrict?.let { m["ForceYouTubeRestrict"] = it }
        return m
    }

    companion object { val None = ChromePolicySet(restricted = false) }
}

class ChromeCompilation(val policies: ChromePolicySet, val findings: List<ChromeFinding>) {
    /** The block rules Chrome does not (fully) enforce: nothing here is ever left out of the report. */
    val unenforcedBlocks: List<ChromeFinding>
        get() = findings.filter { it.action != RuleAction.Allow && (it.enforcement == ChromeEnforcement.NotEnforceable || it.enforcement == ChromeEnforcement.Partial) }

    fun findingFor(ruleId: String): ChromeFinding? = findings.firstOrNull { it.ruleId == ruleId }
}
