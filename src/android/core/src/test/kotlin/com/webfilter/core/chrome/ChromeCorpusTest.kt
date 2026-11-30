package com.webfilter.core.chrome

import com.webfilter.core.CorpusSupport
import com.webfilter.core.decisions.DecisionResult
import com.webfilter.core.decisions.ReasonCode
import com.webfilter.core.dto.HubJson
import com.webfilter.core.dto.SnapshotDto
import com.webfilter.core.dto.SyncMapper
import com.webfilter.core.engine.PolicyView
import com.webfilter.core.o
import com.webfilter.core.s
import com.webfilter.core.veto.HostVeto
import com.webfilter.core.veto.VetoReason
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The parity claim, over the engine's own differential corpus (the settings states and URLs that the C# engine decided,
 * tests/AndroidCorpus): for every restricted member, every URL the engine blocks is blocked by the Chrome policies we write,
 * unless the rule that blocks it is reported as partial or not enforceable. Chrome may be stricter; it may never be looser
 * without saying so.
 */
class ChromeCorpusTest {
    private class Snapshot(val view: PolicyView, val firstAt: Instant)

    private fun load(): Pair<Map<String, Snapshot>, List<Triple<String, String, Instant>>> {
        val doc = CorpusSupport.load("decisions.json")
        val cases = CorpusSupport.cases("decisions.json").filter { it.s("kind") == "url" }
        val snaps = doc["snapshots"]!!.jsonObject.mapValues { (name, node) ->
            val s = SyncMapper.fromDto(HubJson.decodeFromJsonElement(SnapshotDto.serializer(), node))
            val first = cases.firstOrNull { it.s("b") == name }?.s("at")?.let { OffsetDateTime.parse(it).toInstant() } ?: Instant.parse("2026-11-30T10:00:00Z")
            Snapshot(PolicyView(s.config, s.runtime, s.usage, emptyMap()), first)
        }
        val triples = cases.map { Triple(it.s("b")!!, it.o("input")!!.s("url")!!, OffsetDateTime.parse(it.s("at")!!).toInstant()) }
        return snaps to triples
    }

    private val timeReasons = setOf(ReasonCode.BlockedTimeWindow, ReasonCode.BlockedDailyLimit)
    private val skipped = setOf(ReasonCode.AllowedPaused, ReasonCode.BlockedHomework, ReasonCode.AllowedHomework)

    @Test
    fun chrome_is_never_looser_than_the_engine_without_a_finding() {
        val decider = CorpusSupport.decider()
        val compiler = ChromePolicyCompiler(CorpusSupport.urls())
        val (snaps, cases) = load()
        val bad = ArrayList<String>()
        var checked = 0
        var looserReported = 0
        var stricter = 0
        var same = 0

        fun check(snapName: String, view: PolicyView, member: String, url: String, at: Instant) {
            val m = view.config.member(member)
            if (!m.isRestricted) return
            val engine = decider.url(view, member, url, at)
            if (engine.reason in skipped || !engine.decision.let { it == com.webfilter.core.decisions.Decision.Allow || it == com.webfilter.core.decisions.Decision.Block }) return
            val timeUp = engine.reason in timeReasons
            val compilation = compiler.compile(view.config, member, at, timeUp)
            val p = compilation.policies
            val model = ChromeUrlFilterModel(p.urlBlocklist.map { ChromeUrlFilter.parse(it)!! }, p.urlAllowlist.map { ChromeUrlFilter.parse(it)!! })
            val normalized = CorpusSupport.urls().tryNormalize(url)
            val chromeBlocks = if (normalized == null) true else model.evaluate(normalized).blocked
            checked++
            val engineBlocks = !engine.isAllowed
            when {
                engineBlocks == chromeBlocks -> same++
                chromeBlocks -> stricter++
                else -> if (explained(engine, compilation)) looserReported++
                else bad.add("[$snapName $member ${if (timeUp) "time-up " else ""}$at] $url: engine $engine, Chrome allows; findings: ${compilation.findings.filter { it.ruleId == engine.ruleId }}")
            }
        }

        for ((snapName, url, at) in cases) {
            val snap = snaps.getValue(snapName)
            for (member in snap.view.config.members.map { it.id }) check(snapName, snap.view, member, url, at)
        }
        println("chrome corpus: $checked comparisons: $same same, $stricter stricter, $looserReported looser and reported")
        assertTrue(checked > 100, "the corpus gave only $checked comparisons")
        assertTrue(bad.isEmpty(), "${bad.size} unexplained looser results. First:\n  " + bad.take(30).joinToString("\n  "))
    }

    /** The engine blocks and Chrome does not: acceptable only when the blocking rule (or the IP gate) is reported as not fully enforced. */
    private fun explained(engine: DecisionResult, c: ChromeCompilation): Boolean {
        if (engine.reason == ReasonCode.BlockedIpLiteral) return c.findings.any { it.reason == ChromeFindingReason.IpLiteralGateNotExpressible && it.enforcement == ChromeEnforcement.NotEnforceable }
        val id = engine.ruleId ?: return false
        return c.findings.any { it.ruleId == id && (it.enforcement == ChromeEnforcement.NotEnforceable || it.enforcement == ChromeEnforcement.Partial) }
    }

    @Test
    fun a_host_veto_only_vetoes_what_the_engine_blocks_at_the_root() {
        val decider = CorpusSupport.decider()
        val (snaps, cases) = load()
        var vetoed = 0
        var checked = 0
        val bad = ArrayList<String>()
        for ((snapName, url, at) in cases) {
            val view = snaps.getValue(snapName).view
            val host = CorpusSupport.urls().tryNormalize(url)?.host ?: continue
            for (member in view.config.members.filter { it.isRestricted }.map { it.id }) {
                val veto = HostVeto.compile(view.config, member, at, urls = CorpusSupport.urls())
                val decision = veto.check(host)
                checked++
                if (!decision.block) continue
                vetoed++
                if (decision.reason != VetoReason.BlockedHost && decision.reason != VetoReason.IpLiteral && decision.reason != VetoReason.YouTubeOff) continue
                val root = decider.url(view, member, "https://" + (if (host.contains(':')) "[$host]" else host) + "/", at)
                // A paused member or homework mode is decided by the caller, which does not use the veto then (an open question).
                if (root.reason in skipped) continue
                if (root.isAllowed) bad.add("[$snapName $member] $host vetoed (${decision.reason}) but the engine allows its root: $root")
            }
        }
        println("host veto corpus: $checked checks, $vetoed vetoes")
        assertTrue(checked > 100)
        assertTrue(bad.isEmpty(), bad.take(20).joinToString("\n"))
    }
}
