package com.webfilter.core.engine

import com.webfilter.core.decisions.Decision
import com.webfilter.core.decisions.DecisionResult
import com.webfilter.core.decisions.ReasonCode
import com.webfilter.core.model.BaselineProtection
import com.webfilter.core.model.Device
import com.webfilter.core.model.DeviceAccount
import com.webfilter.core.time.TimeStatus
import com.webfilter.core.time.UsageLedger
import java.time.Instant

/** What an agent sends the hub: its usage, its events, and requests queued while the hub was unreachable. */
class AgentUpload(val deviceId: String, val usage: UsageLedger, val events: List<FamilyEvent>, val queuedRequests: List<AccessRequest>)

/** An agent's persistent state. */
class AgentState(
    val deviceId: String,
    val snapshot: HubSnapshot?,
    val localUsage: UsageLedger,
    val localPauses: Map<String, Instant>,
    val outbox: List<FamilyEvent>,
    val queuedRequests: List<AccessRequest>,
    val queuedCounter: Int,
    val decisionsSeen: Map<String, Instant>? = null,
)

/**
 * The per-device enforcement core. Decides locally from the last hub snapshot plus its own usage, so it keeps working
 * while the hub is unreachable. Transport-agnostic: the host moves snapshots and uploads. Port of the C# `AgentCore`.
 */
class AgentCore(val deviceId: String, private val decider: Decider = Decider()) {
    private var snapshot: HubSnapshot? = null
    private var policies: PolicyCache? = null
    private val localUsage = UsageLedger()
    private val localPauses = HashMap<String, Instant>()
    private val outbox = ArrayList<FamilyEvent>()
    private val log = ArrayList<FamilyEvent>()
    private val queued = ArrayList<AccessRequest>()
    private val decisionsSeenMap = HashMap<String, Instant>()
    private var queuedCounter = 0

    var serviceUp = true
    var profileCachePresent = true
    var hubReachable = true

    val snapshotVersion: Int? get() = snapshot?.version
    val localEvents: List<FamilyEvent> get() = log
    val queuedRequests: List<AccessRequest> get() = queued
    val decisionsSeen: Map<String, Instant> get() = decisionsSeenMap

    /**
     * Takes a snapshot from the hub and returns the decisions in it this device has not seen yet, of members with an
     * account here: the host announces each once.
     */
    fun apply(newSnapshot: HubSnapshot): List<RequestDecision> {
        if (newSnapshot === snapshot) return emptyList()
        snapshot = newSnapshot
        policies = PolicyCache(newSnapshot.config)
        val decisions = newSnapshot.decisions ?: return emptyList()

        val members = newSnapshot.config.devices.firstOrNull { it.id == deviceId }?.accounts?.mapNotNull { it.memberId }?.toSet() ?: emptySet()
        val fresh = decisions.filter { it.memberId in members && decisionsSeenMap[it.requestId] != it.decidedAt }.sortedBy { it.decidedAt }
        decisionsSeenMap.clear()
        for (d in decisions) decisionsSeenMap[d.requestId] = d.decidedAt
        return fresh
    }

    val device: Device get() = current().config.device(deviceId)

    fun accountOf(memberId: String): DeviceAccount =
        device.accounts.firstOrNull { it.memberId == memberId } ?: throw NoSuchElementException("'$memberId' has no account on $deviceId")

    fun accountNamed(name: String): DeviceAccount =
        device.accounts.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: throw NoSuchElementException("No account '$name' on $deviceId")

    fun view(): PolicyView {
        val s = current()
        val usage = s.usage.copy()
        usage.mergeFrom(localUsage)
        return PolicyView(s.config, s.runtime, usage, localPauses, policies)
    }

    /** The decision [decideUrl] would make, without recording a block. */
    fun explainUrl(account: DeviceAccount, url: String, now: Instant): DecisionResult {
        if (!serviceUp) return decider.failClosed(account, cache(account, now), url)
        return if (account.memberId == null)
            (if (account.isAdmin) decider.baseline(view(), null, url, now) else decider.unlinkedUrl(view(), url, now))
        else decider.url(view(), account.memberId, url, now)
    }

    /** Decides and records a block, except for the parents' own accounts (PROTECTION-SPEC section 13). */
    fun decideUrl(account: DeviceAccount, url: String, now: Instant): DecisionResult {
        val result = explainUrl(account, url, now)
        if (result.decision == Decision.Block && serviceUp && !isParent(account))
            raise(FamilyEvent(EventType.Blocked, now, account.memberId, deviceId, result.reason, url = url))
        return result
    }

    fun decideYouTube(account: DeviceAccount, page: YouTubePage, now: Instant): DecisionResult {
        if (!serviceUp) return decider.failClosed(account, cache(account, now), page.url)
        if (account.memberId == null)
            return if (account.isAdmin) DecisionResult.allow(ReasonCode.AllowedUnrestricted) else decider.unlinkedUrl(view(), page.url, now)
        val result = decider.youTube(view(), account.memberId, page, now)
        if (result.decision == Decision.Block) raise(FamilyEvent(EventType.Blocked, now, account.memberId, deviceId, result.reason, url = page.url))
        return result
    }

    fun decideApp(account: DeviceAccount, app: AppIdentity, now: Instant): DecisionResult {
        if (account.memberId == null)
            return if (account.isAdmin) DecisionResult.allow(ReasonCode.AllowedUnrestricted) else DecisionResult.block(ReasonCode.BlockedAppNetwork)
        val result = decider.app(view(), account.memberId, app, now)
        if (result.decision == Decision.Block)
            raise(FamilyEvent(EventType.AppBlocked, now, account.memberId, deviceId, result.reason, app = app.path ?: app.pkg ?: app.publisher))
        return result
    }

    fun reportProblem(account: DeviceAccount, detail: String, now: Instant) =
        raise(FamilyEvent(EventType.Service, now, account.memberId, deviceId, detail = detail))

    /** One of the parents' own accounts, whose browsing is never recorded. */
    fun isParent(account: DeviceAccount): Boolean {
        if (account.memberId == null) return account.isAdmin
        val s = snapshot ?: return false
        return BaselineProtection.appliesTo(s.config, account)
    }

    /**
     * A heartbeat: a browser's on Windows, or on Android the screen being on in the child's user. The minute counts only
     * when time counts at this instant; with [app] (Android's foreground package), not in an always-allowed app.
     */
    fun heartbeat(account: DeviceAccount, now: Instant, active: Boolean, app: AppIdentity? = null) {
        if (!serviceUp || !active || account.memberId == null) return
        if (decider.countsScreenTime(view(), account.memberId, app, now)) localUsage.mark(account.memberId, deviceId, now)
    }

    fun timeStatus(memberId: String, now: Instant): TimeStatus = decider.time(view(), memberId, now)

    /** Emergency pause by an admin at this device; enforced here only and reported to the hub. */
    fun localPause(memberId: String, until: Instant, now: Instant) {
        localPauses[memberId] = until
        raise(FamilyEvent(EventType.AdminChange, now, memberId, deviceId, detail = "local_pause"))
    }

    /** Hands the request to the hub when reachable; otherwise queues it. */
    fun requestAccess(draft: AccessRequestDraft, sendToHub: (AccessRequestDraft) -> RequestResult): RequestResult {
        if (!serviceUp) return RequestResult.Unavailable
        if (hubReachable) {
            val sent = sendToHub(draft)
            if (sent != RequestResult.Queued) return sent
            // The hub turned out to be unreachable: keep the request until it is.
        }
        queued.firstOrNull { it.memberId == draft.memberId && it.targetKey == draft.targetKey }?.let {
            addMissingNames(it, draft)
            return RequestResult.Merged
        }
        queued.add(draft.toRequest("$deviceId-q${++queuedCounter}"))
        return RequestResult.Queued
    }

    fun export(): AgentState = AgentState(deviceId, snapshot, localUsage.copy(), HashMap(localPauses), ArrayList(outbox),
        queued.map { it.copy() }, queuedCounter, HashMap(decisionsSeenMap))

    /** Puts back an upload that could not be delivered. */
    fun requeue(upload: AgentUpload) {
        outbox.addAll(0, upload.events)
        queued.addAll(0, upload.queuedRequests.filter { u -> queued.none { it.id == u.id } })
    }

    fun takeUpload(): AgentUpload {
        val upload = AgentUpload(deviceId, localUsage.copy(), ArrayList(outbox), ArrayList(queued))
        outbox.clear()
        queued.clear()
        return upload
    }

    private fun current(): HubSnapshot = snapshot ?: throw IllegalStateException("$deviceId has not received a hub snapshot yet")

    private fun cache(account: DeviceAccount, now: Instant): ProfileCacheEntry? =
        if (profileCachePresent && snapshot != null) decider.profileFor(snapshot!!.config, account, now) else null

    private fun raise(e: FamilyEvent) {
        // The local log is for diagnostics and tests only: keep the recent part.
        if (log.size >= MAX_LOCAL_EVENTS) log.subList(0, MAX_LOCAL_EVENTS / 2).clear()
        log.add(e)
        outbox.add(e)
    }

    companion object {
        private const val MAX_LOCAL_EVENTS = 2000

        /** A request merged into an open one may know the channel's names that one lacked. */
        fun addMissingNames(open: AccessRequest, draft: AccessRequestDraft) {
            if (open.title == null) open.title = draft.title
            if (open.handle == null) open.handle = draft.handle
            if (open.searchQuery == null) open.searchQuery = draft.searchQuery
        }
    }
}
