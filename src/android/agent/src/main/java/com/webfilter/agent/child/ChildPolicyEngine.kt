package com.webfilter.agent.child

import com.webfilter.agent.sync.SnapshotBridge
import com.webfilter.core.engine.AgentCore
import com.webfilter.core.engine.Decider
import com.webfilter.core.engine.HubSnapshot
import com.webfilter.core.model.DeviceAccount
import com.webfilter.core.decisions.DecisionResult
import com.webfilter.core.time.TimeState
import com.webfilter.core.model.EffectiveUrlPolicy
import com.webfilter.core.model.FilterMode
import com.webfilter.core.model.YouTubeMode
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

    /** The member's time state now (daily limit, schedule window), from the hub's usage in the policy; Unlimited for an unlinked account. */
    fun timeState(now: Instant): TimeState = memberId?.let { core.timeStatus(it, now).state } ?: TimeState.Unlimited

    /** True when the member has schedules or daily limits: the time state can then change at any minute, so the child looks again every minute. */
    val hasTimeRules: Boolean get() = memberId?.let { m -> snapshot.config.schedules.any { it.memberId == m } || snapshot.config.dailyLimits.any { it.memberId == m } } == true

    /** The policy of an account no parent has linked (`Decider.unlinkedUrl`): allowlist mode, YouTube off, only the always-allowed global rules. */
    fun unlinkedPolicy(now: Instant): EffectiveUrlPolicy = EffectiveUrlPolicy(
        "", FilterMode.Allowlist, YouTubeMode.Off, emptyList(),
        snapshot.config.rules.filter { it.memberId == null && it.alwaysAllowed && it.isActiveAt(now) }, emptyList(),
    )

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

