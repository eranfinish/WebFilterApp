package com.webfilter.agent.child

import com.webfilter.agent.sync.SnapshotBridge
import com.webfilter.core.decisions.Decision
import com.webfilter.core.decisions.DecisionResult
import com.webfilter.core.decisions.ReasonCode
import com.webfilter.core.engine.AgentCore
import com.webfilter.core.engine.Decider
import com.webfilter.core.engine.HubSnapshot
import com.webfilter.core.model.DeviceAccount
import com.webfilter.core.model.EffectiveUrlPolicy
import com.webfilter.core.urls.IdnMapper
import com.webfilter.core.urls.UrlNormalizer
import java.time.Instant

/**
 * The child user's view of its stored [ChildPolicy]: the engine of :core loaded with the slice user 0 delivered. One instance
 * per policy version; build a new one when a new version arrives.
 */
class ChildPolicyEngine(val policy: ChildPolicy, idn: IdnMapper) {
    val snapshot: HubSnapshot = SnapshotBridge.toEngine(policy.snapshot)
    val account: DeviceAccount = snapshot.config.device(policy.deviceId).accounts.first { it.accountId == policy.accountId }
    private val core = AgentCore(policy.deviceId, Decider(UrlNormalizer(idn))).also { it.apply(snapshot) }

    val version: Int get() = policy.version
    val memberId: String? get() = account.memberId

    /** The decision for [url] now, without recording anything (the child's own events are a later milestone). */
    fun explainUrl(url: String, now: Instant): DecisionResult = core.explainUrl(account, url, now)

    /**
     * The next instant after [now] at which this policy changes by itself (a rule expires, a pause or homework ends), or null.
     * The child re-applies Chrome's policy then, so a "for an hour" approval ends without the hub.
     */
    fun nextChange(now: Instant): Instant? {
        val ruleExpiry = EffectiveUrlPolicy.nextExpiry(snapshot.config, memberId, now)
        val runtime = memberId?.let { snapshot.runtime[it] }
        val runtimeEnds = listOfNotNull(runtime?.pausedUntil, runtime?.homeworkUntil).filter { it > now }
        return (listOfNotNull(ruleExpiry) + runtimeEnds).minOrNull()
    }
}

/** The tunnel's answer for one destination. */
data class VetoResult(val block: Boolean, val reason: ReasonCode, val policyVersion: Int?)

/**
 * The hook the tunnel (another developer's `vpn` package) calls to get the parent's veto for a host it saw in an SNI or a
 * connection (ANDROID-PLAN, hybrid model 2026-11-29: our rules only add blocks). It never opens what another filter blocks, so
 * the allowlist mode's default block is not a veto. It must be cheap and thread-safe.
 */
fun interface TunnelVeto {
    fun check(host: String, now: Instant): VetoResult
}

/** [TunnelVeto] over whatever policy the child currently holds ([engine] is read on every call). */
class PolicyTunnelVeto(private val engine: () -> ChildPolicyEngine?) : TunnelVeto {
    override fun check(host: String, now: Instant): VetoResult {
        // Fail closed (rule 4) while no policy has arrived: the tunnel can tell this apart by the reason.
        val e = engine() ?: return VetoResult(true, ReasonCode.BlockedServiceUnavailable, null)
        val result = e.explainUrl("https://$host/", now)
        val block = result.decision == Decision.Block && result.reason in DOMAIN_LEVEL_BLOCKS
        return VetoResult(block, result.reason, e.version)
    }

    companion object {
        /** Blocks that depend on the host alone. Time, path and allowlist-default blocks are enforced elsewhere. */
        val DOMAIN_LEVEL_BLOCKS = setOf(
            ReasonCode.BlockedRule, ReasonCode.BlockedCategory, ReasonCode.BlockedBaselineAdult,
            ReasonCode.BlockedIpLiteral, ReasonCode.BlockedYouTubeOff,
        )
    }
}
