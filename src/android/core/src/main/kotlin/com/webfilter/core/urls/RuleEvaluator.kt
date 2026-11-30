package com.webfilter.core.urls

import com.webfilter.core.decisions.DecisionResult
import com.webfilter.core.decisions.ReasonCode
import com.webfilter.core.model.EffectiveUrlPolicy
import com.webfilter.core.model.FamilyConfig
import com.webfilter.core.model.FilterMode
import com.webfilter.core.model.PatternType
import com.webfilter.core.model.Rule
import com.webfilter.core.model.RuleAction

/**
 * Steps 5-8 of the decision order (MVP-PLAN section 6) for a restricted member, on an already-normalized web URL. Time,
 * pause, homework and YouTube are decided by the engine before this is called. A policy is compiled once into a
 * host-suffix index kept on the policy instance; invalid patterns never match.
 */
class RuleEvaluator(private val matcher: PatternMatcher, private val urls: UrlNormalizer) {

    /**
     * 1. Built-in blocks. 2. IP literal blocked unless an allow rule matches that IP. 3. Member rules: most specific wins
     * (tie blocks). 4. Global rules and category domains together. 5. Default by mode. See the C# `RuleEvaluator`.
     */
    fun evaluate(policy: EffectiveUrlPolicy, url: NormalizedUrl): DecisionResult {
        if (policy.mode == FilterMode.Unrestricted) return DecisionResult.allow(ReasonCode.AllowedUnrestricted)

        val index = indexOf(policy)
        index.builtin.findBest(url).best?.let { return DecisionResult.block(it.builtinReason, it.rule!!.id) }
        val member = index.member.findBest(url)
        var global: MatchResult? = null

        // The parents' baseline filters nothing but its category: IP addresses (a router's page) stay open.
        if (url.isIpLiteral && !member.anyAllow && !policy.baseline) {
            global = index.global.findBest(url)
            if (!global.anyAllow) return DecisionResult.block(ReasonCode.BlockedIpLiteral)
        }

        member.best?.let { return toResult(it, policy) }
        global = global ?: index.global.findBest(url)
        global.best?.let { return toResult(it, policy) }

        return if (policy.mode == FilterMode.Allowlist) DecisionResult.block(ReasonCode.BlockedNotInAllowlist)
        else DecisionResult.allow(ReasonCode.AllowedDefault)
    }

    /** The block of a built-in rule that matches the URL, or null. Checked before homework and time. */
    fun builtinBlock(policy: EffectiveUrlPolicy, url: NormalizedUrl): DecisionResult? {
        if (policy.builtinBlocks.isEmpty()) return null
        val entry = indexOf(policy).builtin.findBest(url).best ?: return null
        return DecisionResult.block(entry.builtinReason, entry.rule!!.id)
    }

    /** The id of the most specific always-allowed allow rule (member or global) matching the URL, or null. */
    fun matchingAlwaysAllowed(policy: EffectiveUrlPolicy, url: NormalizedUrl): Rule? =
        indexOf(policy).alwaysAllowed.findBest(url).best?.rule

    fun matchesAlwaysAllowed(policy: EffectiveUrlPolicy, url: NormalizedUrl): Boolean = matchingAlwaysAllowed(policy, url) != null

    /** True if the URL's host is in the category's domains (used by homework mode and the parents' baseline). */
    fun isInCategory(config: FamilyConfig, category: String, url: NormalizedUrl): Boolean {
        val domains = config.categories[category] ?: return false
        val key = "category:" + category.lowercase()
        val cached = config.derived[key] as? CategorySet
        val set = if (cached != null && cached.source === domains && cached.sourceCount == domains.size) cached
        else CategorySet(domains).also { config.derived[key] = it }
        return set.contains(url)
    }

    private fun indexOf(policy: EffectiveUrlPolicy): PolicyIndex {
        (policy.compiled as? PolicyIndex)?.let { return it }
        return synchronized(policy) { (policy.compiled as? PolicyIndex) ?: PolicyIndex(policy).also { policy.compiled = it } }
    }

    private fun compileRule(rule: Rule): CompiledPattern? = (matcher.tryCompile(rule.pattern, rule.type) as? CompileResult.Ok)?.pattern

    private fun toResult(winner: Entry, policy: EffectiveUrlPolicy): DecisionResult {
        if (winner.rule == null) {
            return if (winner.isAllow) DecisionResult.allow(ReasonCode.AllowedCategory)
            else DecisionResult.block(if (policy.baseline) ReasonCode.BlockedBaselineAdult else ReasonCode.BlockedCategory)
        }
        if (!winner.isAllow) return DecisionResult.block(ReasonCode.BlockedRule, winner.rule.id)
        return DecisionResult.allow(if (winner.isAlwaysAllowed) ReasonCode.AllowedAlways else ReasonCode.AllowedRule, winner.rule.id)
    }

    /** A rule or category domain with its compiled pattern. [rule] is null for category domains. */
    private class Entry(val pattern: CompiledPattern, val rule: Rule?, val isAllow: Boolean, val order: Int, val builtinReason: ReasonCode = ReasonCode.None) {
        val isAlwaysAllowed = isAllow && rule?.alwaysAllowed == true

        /** Tie: block first; then rule over category; then always-allowed; then policy order. */
        fun beatsOnTie(other: Entry): Boolean = when {
            isAllow != other.isAllow -> !isAllow
            (rule == null) != (other.rule == null) -> rule != null
            isAlwaysAllowed != other.isAlwaysAllowed -> isAlwaysAllowed
            else -> order < other.order
        }
    }

    private class MatchResult(val best: Entry?, val anyAllow: Boolean)

    private inner class PolicyIndex(policy: EffectiveUrlPolicy) {
        val member = RuleSet()
        val global = RuleSet()
        val alwaysAllowed = RuleSet()
        val builtin = RuleSet()

        init {
            var order = 0
            for (b in policy.builtinBlocks) compileRule(b.rule)?.let { builtin.add(Entry(it, b.rule, false, order++, b.reason)) }
            for (r in policy.memberRules) addRule(member, r, order++)
            for (r in policy.globalRules) addRule(global, r, order++)
            for (c in policy.categoryDomains) {
                val ok = matcher.tryCompile(c.domain, PatternType.Domain) as? CompileResult.Ok
                if (ok != null) global.add(Entry(ok.pattern, null, c.action == RuleAction.Allow, order++))
            }
        }

        private fun addRule(set: RuleSet, rule: Rule, order: Int) {
            val compiled = compileRule(rule) ?: return
            val entry = Entry(compiled, rule, rule.action == RuleAction.Allow, order)
            set.add(entry)
            if (entry.isAlwaysAllowed) alwaysAllowed.add(entry)
        }
    }

    /** Rules indexed by pattern host; a URL host is looked up once per suffix, so cost follows the label count. */
    private class RuleSet {
        private val byHost = HashMap<String, MutableList<Entry>>()
        private val regexes = ArrayList<Entry>()

        fun add(entry: Entry) {
            when (val p = entry.pattern) {
                is HostPattern -> byHost.getOrPut(p.host) { ArrayList() }.add(entry)
                is RegexPattern -> regexes.add(entry)
            }
        }

        fun findBest(url: NormalizedUrl): MatchResult {
            var best: Entry? = null
            var bestSpecificity = Specificity(0, 0, 0)
            var anyAllow = false

            fun consider(entry: Entry, specificity: Specificity) {
                if (entry.isAllow && entry.rule != null) anyAllow = true
                val b = best
                val comparison = if (b == null) 1 else specificity.compareTo(bestSpecificity)
                if (comparison > 0 || (comparison == 0 && entry.beatsOnTie(b!!))) {
                    best = entry
                    bestSpecificity = specificity
                }
            }

            if (byHost.isNotEmpty()) {
                var suffix = url.host
                while (true) {
                    byHost[suffix]?.forEach { e -> e.pattern.matches(url)?.let { consider(e, it) } }
                    // IP literals only match patterns for the same address.
                    val dot = if (url.hostKind == HostKind.Domain) suffix.indexOf('.') else -1
                    if (dot < 0) break
                    suffix = suffix.substring(dot + 1)
                }
            }
            if (regexes.isNotEmpty()) {
                val href = url.href
                for (e in regexes) if ((e.pattern as RegexPattern).isMatch(href)) consider(e, Specificity(Specificity.REGEX_TIER, 0, 0))
            }
            return MatchResult(best, anyAllow)
        }
    }

    /** A category's domains, normalized once, for suffix lookups. */
    private inner class CategorySet(val source: List<String>) {
        val sourceCount = source.size
        private val hosts = HashSet<String>().also { set -> for (d in source) urls.tryNormalizeHost(d)?.let { set.add(it.first) } }

        fun contains(url: NormalizedUrl): Boolean {
            if (url.isIpLiteral) return hosts.contains(url.host)
            var suffix = url.host
            while (true) {
                if (hosts.contains(suffix)) return true
                val dot = suffix.indexOf('.')
                if (dot < 0) return false
                suffix = suffix.substring(dot + 1)
            }
        }
    }
}
