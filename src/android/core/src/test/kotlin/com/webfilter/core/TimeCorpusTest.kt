package com.webfilter.core

import com.webfilter.core.model.DailyLimit
import com.webfilter.core.model.Schedule
import com.webfilter.core.time.MemberTimeRules
import com.webfilter.core.time.TimeCalculator
import com.webfilter.core.time.TimeGrant
import com.webfilter.core.time.TimeQuery
import com.webfilter.core.time.UsageLedger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlin.test.Test

/** Replays TimeCalculator and UsageLedger from the real C# Core: DST transitions in several zones, grants, windows. */
class TimeCorpusTest {
    private fun instant(s: String): Instant = OffsetDateTime.parse(s).toInstant()

    private fun rules(node: JsonObject) = MemberTimeRules(
        node["schedules"]!!.jsonArray.map { Schedule("m", it.a("days")!!.map { d -> d.jsonPrimitive.int }.toSet(), it.i("start")!!, it.i("end")!!) },
        node["limits"]!!.jsonArray.map { DailyLimit("m", it.a("days")!!.map { d -> d.jsonPrimitive.int }.toSet(), it.i("minutes")!!) },
    )

    private fun grants(a: JsonArray?) = a!!.map { TimeGrant(LocalDate.parse(it.s("localDate")), it.i("extra")!!, it.i("tempStart"), it.i("tempEnd")) }

    @Test
    fun time_and_ledger_match_the_oracle() {
        val doc = CorpusSupport.load("time.json")
        val ruleSets = doc["rules"]!!.jsonObject.mapValues { rules(it.value.jsonObject) }
        val cases = CorpusSupport.cases("time.json")
        val bad = ArrayList<String>()
        for (c in cases) {
            val zone = ZoneId.of(c.s("zone")!!)
            val label = "${c.s("fn")} ${c.s("zone")} ${c.s("now") ?: c.s("asOf")} rules=${c.s("rules")}"
            when (c.s("fn")) {
                "evaluate" -> {
                    val s = TimeCalculator.evaluate(TimeQuery(ruleSets.getValue(c.s("rules")!!), zone, instant(c.s("now")!!), c.i("used")!!, grants(c.a("grants"))))
                    val got = listOf(s.state.name, s.limitMinutes, s.remainingMinutes, s.windowEndsAtMinute, s.inWindow)
                    val want = listOf(c.s("state"), c.i("limit"), c.i("remaining"), c.i("windowEnds"), c.b("inWindow"))
                    if (got != want) bad.add("$label used=${c.i("used")} grants=${c.a("grants")}: expected $want, got $got")
                }
                "extension" -> {
                    val g = TimeCalculator.createExtension(ruleSets.getValue(c.s("rules")!!), zone, instant(c.s("now")!!), c.i("minutes")!!, grants(c.a("existing")))
                    val got = listOf(g.localDate.toString(), g.extraMinutes, g.tempWindowStart, g.tempWindowEnd)
                    val want = listOf(c.s("localDate"), c.i("extra"), c.i("tempStart"), c.i("tempEnd"))
                    if (got != want) bad.add("$label minutes=${c.i("minutes")}: expected $want, got $got")
                }
                "day" -> {
                    val now = instant(c.s("now")!!)
                    val got = listOf(TimeCalculator.localDate(now, zone).toString(), TimeCalculator.localMinuteOfDay(now, zone), TimeCalculator.nextLocalMidnight(now, zone).epochSecond)
                    val want = listOf(c.s("localDate"), c.i("minuteOfDay"), c.prim("nextMidnight").content.toLong())
                    if (got != want) bad.add("$label: expected $want, got $got")
                }
                "ledger" -> {
                    val ledger = UsageLedger()
                    for (m in c.a("marks")!!) ledger.mark("m", (m as JsonArray)[0].jsonPrimitive.content, instant(m[1].jsonPrimitive.content))
                    val got = ledger.creditedMinutes("m", LocalDate.parse(c.s("date")!!), zone, instant(c.s("asOf")!!))
                    if (got != c.i("credited")) bad.add("$label date=${c.s("date")}: expected ${c.i("credited")}, got $got")
                }
                else -> error("unknown fn ${c.s("fn")}")
            }
        }
        CorpusSupport.assertNoMismatches("time", cases.size, bad)
    }

    private fun JsonObject.prim(key: String) = this[key]!!.jsonPrimitive
}
