package com.webfilter.agent.chrome

import com.webfilter.agent.child.ChildPolicyEngine
import com.webfilter.core.chrome.ChromeCompilation
import com.webfilter.core.chrome.ChromeEnforcement
import com.webfilter.core.chrome.ChromeFindingReason
import com.webfilter.core.chrome.ChromePolicyCompiler
import com.webfilter.core.chrome.ChromePolicySet
import com.webfilter.core.model.CategoryDomain
import com.webfilter.core.model.EffectiveUrlPolicy
import com.webfilter.core.model.FamilyConfig
import com.webfilter.core.model.FilterMode
import com.webfilter.core.model.Role
import com.webfilter.core.model.RuleAction
import com.webfilter.core.model.YouTubeMode
import com.webfilter.core.time.TimeState
import com.webfilter.core.urls.UrlNormalizer
import java.time.Instant

/** A block rule Chrome does not (fully) enforce. [id] is a rule id, or origin and reason for a fixed part; never a URL or pattern. */
data class UnenforcedBlock(val id: String, val enforcement: ChromeEnforcement)

/** What the child sets for Chrome, and which blocks Chrome cannot carry (the tunnel's veto may still catch some). */
class ChromeOutput(val policies: Map<String, Any>, val unenforced: List<UnenforcedBlock> = emptyList())

/** Chrome's managed configuration for one child: policy name to value (Boolean, Int, String, or a list of Strings). */
fun interface ChromePolicySource {
    fun compile(engine: ChildPolicyEngine, now: Instant): ChromeOutput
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
 * `ChromePolicyCompiler` applied to the child's state, in the order of `Decider.url`:
 *  - unlinked account: the unlinked policy (allowlist mode, YouTube off, only the always-allowed global rules);
 *  - unrestricted member: only the baseline adult block when the family baseline says so (the compiler writes nothing for them);
 *  - paused: the fixed policies only (compiled as unrestricted, as the Windows extension does);
 *  - homework: an allowlist policy of the always-allowed rules and the educational category (the compiler has no homework mode);
 *  - time-up (daily limit spent or outside the schedule window): the compiler's time-up policy;
 *  - otherwise the member's policy.
 * [ChromePolicies.FIXED] is laid over every result last, so DoH off, ECH off and no private tabs can never be dropped.
 * Gaps: the engine's IP-literal gate and regex blocks are not expressible in Chrome (reported in [ChromeOutput.unenforced]);
 * a paused member also loses SafeSearch (as on Windows); no local (device) pause is known to the child.
 */
class CompilerChromePolicySource(urls: UrlNormalizer, private val compiler: ChromePolicyCompiler = ChromePolicyCompiler(urls)) : ChromePolicySource {
    override fun compile(engine: ChildPolicyEngine, now: Instant): ChromeOutput {
        val config = engine.snapshot.config
        val memberId = engine.memberId
        val runtime = memberId?.let { engine.snapshot.runtime[it] }
        val compilation: ChromeCompilation? = when {
            memberId == null -> compiler.compile(engine.unlinkedPolicy(now), Role.Child)
            !config.member(memberId).isRestricted -> baseline(config, memberId, now)
            runtime?.isPaused(now) == true -> null
            runtime?.isInHomework(now) == true -> compiler.compile(homeworkPolicy(config, memberId, now), config.member(memberId).role)
            engine.timeState(now).let { it == TimeState.Expired || it == TimeState.OutsideWindow } -> compiler.compile(config, memberId, now, timeUp = true)
            else -> compiler.compile(config, memberId, now)
        }
        if (compilation == null) return ChromeOutput(LinkedHashMap(ChromePolicies.FIXED))
        val policies = LinkedHashMap<String, Any>(compilation.policies.toRestrictions())
        policies.putAll(ChromePolicies.FIXED)
        val unenforced = compilation.findings
            .filter { it.action != RuleAction.Allow && (it.enforcement == ChromeEnforcement.NotEnforceable || it.enforcement == ChromeEnforcement.Partial) }
            .map { UnenforcedBlock(it.ruleId ?: "${it.origin}:${it.reason}", it.enforcement) }
        return ChromeOutput(policies, unenforced)
    }

    /** An unrestricted member: the family's adult category blocked above nothing but the parents' allow rules (`Decider.baseline`). */
    private fun baseline(config: FamilyConfig, memberId: String, now: Instant): ChromeCompilation? {
        if (!config.baseline.blockAdult) return null
        val base = EffectiveUrlPolicy.forBaseline(config, memberId, now)
        if (base.categoryDomains.isEmpty()) return null
        // Compiled as an ordinary blocklist policy (the compiler writes nothing for a baseline one); only the URL lists are kept.
        val asBlocklist = EffectiveUrlPolicy(base.memberId, FilterMode.Blocklist, YouTubeMode.Unrestricted, base.memberRules, base.globalRules, base.categoryDomains)
        val c = compiler.compile(asBlocklist, Role.Adult)
        val p = c.policies
        return ChromeCompilation(
            ChromePolicySet(true, p.urlBlocklist, p.urlAllowlist),
            c.findings.filter { it.reason != ChromeFindingReason.IpLiteralGateNotExpressible },
        )
    }

    /** `Decider.homework`: always-allowed rules and the educational category open, everything else (YouTube included) is blocked. */
    private fun homeworkPolicy(config: FamilyConfig, memberId: String, now: Instant): EffectiveUrlPolicy {
        val normal = EffectiveUrlPolicy.forMember(config, memberId, now)
        val edu = config.categories[FamilyConfig.EDUCATIONAL_CATEGORY].orEmpty().map { CategoryDomain(it, RuleAction.Allow, FamilyConfig.EDUCATIONAL_CATEGORY) }
        return EffectiveUrlPolicy(
            memberId, FilterMode.Allowlist, YouTubeMode.Off,
            normal.memberRules.filter { it.alwaysAllowed && it.action == RuleAction.Allow },
            normal.globalRules.filter { it.alwaysAllowed && it.action == RuleAction.Allow },
            edu, normal.builtinBlocks,
        )
    }
}

object ChromePolicySources {
    /** The source the app uses. */
    fun default(urls: UrlNormalizer): ChromePolicySource = CompilerChromePolicySource(urls)
}
