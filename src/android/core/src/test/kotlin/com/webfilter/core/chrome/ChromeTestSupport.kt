package com.webfilter.core.chrome

import com.webfilter.core.engine.Decider
import com.webfilter.core.engine.PolicyView
import com.webfilter.core.model.FamilyConfig
import com.webfilter.core.model.FamilyMember
import com.webfilter.core.model.FilterMode
import com.webfilter.core.model.MemberCategory
import com.webfilter.core.model.PatternType
import com.webfilter.core.model.Role
import com.webfilter.core.model.Rule
import com.webfilter.core.model.RuleAction
import com.webfilter.core.model.Schedule
import com.webfilter.core.model.YouTubeMode
import com.webfilter.core.testing.Icu4jIdnMapper
import com.webfilter.core.time.UsageLedger
import com.webfilter.core.urls.UrlNormalizer
import java.time.Instant
import java.time.ZoneId

val NOW: Instant = Instant.parse("2026-11-30T10:00:00Z")

fun rule(id: String, type: PatternType, pattern: String, action: RuleAction, member: String? = "kid", always: Boolean = false) =
    Rule(id, member, pattern, type, action, alwaysAllowed = always)

fun block(id: String, type: PatternType, pattern: String, member: String? = "kid") = rule(id, type, pattern, RuleAction.Block, member)
fun allow(id: String, type: PatternType, pattern: String, member: String? = "kid", always: Boolean = false) = rule(id, type, pattern, RuleAction.Allow, member, always)

/** One restricted child "kid" with a family around it, the engine's [Decider] as the oracle and the compiler under test. */
class Fixture(
    mode: FilterMode = FilterMode.Blocklist,
    youTube: YouTubeMode = YouTubeMode.Unrestricted,
    role: Role = Role.Teen,
    rules: List<Rule> = emptyList(),
    categories: Map<String, List<String>> = emptyMap(),
    categoryActions: Map<String, RuleAction> = emptyMap(),
    imageSearch: Boolean = false,
    /** True: the member's schedule window is over at [NOW], so the engine is in the time-up state. */
    val timeUp: Boolean = false,
) {
    val urls = UrlNormalizer(Icu4jIdnMapper())
    val decider = Decider(urls)
    val config = FamilyConfig(ZoneId.of("UTC")).also { c ->
        c.members.add(FamilyMember("kid", "Kid", role, 12, mode, youTube, blockImageSearch = imageSearch))
        c.rules.addAll(rules)
        c.categories.putAll(categories)
        categoryActions.forEach { (name, action) -> c.memberCategories.add(MemberCategory("kid", name, action)) }
        if (timeUp) c.schedules.add(Schedule("kid", (0..6).toSet(), 0, 1))
    }
    val view = PolicyView(config, emptyMap(), UsageLedger(), emptyMap())
    val compiler = ChromePolicyCompiler(urls)
    val compilation: ChromeCompilation by lazy { compiler.compile(config, "kid", NOW, timeUp) }
    private val model: ChromeUrlFilterModel by lazy {
        val p = compilation.policies
        ChromeUrlFilterModel(p.urlBlocklist.map { ChromeUrlFilter.parse(it) ?: error("unparsable '$it'") }, p.urlAllowlist.map { ChromeUrlFilter.parse(it) ?: error("unparsable '$it'") })
    }

    fun engineBlocks(url: String) = !decider.url(view, "kid", url, NOW).isAllowed
    fun chromeBlocks(url: String) = model.evaluate(urls.tryNormalize(url) ?: error("bad url $url")).blocked
    fun chromeBlocks(url: String, pathPrefix: Boolean, pathCaseSensitive: Boolean): Boolean {
        val p = compilation.policies
        val m = ChromeUrlFilterModel(p.urlBlocklist.map { ChromeUrlFilter.parse(it)!! }, p.urlAllowlist.map { ChromeUrlFilter.parse(it)!! }, pathPrefix, pathCaseSensitive)
        return m.evaluate(urls.tryNormalize(url)!!).blocked
    }

    /** What the engine and Chrome decide for each URL: "same", "stricter" (Chrome blocks, the engine allows) or "LOOSER" (the engine blocks, Chrome does not). */
    fun compare(url: String): String {
        val e = engineBlocks(url)
        val c = chromeBlocks(url)
        return if (e == c) "same" else if (c) "stricter" else "LOOSER"
    }

    fun finding(ruleId: String) = compilation.findings.first { it.ruleId == ruleId }
}

/** Whether the filters written for [this] finding, on their own, block [url] in Chrome. */
fun ChromeFinding.reaches(url: com.webfilter.core.urls.NormalizedUrl): Boolean =
    filters.isNotEmpty() && ChromeUrlFilterModel(filters.map { ChromeUrlFilter.parse(it)!! }, emptyList()).evaluate(url).blocked

/**
 * The engine blocks [url] and Chrome does not: acceptable only when the rule that blocks it is reported as not enforceable, or as
 * partial AND its own filters do not reach the URL AND no allow decides it in Chrome (the gap the report names). A partial rule
 * whose filters reach the URL but lose to an allow, or a URL an allow opens past it, is a leak, not a reported gap.
 */
fun explainedLooser(engine: com.webfilter.core.decisions.DecisionResult, c: ChromeCompilation, url: com.webfilter.core.urls.NormalizedUrl?): Boolean {
    // The accepted widening of a page approval: Chrome also opens the sibling paths of the approved page on that host.
    // The same test the compiler applies: every allow that decides the URL in Chrome is a page approval's filter, and the URL is
    // one of its sibling paths. A looser result decided by any other allow is a leak.
    if (url != null) {
        val wider = c.findings.filter { it.enforcement == ChromeEnforcement.Wider }.flatMap { it.filters }.mapNotNull { ChromeUrlFilter.parse(it) }.toSet()
        if (wider.isNotEmpty()) {
            val p = c.policies
            val verdict = ChromeUrlFilterModel(p.urlBlocklist.map { ChromeUrlFilter.parse(it)!! }, p.urlAllowlist.map { ChromeUrlFilter.parse(it)!! }).evaluate(url)
            if (!verdict.blocked && verdict.decidingAllows.isNotEmpty() &&
                verdict.decidingAllows.all { it in wider && ChromeUrlFilter.isSiblingPath(it, url.path) }) return true
        }
    }
    if (engine.reason == com.webfilter.core.decisions.ReasonCode.BlockedIpLiteral)
        return c.findings.any { it.reason == ChromeFindingReason.IpLiteralGateNotExpressible && it.enforcement == ChromeEnforcement.NotEnforceable }
    val id = engine.ruleId ?: return false
    // A partial rule names a gap where nothing in Chrome blocks the URL. If an allow decides it instead, the allow opened it: a leak.
    val openedByAnAllow = url != null && c.policies.let { p ->
        ChromeUrlFilterModel(p.urlBlocklist.map { ChromeUrlFilter.parse(it)!! }, p.urlAllowlist.map { ChromeUrlFilter.parse(it)!! }).evaluate(url).decidingAllows.isNotEmpty()
    }
    return c.findings.any { f ->
        f.ruleId == id && (f.enforcement == ChromeEnforcement.NotEnforceable ||
            (f.enforcement == ChromeEnforcement.Partial && url != null && !f.reaches(url) && !openedByAnAllow))
    }
}
