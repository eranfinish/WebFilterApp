package com.webfilter.scenario

import com.webfilter.core.engine.AccessRequest
import com.webfilter.core.engine.AccessRequestDraft
import com.webfilter.core.engine.AccessRequestRules
import com.webfilter.core.engine.AgentCore
import com.webfilter.core.engine.AgentUpload
import com.webfilter.core.engine.ApprovalDuration
import com.webfilter.core.engine.ApproveScope
import com.webfilter.core.engine.Decider
import com.webfilter.core.engine.DurationKind
import com.webfilter.core.engine.EventType
import com.webfilter.core.engine.FamilyEvent
import com.webfilter.core.engine.HubSnapshot
import com.webfilter.core.engine.MemberRuntime
import com.webfilter.core.engine.PolicyCache
import com.webfilter.core.engine.PolicyView
import com.webfilter.core.engine.RequestDecision
import com.webfilter.core.engine.RequestKind
import com.webfilter.core.engine.RequestResult
import com.webfilter.core.engine.RequestStatus
import com.webfilter.core.model.AppMatchType
import com.webfilter.core.model.AppRule
import com.webfilter.core.model.DeviceAccount
import com.webfilter.core.model.FamilyConfig
import com.webfilter.core.model.FamilyMember
import com.webfilter.core.model.PatternType
import com.webfilter.core.model.Rule
import com.webfilter.core.model.RuleAction
import com.webfilter.core.model.YouTubeChannel
import com.webfilter.core.time.MemberTimeRules
import com.webfilter.core.time.TimeCalculator
import com.webfilter.core.time.TimeState
import com.webfilter.core.time.TimeStatus
import com.webfilter.core.time.UsageLedger
import java.time.Instant

/**
 * A test double of the Windows hub (the C# `HubCore`), for scenarios only: the family's source of truth, parent-set
 * runtime state, usage merged from every agent, events and access requests. It is not part of :core (the Android agent
 * never is a hub). It mirrors only what the scenario steps call, with the same event details and versioning.
 */
class SimHub(var config: FamilyConfig, private val decider: Decider) {
    private val runtime = HashMap<String, MemberRuntime>()
    private data class TimeTrack(val date: java.time.LocalDate, val remaining: Int?, val state: TimeState)
    private val timeTracks = HashMap<String, TimeTrack>()
    private var requestCounter = 0
    private var ruleCounter = 0
    private var policies: PolicyCache? = null
    private var policiesVersion = 0
    private var cached: HubSnapshot? = null

    var version = 1
        private set
    val usage = UsageLedger()
    val events = ArrayList<FamilyEvent>()
    val requests = ArrayList<AccessRequest>()

    fun runtimeOf(memberId: String): MemberRuntime = runtime.getOrPut(memberId) { MemberRuntime() }

    /** The current snapshot; the same instance is returned until something changes. A deep copy: agents never see later edits. */
    fun snapshot(): HubSnapshot {
        cached?.let { if (it.version == version) return it }
        return HubSnapshot(version, config.copy(), runtime.mapValues { it.value.copy() }, usage.copy()).also { cached = it }
    }

    fun snapshotForAgents(now: Instant): HubSnapshot = snapshot().withDecisions(recentDecisions(now))

    private fun recentDecisions(now: Instant): List<RequestDecision> {
        val since = now.minus(AccessRequestRules.DecisionWindow)
        return requests.filter { it.status != RequestStatus.Pending && it.decidedAt!! >= since }
            .sortedByDescending { it.decidedAt }.take(AccessRequestRules.MAX_DECISIONS_SENT).map { decisionOf(it) }
    }

    private fun decisionOf(request: AccessRequest): RequestDecision {
        val until = request.createdRuleId?.let { id ->
            when (request.kind) {
                RequestKind.Url -> config.rules.firstOrNull { it.id == id }?.expiresAt
                RequestKind.App -> config.appRules.firstOrNull { it.id == id }?.expiresAt
                else -> null
            }
        }
        return RequestDecision(request.id, request.memberId, request.deviceId, request.kind, request.targetKey, request.status, request.decidedAt!!, until)
    }

    fun view(): PolicyView {
        if (policies == null || policiesVersion != version) { policies = PolicyCache(config); policiesVersion = version }
        return PolicyView(config, runtime, usage, emptyMap(), policies)
    }

    fun timeStatus(memberId: String, now: Instant): TimeStatus = decider.time(view(), memberId, now)

    fun ingest(upload: AgentUpload) {
        val before = usage.copy()
        usage.mergeFrom(upload.usage)
        for (e in upload.events) record(e)
        for (q in upload.queuedRequests) accept(q)
        if (!sameUsage(before)) version++
    }

    // ---- access requests ----

    /** Returns the result and the request it created or merged into. */
    fun createRequest(draft: AccessRequestDraft): Pair<RequestResult, AccessRequest?> {
        requests.firstOrNull { it.memberId == draft.memberId && it.targetKey == draft.targetKey && it.status == RequestStatus.Pending }?.let {
            AgentCore.addMissingNames(it, draft)
            return RequestResult.Merged to it
        }
        val lastDenial = requests.filter { it.memberId == draft.memberId && it.targetKey == draft.targetKey && it.status == RequestStatus.Denied }
            .mapNotNull { it.decidedAt }.maxOrNull()
        if (lastDenial != null && draft.createdAt < lastDenial.plus(AccessRequestRules.Cooldown)) return RequestResult.Cooldown to null

        val recent = requests.count { it.memberId == draft.memberId && it.createdAt > draft.createdAt.minus(AccessRequestRules.RateWindow) }
        if (recent >= AccessRequestRules.MAX_NEW_PER_WINDOW) return RequestResult.RateLimited to null

        val request = draft.toRequest("ar-${++requestCounter}")
        accept(request)
        return RequestResult.Created to request
    }

    fun approve(requestId: String, scope: ApproveScope, duration: ApprovalDuration, minutes: Int?, now: Instant) {
        val request = requestById(requestId)
        val expires: Instant? = when (duration.kind) {
            DurationKind.Minutes -> now.plusSeconds(duration.minutes * 60L)
            DurationKind.Today -> TimeCalculator.nextLocalMidnight(now, config.timeZone)
            DurationKind.Always -> null
        }
        when (request.kind) {
            RequestKind.Url -> {
                val url = if (scope == ApproveScope.Page) decider.urls.tryNormalize(request.target) else null
                val pattern = if (url != null) fitPrefix(url.host, url.path) else request.targetKey
                val rule = Rule("req-${++ruleCounter}", request.memberId, pattern, if (scope == ApproveScope.Page) PatternType.Prefix else PatternType.Domain, RuleAction.Allow, expiresAt = expires)
                config.rules.add(rule)
                request.createdRuleId = rule.id
            }
            RequestKind.YouTube -> {
                val known = config.youTubeChannels.firstOrNull { it.memberId == request.memberId && it.channelId == request.target }
                config.youTubeChannels.removeAll { it.memberId == request.memberId && it.channelId == request.target }
                config.youTubeChannels.add(YouTubeChannel(request.target, request.handle ?: known?.handle, request.title ?: known?.title, request.memberId, RuleAction.Allow))
            }
            RequestKind.App -> {
                val isPath = request.target.contains('\\') || request.target.contains('/')
                val rule = AppRule("req-${++ruleCounter}", request.memberId, if (isPath) AppMatchType.Path else AppMatchType.Package, request.target, RuleAction.Allow, expiresAt = expires)
                config.appRules.add(rule)
                request.createdRuleId = rule.id
            }
            RequestKind.Time -> extendTime(request.memberId, minutes ?: request.minutes ?: 15, now, raiseEvent = false)
        }
        decide(request, RequestStatus.Approved, now, "approve_request")
    }

    fun deny(requestId: String, now: Instant) = decide(requestById(requestId), RequestStatus.Denied, now, "deny_request")

    /** The longest directory of the path that fits the browsers' limit (80 characters), or the path itself. */
    private fun fitPrefix(host: String, path: String): String {
        val canonical = com.webfilter.core.urls.UrlNormalizer.normalizePath(path).lowercase()
        if (canonical.length <= MAX_PREFIX_PATH) return host + path
        val slash = canonical.lastIndexOf('/', MAX_PREFIX_PATH - 1)
        return host + canonical.substring(0, slash + 1)
    }

    // ---- admin actions ----

    /** Records the accounts a device reports: new ones unlinked; a known one keeps its link and takes the reported name and admin flag. */
    fun reportAccounts(deviceId: String, seen: List<DeviceAccount>, now: Instant) {
        val index = config.devices.indexOfFirst { it.id == deviceId }
        if (index < 0) return
        val accounts = config.devices[index].accounts.toMutableList()
        var added = 0
        var updated = false
        for (account in seen) {
            val known = accounts.indexOfFirst { it.accountId.equals(account.accountId, ignoreCase = true) }
            if (known < 0) {
                accounts.add(account.copy(memberId = null, guest = false))
                added++
            } else if (accounts[known].name != account.name || accounts[known].isAdmin != account.isAdmin) {
                accounts[known] = accounts[known].copy(name = account.name, isAdmin = account.isAdmin)
                updated = true
            }
        }
        if (added == 0 && !updated) return
        config.devices[index] = config.devices[index].copy(accounts = accounts)
        changed(now, null, if (added > 0) "new_accounts" else "accounts_updated")
    }

    fun addRule(rule: Rule, now: Instant) {
        require(config.rules.none { it.id == rule.id }) { "A rule with id '${rule.id}' already exists." }
        config.rules.add(rule)
        changed(now, rule.memberId, "add_rule")
    }

    fun removeRule(ruleId: String, now: Instant) {
        val rule = config.rules.firstOrNull { it.id == ruleId } ?: throw NoSuchElementException("Unknown rule '$ruleId'")
        config.rules.remove(rule)
        changed(now, rule.memberId, "remove_rule")
    }

    fun setMember(member: FamilyMember, now: Instant) {
        config.members[config.members.indexOfFirst { it.id == member.id }] = member
        changed(now, member.id, "set_member")
    }

    fun extendTime(memberId: String, minutes: Int, now: Instant) = extendTime(memberId, minutes, now, raiseEvent = true)

    fun pause(memberId: String, until: Instant, now: Instant) { runtimeOf(memberId).pausedUntil = until; changed(now, memberId, "pause") }

    fun resume(memberId: String, now: Instant) { runtimeOf(memberId).pausedUntil = null; changed(now, memberId, "resume") }

    fun startHomework(memberId: String, minutes: Int, now: Instant) { runtimeOf(memberId).homeworkUntil = now.plusSeconds(minutes * 60L); changed(now, memberId, "start_homework") }

    fun stopHomework(memberId: String, now: Instant) { runtimeOf(memberId).homeworkUntil = null; changed(now, memberId, "stop_homework") }

    // ---- time events ----

    /** Raises time warnings (10/5/1 minutes left) and "time expired" when usage crosses them. Call on every time step. */
    fun tick(now: Instant) {
        for (member in config.members.filter { it.isRestricted }) {
            val status = timeStatus(member.id, now)
            val today = TimeCalculator.localDate(now, config.timeZone)
            val track = timeTracks[member.id]
            if (track != null && track.date == today) {
                val remaining = status.remainingMinutes
                if (remaining != null && track.remaining != null)
                    for (threshold in listOf(10, 5, 1))
                        if (remaining <= threshold && track.remaining > threshold)
                            record(FamilyEvent(EventType.TimeWarning, now, member.id, null, remainingMinutes = threshold))
                if (status.state == TimeState.Expired && track.state != TimeState.Expired)
                    record(FamilyEvent(EventType.TimeExpired, now, member.id, null))
            }
            timeTracks[member.id] = TimeTrack(today, status.remainingMinutes, status.state)
        }
    }

    // ---- helpers ----

    private fun extendTime(memberId: String, minutes: Int, now: Instant, raiseEvent: Boolean) {
        val rt = runtimeOf(memberId)
        rt.grants.add(TimeCalculator.createExtension(MemberTimeRules.forMember(config, memberId), config.timeZone, now, minutes, rt.grants))
        if (raiseEvent) changed(now, memberId, "extend_time") else version++
    }

    private fun accept(request: AccessRequest) {
        requests.add(request)
        record(FamilyEvent(EventType.AccessRequest, request.createdAt, request.memberId, request.deviceId, url = request.target, detail = request.kind.name.lowercase()))
        version++
    }

    private fun record(e: FamilyEvent) { events.add(e) }

    private fun decide(request: AccessRequest, status: RequestStatus, now: Instant, detail: String) {
        request.status = status
        request.decidedAt = now
        changed(now, request.memberId, detail)
    }

    private fun requestById(id: String) = requests.firstOrNull { it.id == id } ?: throw NoSuchElementException("Unknown request '$id'")

    private fun changed(now: Instant, memberId: String?, detail: String) {
        version++
        record(FamilyEvent(EventType.AdminChange, now, memberId, null, detail = detail))
    }

    private fun sameUsage(before: UsageLedger) =
        config.members.all { m -> config.devices.all { d -> before.minutesOn(m.id, d.id).size == usage.minutesOn(m.id, d.id).size } }

    private companion object { const val MAX_PREFIX_PATH = 80 }
}
