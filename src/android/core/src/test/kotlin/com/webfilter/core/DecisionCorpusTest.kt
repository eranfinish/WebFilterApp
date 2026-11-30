package com.webfilter.core

import com.webfilter.core.decisions.Decision
import com.webfilter.core.decisions.DecisionResult
import com.webfilter.core.dto.HubJson
import com.webfilter.core.dto.SnapshotDto
import com.webfilter.core.dto.SyncMapper
import com.webfilter.core.engine.AppIdentity
import com.webfilter.core.engine.PolicyView
import com.webfilter.core.engine.YouTubePage
import com.webfilter.core.model.DeviceAccount
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.time.OffsetDateTime
import kotlin.test.Test

/**
 * Replays (settings state, member or account, input, instant) against the decisions of the real C# engine: URLs, the
 * parents' baseline, unlinked and fail-closed accounts, YouTube pages, apps and time status.
 */
class DecisionCorpusTest {
    private fun wire(r: DecisionResult) = Triple(
        when (r.decision) { Decision.Allow -> "allow"; Decision.Block -> "block"; Decision.Redirect -> "redirect"; else -> "not_applicable" }, r.reason.wire, r.ruleId)

    @Test
    fun decisions_match_the_oracle() {
        val decider = CorpusSupport.decider()
        val doc = CorpusSupport.load("decisions.json")
        val views = doc["snapshots"]!!.jsonObject.mapValues { (_, node) ->
            val snapshot = SyncMapper.fromDto(HubJson.decodeFromJsonElement(SnapshotDto.serializer(), node))
            PolicyView(snapshot.config, snapshot.runtime, snapshot.usage, emptyMap())
        }
        val cases = CorpusSupport.cases("decisions.json")
        val bad = ArrayList<String>()
        val perKind = HashMap<String, Int>()
        for (c in cases) {
            val view = views.getValue(c.s("b")!!)
            val at = OffsetDateTime.parse(c.s("at")!!).toInstant()
            val kind = c.s("kind")!!
            val input = c.o("input")!!
            val member = c.s("member")
            perKind.merge(kind, 1, Int::plus)
            if (kind == "time") { compareTime(c, decider.time(view, member!!, at), decider.countsTowardsTime(view, member, at), bad); continue }
            val actual = when (kind) {
                "url" -> decider.url(view, member!!, input.s("url")!!, at)
                "baseline" -> decider.baseline(view, member, input.s("url")!!, at)
                "unlinked" -> decider.unlinkedUrl(view, input.s("url")!!, at)
                "failClosed" -> {
                    val account = DeviceAccount("acc", "acc", member, input.b("isAdmin")!!)
                    decider.failClosed(account, if (input.b("cache") == true) decider.profileFor(view.config, account, at) else null, input.s("url")!!)
                }
                "youtube" -> decider.youTube(view, member!!, YouTubePage(input.s("url")!!, input.s("channelId"), input.s("handle")), at)
                "app" -> decider.app(view, member!!, AppIdentity(input.s("path"), input.s("package"), input.s("publisher")), at)
                else -> error("unknown kind $kind")
            }
            val expected = c.o("expected")!!
            val want = Triple(expected.s("decision"), expected.s("reason"), expected.s("ruleId"))
            if (wire(actual) != want) bad.add("[${c.s("b")} $kind ${member ?: "-"} ${c.s("at")}] ${input.toString().take(160)}: expected $want, got ${wire(actual)}")
        }
        println("decision corpus: ${cases.size} cases $perKind")
        CorpusSupport.assertNoMismatches("decisions", cases.size, bad)
    }

    private fun compareTime(c: JsonObject, s: com.webfilter.core.time.TimeStatus, counts: Boolean, bad: MutableList<String>) {
        val t = c.o("time")!!
        val got = listOf(s.state.name, s.usedMinutes, s.limitMinutes, s.remainingMinutes, s.windowEndsAtMinute, s.inWindow, counts)
        val want = listOf(t.s("state"), t.i("used"), t.i("limit"), t.i("remaining"), t.i("windowEnds"), t.b("inWindow"), t.b("counts"))
        if (got != want) bad.add("[${c.s("b")} time ${c.s("member")} ${c.s("at")}]: expected $want, got $got")
    }
}
