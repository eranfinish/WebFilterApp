package com.webfilter.scenario

import com.webfilter.core.decisions.Decision
import com.webfilter.core.decisions.DecisionResult
import com.webfilter.core.engine.AccessRequest
import com.webfilter.core.engine.AccessRequestDraft
import com.webfilter.core.engine.AgentCore
import com.webfilter.core.engine.AppIdentity
import com.webfilter.core.engine.ApprovalDuration
import com.webfilter.core.engine.ApproveScope
import com.webfilter.core.engine.Decider
import com.webfilter.core.engine.EventType
import com.webfilter.core.engine.FamilyEvent
import com.webfilter.core.engine.RequestKind
import com.webfilter.core.engine.RequestNames
import com.webfilter.core.engine.RequestResult
import com.webfilter.core.engine.YouTubePage
import com.webfilter.core.model.DeviceAccount
import com.webfilter.core.model.FamilyConfig
import com.webfilter.core.time.TimeState
import com.webfilter.core.time.TimeStatus
import com.webfilter.core.youtube.YouTubeUrlKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant

/**
 * The level-1 runner (C# `ScenarioRunner`): one hub double and one agent per fixture device, in memory, with a simulated
 * clock and network. Sync is instant while an agent is reachable. Executes the steps of one scenario and collects every
 * mismatch as a readable line.
 */
class ScenarioRunner(fixture: JsonObject, private val scenario: JsonObject, private val decider: Decider) {
    private val config: FamilyConfig = FixtureLoader.load(fixture, scenario["setup"] as? JsonObject)
    private val hub = SimHub(config, decider)
    private val agents = LinkedHashMap<String, AgentCore>()
    private val requestAliases = HashMap<String, String>()
    private val failures = ArrayList<String>()
    private val start: Instant
    private var now: Instant

    private val zone get() = config.timeZone

    init {
        for (device in config.devices) agents[device.id] = AgentCore(device.id, decider)
        start = LocalTimes.parse(scenario.str("start"), Instant.EPOCH, zone)
        now = start
        sync()
    }

    fun run(): List<String> {
        val steps = scenario.child("steps").arr()
        for ((i, step) in steps.withIndex()) {
            val label = "step ${i + 1} (${step.str("do")})"
            step.optStr("at")?.let { now = LocalTimes.parse(it, now, zone) }
            try {
                execute(step.obj(), label)
            } catch (ex: Exception) {
                failures.add("$label: threw ${ex::class.simpleName}: ${ex.message}")
            }
            sync()
        }
        return failures
    }

    private fun execute(step: JsonObject, label: String) {
        when (step.str("do")) {
            "navigate" -> {
                val agent = agentOf(step)
                val account = step.optStr("account")?.let { agent.accountNamed(it) } ?: agent.accountOf(step.str("member"))
                checkDecision(label, step.str("url"), agent.decideUrl(account, step.str("url"), now), step.child("expect")!!)
            }
            "checkUrls" -> {
                val agent = agentOf(step)
                val account = agent.accountOf(step.str("member"))
                for ((c, case) in step.child("cases").arr().withIndex())
                    checkDecision("$label case ${c + 1}", case.str("url"), agent.decideUrl(account, case.str("url"), now), case.child("expect")!!)
            }
            "parseYouTube" -> for (c in step.child("cases").arr()) checkYouTubeParse(label, c)
            "youtube" -> {
                val agent = agentOf(step)
                val page = step.child("page")!!
                val result = agent.decideYouTube(agent.accountOf(step.str("member")), YouTubePage(page.str("url"), page.optStr("channelId"), page.optStr("handle")), now)
                checkDecision(label, page.str("url"), result, step.child("expect")!!)
            }
            "app" -> {
                val agent = agentOf(step)
                val app = step.child("app")!!
                val identity = AppIdentity(app.optStr("path"), app.optStr("package"), app.optStr("publisher"))
                checkDecision(label, identity.path ?: identity.pkg ?: "", agent.decideApp(agent.accountOf(step.str("member")), identity, now), step.child("expect")!!)
            }
            "browse" -> browse(step.child("sessions").arr())
            "setTime" -> now = LocalTimes.parse(step.str("to"), now, zone)
            "admin" -> admin(step)
            "expectTime" -> expectTime(label, step)
            "expectEvents" -> expectEvents(label, step)
            "network" -> agents.getValue(step.str("device")).hubReachable = step.str("hub") == "online"
            "reportAccounts" -> hub.reportAccounts(step.str("device"),
                step.child("accounts").arr().map { DeviceAccount(it.str("accountId"), it.str("name"), null, it.child("isAdmin")!!.jsonPrimitive.boolean) }, now)
            "service" -> {
                val target = agents.getValue(step.str("device"))
                target.serviceUp = step.str("state") == "up"
                target.profileCachePresent = (step.optStr("profileCache") ?: "present") == "present"
            }
            "setSystemTimezone" -> {} // decisions use the family zone only
            "requestAccess" -> requestAccess(label, step)
            "expectRequests" -> expectRequests(label, step)
            else -> failures.add("$label: unknown step")
        }
    }

    // ---- steps ----

    private class Session(val member: String, val agent: AgentCore, val from: Instant, val to: Instant, val active: Boolean, val app: AppIdentity?)

    private fun browse(sessions: JsonArray) {
        val parsed = sessions.map { s ->
            Session(s.str("member"), agentFor(s.str("member"), s.optStr("device")), LocalTimes.parse(s.str("from"), now, zone), LocalTimes.parse(s.str("to"), now, zone),
                s.optBool("active") ?: true, s.child("app")?.let { AppIdentity(pkg = it.str("package")) })
        }
        val end = parsed.maxOf { it.to }
        var t = parsed.minOf { it.from }
        while (t <= end) {
            for (s in parsed.filter { it.from <= t && t < it.to }) s.agent.heartbeat(s.agent.accountOf(s.member), t, s.active, s.app)
            sync()
            hub.tick(t)
            t = t.plusSeconds(30)
        }
        now = end
    }

    private fun admin(step: JsonObject) {
        val action = step.str("action")
        val member = step.optStr("member")
        if ((step.optStr("scope") ?: "hub") == "local") {
            check(action == "pause") { "local '$action' is not an agent action" }
            agents.getValue(step.str("device")).localPause(member!!, LocalTimes.parse(step.str("until"), now, zone), now)
            return
        }
        when (action) {
            "extendTime" -> hub.extendTime(member!!, step.optInt("minutes")!!, now)
            "pause" -> hub.pause(member!!, LocalTimes.parse(step.str("until"), now, zone), now)
            "resume" -> hub.resume(member!!, now)
            "startHomework" -> hub.startHomework(member!!, step.optInt("minutes")!!, now)
            "stopHomework" -> hub.stopHomework(member!!, now)
            "addRule" -> hub.addRule(FixtureLoader.parseRule(step.child("rule")!!, zone), now)
            "removeRule" -> hub.removeRule(step.str("ruleId"), now)
            "setMember" -> {
                val patch = step.child("patch").obj()
                hub.setMember(FixtureLoader.patchMember(config.member(patch.str("id")), patch), now)
            }
            "approveRequest" -> {
                val minutes = step.optInt("minutes")
                val duration = if (minutes != null && step.optStr("duration") == null) ApprovalDuration.forMinutes(minutes)
                else if (step.optStr("duration") == "today") ApprovalDuration.Today else ApprovalDuration.Always
                val scope = if (step.optStr("approveAs") == "page") ApproveScope.Page else ApproveScope.Host
                hub.approve(requestAliases.getValue(step.str("request")), scope, duration, minutes, now)
            }
            "denyRequest" -> hub.deny(requestAliases.getValue(step.str("request")), now)
            else -> throw UnsupportedOperationException("admin action '$action'")
        }
    }

    private fun expectTime(label: String, step: JsonObject) {
        val member = step.str("member")
        val views: List<Pair<String, TimeStatus>> = step.optStr("device")?.let { listOf(it to agents.getValue(it).timeStatus(member, now)) }
            ?: (listOf("hub" to hub.timeStatus(member, now)) + agents.values.filter { it.hubReachable }.map { it.deviceId to it.timeStatus(member, now) })
        for ((who, status) in views) {
            compare(label, who, "state", step.str("state"), stateWire(status.state))
            step.optInt("usedMinutes")?.let { compare(label, who, "usedMinutes", it, status.usedMinutes) }
            step.optInt("limitMinutes")?.let { compare(label, who, "limitMinutes", it, status.limitMinutes) }
            step.optInt("remainingMinutes")?.let { compare(label, who, "remainingMinutes", it, status.remainingMinutes) }
            if (step.has("windowEndsAt")) {
                val actual = status.windowEndsAtMinute?.let { "%02d:%02d".format(it / 60, it % 60) }
                compare(label, who, "windowEndsAt", step.optStr("windowEndsAt"), actual)
            }
        }
    }

    private fun expectEvents(label: String, step: JsonObject) {
        val type = parseEventType(step.str("type"))
        val member = step.optStr("member")
        val since = step.optStr("since")?.let { LocalTimes.parse(it, now, zone) } ?: start
        val source: List<FamilyEvent> = step.optStr("device")?.let { agents.getValue(it).localEvents } ?: hub.events
        val events = source.filter { it.type == type && it.at >= since && (member == null || it.memberId == member) }.sortedBy { it.at }
        val expect = step.child("expect")!!
        expect.optInt("count")?.let { compare(label, "events", "count of ${step.str("type")}", it, events.size) }
        var cursor = 0
        for (item in expect.child("items").arr()) {
            val index = (cursor until events.size).firstOrNull { eventMatches(events[it], item) } ?: -1
            if (index < 0) {
                failures.add("$label: no ${step.str("type")} event matching $item (have: ${events.joinToString("; ") { describe(it) }})")
                continue
            }
            cursor = index + 1
        }
    }

    private fun requestAccess(label: String, step: JsonObject) {
        val memberId = step.str("member")
        val agent = agentFor(memberId, step.optStr("device"))
        val kind = when (step.str("kind")) { "url" -> RequestKind.Url; "youtube" -> RequestKind.YouTube; "app" -> RequestKind.App; else -> RequestKind.Time }
        val target = step.optStr("target") ?: ""
        // A YouTube request names its channel; the hub cleans the names as they arrive (RequestNames).
        val youtube = kind == RequestKind.YouTube
        val draft = AccessRequestDraft(memberId, agent.deviceId, kind, target,
            decider.targetKeys.of(kind, target, com.webfilter.core.time.TimeCalculator.localDate(now, zone)), step.optInt("minutes"), step.optStr("message"), now,
            if (youtube) RequestNames.title(step.optStr("title")) else null, if (youtube) RequestNames.handle(step.optStr("handle")) else null,
            if (youtube) RequestNames.searchQuery(step.optStr("searchQuery")) else null)
        var hubRequest: AccessRequest? = null
        val result = agent.requestAccess(draft) { d -> hub.createRequest(d).also { hubRequest = it.second }.first }
        val expect = step.child("expect")!!
        compare(label, agent.deviceId, "result", expect.str("result"), resultWire(result))
        val id = hubRequest?.id ?: if (result == RequestResult.Queued) agent.queuedRequests.last().id else null
        step.optStr("as")?.let { alias -> if (id != null) requestAliases[alias] = id }
        expect.optStr("sameAs")?.let { compare(label, agent.deviceId, "merged into", requestAliases[it], id) }
    }

    private fun expectRequests(label: String, step: JsonObject) {
        val source: List<AccessRequest> = step.optStr("device")?.let { agents.getValue(it).queuedRequests } ?: hub.requests
        val member = step.optStr("member")
        val status = step.optStr("status")
        val list = source.filter { (member == null || it.memberId == member) && (status == null || it.status.name.lowercase() == status) }
        val expect = step.child("expect")!!
        expect.optInt("count")?.let { compare(label, "requests", "count", it, list.size) }
        for (item in expect.child("items").arr()) {
            val alias = item.str("request")
            val request = requestAliases[alias]?.let { id -> list.firstOrNull { it.id == id } }
            if (request == null) { failures.add("$label: request '$alias' not in list (${list.joinToString(", ") { it.id }})"); continue }
            item.optStr("status")?.let { compare(label, alias, "status", it, request.status.name.lowercase()) }
            item.optStr("kind")?.let { compare(label, alias, "kind", it, request.kind.name.lowercase()) }
            item.optStr("targetKey")?.let { compare(label, alias, "targetKey", it, request.targetKey) }
            item.optStr("message")?.let { compare(label, alias, "message", it, request.message) }
            item.optStr("title")?.let { compare(label, alias, "title", it, request.title) }
            item.optStr("handle")?.let { compare(label, alias, "handle", it, request.handle) }
            item.optStr("searchQuery")?.let { compare(label, alias, "searchQuery", it, request.searchQuery) }
        }
    }

    // ---- helpers ----

    private fun sync() {
        for (agent in agents.values.filter { it.hubReachable }) hub.ingest(agent.takeUpload())
        val snapshot = hub.snapshot()
        for (agent in agents.values.filter { it.hubReachable }) agent.apply(snapshot)
    }

    private fun agentOf(step: JsonObject): AgentCore = step.optStr("device")?.let { agents.getValue(it) } ?: agentFor(step.str("member"), null)

    /** The given device, or the first fixture device on which the member has an account. */
    private fun agentFor(memberId: String, deviceId: String?): AgentCore =
        if (deviceId != null) agents.getValue(deviceId) else agents.getValue(config.devices.first { d -> d.accounts.any { it.memberId == memberId } }.id)

    private fun checkDecision(label: String, subject: String, actual: DecisionResult, expect: JsonElement) {
        val decision = expect.str("decision")
        val actualDecision = when (actual.decision) { Decision.Allow -> "allow"; Decision.Block -> "block"; Decision.Redirect -> "redirect"; else -> "not_applicable" }
        val reason = expect.optStr("reason")
        val ruleId = expect.optStr("ruleId")
        if (decision != actualDecision || (reason != null && reason != actual.reason.wire) || (ruleId != null && ruleId != actual.ruleId))
            failures.add("$label: $subject -> expected $decision/$reason${if (ruleId == null) "" else "/$ruleId"}, got $actualDecision/${actual.reason.wire}${if (actual.ruleId == null) "" else "/${actual.ruleId}"}")
    }

    private fun checkYouTubeParse(label: String, c: JsonElement) {
        val url = c.str("url")
        val actual = decider.youTube.parse(url)
        val expect = c.child("expect")!!
        compare(label, url, "kind", expect.str("kind"), if (actual.kind == YouTubeUrlKind.NotYouTube) "not_youtube" else actual.kind.name.lowercase())
        expect.optStr("site")?.let { compare(label, url, "site", it, actual.site?.name?.lowercase()) }
        for ((field, value) in listOf("channelId" to actual.channelId, "handle" to actual.handle, "customName" to actual.customName, "userName" to actual.userName,
            "videoId" to actual.videoId, "playlistId" to actual.playlistId, "searchQuery" to actual.searchQuery))
            expect.optStr(field)?.let { compare(label, url, field, it, value) }
        expect.child("channelsOnly")?.let { compare(label, url, "channelsOnly", it.jsonPrimitive.boolean, actual.channelsOnly) }
    }

    private fun eventMatches(e: FamilyEvent, item: JsonElement): Boolean =
        (item.optStr("at")?.let { at -> if (at.contains('T')) LocalTimes.full(e.at, zone) == at.substring(0, 16) else LocalTimes.hhmm(e.at, zone) == at.substring(0, 5) } ?: true) &&
            (item.optInt("remainingMinutes")?.let { e.remainingMinutes == it } ?: true) &&
            (item.optStr("reason")?.let { e.reason.wire == it } ?: true) &&
            (item.optStr("url")?.let { e.url == it } ?: true) &&
            (item.optStr("app")?.let { e.app.equals(it, ignoreCase = true) } ?: true) &&
            (item.optStr("device")?.let { e.deviceId == it } ?: true) &&
            (item.optStr("detail")?.let { e.detail == it } ?: true)

    private fun describe(e: FamilyEvent) =
        "${LocalTimes.hhmm(e.at, zone)} ${e.memberId} ${e.deviceId} ${e.remainingMinutes} ${e.reason.wire} ${e.app ?: e.url} ${e.detail}"

    private fun <T> compare(label: String, who: String, field: String, expected: T, actual: T) {
        if (expected != actual) failures.add("$label: [$who] $field expected ${expected ?: "null"}, got ${actual ?: "null"}")
    }

    private fun stateWire(s: TimeState) = when (s) {
        TimeState.Ok -> "ok"; TimeState.Warn -> "warn"; TimeState.Expired -> "expired"; TimeState.OutsideWindow -> "outside_window"; else -> "unlimited"
    }

    private fun resultWire(r: RequestResult) = when (r) {
        RequestResult.Created -> "created"; RequestResult.Merged -> "merged"; RequestResult.RateLimited -> "rate_limited"
        RequestResult.Cooldown -> "cooldown"; RequestResult.Queued -> "queued"; else -> "unavailable"
    }

    private fun parseEventType(s: String) = when (s) {
        "time_warning" -> EventType.TimeWarning; "time_expired" -> EventType.TimeExpired; "blocked" -> EventType.Blocked
        "app_blocked" -> EventType.AppBlocked; "admin_change" -> EventType.AdminChange; "access_request" -> EventType.AccessRequest
        "tamper" -> EventType.Tamper; else -> EventType.Service
    }

}
