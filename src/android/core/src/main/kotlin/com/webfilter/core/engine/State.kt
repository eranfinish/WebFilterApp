package com.webfilter.core.engine

import com.webfilter.core.decisions.ReasonCode
import com.webfilter.core.model.EffectiveUrlPolicy
import com.webfilter.core.model.FamilyConfig
import com.webfilter.core.time.TimeGrant
import com.webfilter.core.time.UsageLedger
import java.time.Instant

/** Short-lived per-member state set by parents: pause, homework mode and extra time. */
class MemberRuntime(
    var pausedUntil: Instant? = null,
    var homeworkUntil: Instant? = null,
    val grants: MutableList<TimeGrant> = mutableListOf(),
) {
    fun isPaused(now: Instant) = pausedUntil?.let { now < it } == true
    fun isInHomework(now: Instant) = homeworkUntil?.let { now < it } == true
    fun copy() = MemberRuntime(pausedUntil, homeworkUntil, grants.toMutableList())
}

enum class EventType { TimeWarning, TimeExpired, Blocked, AppBlocked, AdminChange, AccessRequest, Tamper, Service, Search, Override }

/** Something worth showing a parent. Raised on an agent or the hub; agents forward theirs to the hub. */
data class FamilyEvent(
    val type: EventType,
    val at: Instant,
    val memberId: String?,
    val deviceId: String?,
    val reason: ReasonCode = ReasonCode.None,
    val url: String? = null,
    val app: String? = null,
    val remainingMinutes: Int? = null,
    val detail: String? = null,
    val admin: String? = null,
)

/**
 * Reuses each member's [EffectiveUrlPolicy] (and with it the evaluator's compiled index) until the settings change or a
 * rule expires. One cache per settings snapshot.
 */
class PolicyCache(val config: FamilyConfig) {
    private class Entry(val policy: EffectiveUrlPolicy, val validFrom: Instant, val validUntil: Instant?)

    private val entries = HashMap<String, Entry>()

    @Synchronized
    fun get(memberId: String, now: Instant): EffectiveUrlPolicy = get("m:$memberId", memberId, now) { EffectiveUrlPolicy.forMember(config, memberId, now) }

    @Synchronized
    fun getBaseline(memberId: String?, now: Instant): EffectiveUrlPolicy = get("b:$memberId", memberId, now) { EffectiveUrlPolicy.forBaseline(config, memberId, now) }

    private fun get(key: String, memberId: String?, now: Instant, build: () -> EffectiveUrlPolicy): EffectiveUrlPolicy {
        entries[key]?.let { if (now >= it.validFrom && (it.validUntil == null || now < it.validUntil)) return it.policy }
        val policy = build()
        entries[key] = Entry(policy, now, EffectiveUrlPolicy.nextExpiry(config, memberId, now))
        return policy
    }
}

/** What an agent receives from the hub: the settings bundle, parent-set runtime state, the shared usage and recent decisions. */
class HubSnapshot(
    val version: Int,
    val config: FamilyConfig,
    val runtime: Map<String, MemberRuntime>,
    val usage: UsageLedger,
    /** The requests the parents decided recently; null when not carried (an older hub). */
    val decisions: List<RequestDecision>? = null,
) {
    fun withDecisions(d: List<RequestDecision>?) = HubSnapshot(version, config, runtime, usage, d)
}
