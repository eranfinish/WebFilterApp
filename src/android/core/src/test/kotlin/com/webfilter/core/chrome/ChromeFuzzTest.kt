package com.webfilter.core.chrome

import com.webfilter.core.decisions.ReasonCode
import com.webfilter.core.model.FilterMode
import com.webfilter.core.model.PatternType
import com.webfilter.core.model.Rule
import com.webfilter.core.model.RuleAction
import com.webfilter.core.model.YouTubeMode
import com.webfilter.core.veto.HostVeto
import com.webfilter.core.veto.VetoReason
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Random policies over a small universe of hosts and paths, checked against the engine: for any rule set Chrome must not let
 * through what the engine blocks unless the blocking rule is reported as partial or not enforceable. The universe is small on
 * purpose, so that rules collide: member and global, allow and block, parent and subdomain, host and path.
 */
class ChromeFuzzTest {
    private val hosts = listOf("example.com", "a.example.com", "b.a.example.com", "example.org", "www.example.org", "x.test", "1.2.3.4")
    private val paths = listOf("", "/x", "/x/y", "/xz", "/q")
    private val patternHosts = listOf("example.com", "a.example.com", "example.org", "x.test", "1.2.3.4")
    private val prefixPaths = listOf("", "/", "/x", "/x/", "/x/y")

    private fun randomRule(r: Random, i: Int): Rule {
        val member = if (r.nextInt(3) == 0) null else "kid"
        val action = if (r.nextInt(5) < 2) RuleAction.Allow else RuleAction.Block
        val always = action == RuleAction.Allow && r.nextInt(3) == 0
        val host = patternHosts[r.nextInt(patternHosts.size)]
        return when (r.nextInt(5)) {
            0, 1 -> Rule("r$i", member, host, PatternType.Domain, action, always)
            2 -> Rule("r$i", member, "*.$host", PatternType.Wildcard, action, always)
            3 -> Rule("r$i", member, host + prefixPaths[r.nextInt(prefixPaths.size)], PatternType.Prefix, action, always)
            else -> Rule("r$i", member, "^https?://[^/]*${host.replace(".", "\\.")}(/x.*)?\$", PatternType.Regex, action, always)
        }
    }

    @Test
    fun random_policies_never_leak_without_a_finding() {
        val random = Random(20261130)
        var comparisons = 0
        var looserReported = 0
        var stricter = 0
        val bad = ArrayList<String>()
        repeat(400) { round ->
            val mode = if (random.nextBoolean()) FilterMode.Allowlist else FilterMode.Blocklist
            val yt = YouTubeMode.entries[random.nextInt(YouTubeMode.entries.size)]
            val timeUp = random.nextInt(4) == 0
            val rules = (0 until 1 + random.nextInt(7)).map { randomRule(random, it) }
            val f = Fixture(mode = mode, youTube = yt, rules = rules, timeUp = timeUp, imageSearch = random.nextBoolean())
            val urls = hosts.flatMap { h -> paths.map { p -> "https://$h$p" } } + hosts.filter { it.last().isLetter() }.map { "https://zz.$it/x" } + listOf("https://www.youtube.com/watch?v=1", "https://accounts.youtube.com/")
            val veto = HostVeto.compile(f.config, "kid", NOW, urls = f.urls)
            for (url in urls) {
                comparisons++
                val engine = f.decider.url(f.view, "kid", url, NOW)
                val chromeBlocks = f.chromeBlocks(url)
                if (!engine.isAllowed && !chromeBlocks) {
                    val id = engine.ruleId
                    val explained = engine.reason == ReasonCode.BlockedIpLiteral && f.compilation.findings.any { it.reason == ChromeFindingReason.IpLiteralGateNotExpressible } ||
                        id != null && f.compilation.findings.any { it.ruleId == id && (it.enforcement == ChromeEnforcement.NotEnforceable || it.enforcement == ChromeEnforcement.Partial) }
                    if (explained) looserReported++
                    else bad.add("round $round mode=$mode yt=$yt timeUp=$timeUp $url: engine $engine, Chrome allows.\n      rules=${rules.map { "${it.id}:${it.memberId ?: "*"}:${it.type}:${it.action}${if (it.alwaysAllowed) "!" else ""}:${it.pattern}" }}\n      block=${f.compilation.policies.urlBlocklist.take(12)} allow=${f.compilation.policies.urlAllowlist}")
                } else if (engine.isAllowed && chromeBlocks) stricter++

                // The host veto never blocks a host whose root the engine allows, except for the reasons that are not about rules.
                val host = f.urls.tryNormalize(url)!!.host
                val d = veto.check(host)
                if (d.block && d.reason == VetoReason.BlockedHost && !timeUp && f.decider.url(f.view, "kid", "https://$host/", NOW).isAllowed)
                    bad.add("round $round $host vetoed but the engine allows its root; rules=${rules.map { "${it.id}:${it.type}:${it.action}:${it.pattern}" }}")
            }
        }
        println("chrome fuzz: $comparisons comparisons, $stricter stricter, $looserReported looser and reported")
        assertTrue(bad.isEmpty(), "${bad.size} problems. First:\n  " + bad.take(8).joinToString("\n  "))
    }
}
