package com.webfilter.core

import com.webfilter.core.engine.RequestKind
import com.webfilter.core.engine.RequestNames
import com.webfilter.core.model.PatternType
import com.webfilter.core.urls.CompileResult
import com.webfilter.core.urls.HostKind
import com.webfilter.core.urls.PatternMatcher
import com.webfilter.core.urls.UrlNormalizer
import com.webfilter.core.youtube.YouTubeUrlKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDate
import kotlin.test.Test

/** Replays the single-class corpora written by tests/AndroidCorpus from the real C# Core. */
class UnitCorpusTest {
    private fun kind(k: HostKind) = when (k) { HostKind.IPv4 -> "ipv4"; HostKind.IPv6 -> "ipv6"; else -> "domain" }

    @Test
    fun url_normalizer_matches_the_oracle() {
        val urls = CorpusSupport.urls()
        val cases = CorpusSupport.cases("url-normalizer.json")
        val bad = ArrayList<String>()
        for (c in cases) {
            val input = c.s("input")!!
            val isHostOnly = input.startsWith("host:")
            if (!isHostOnly) {
                if (urls.isWebUrl(input) != c.b("isWebUrl")) bad.add("isWebUrl(${show(input)}) expected ${c.b("isWebUrl")}")
                val expected = c.o("url")
                val actual = urls.tryNormalize(input)
                if ((expected == null) != (actual == null)) bad.add("tryNormalize(${show(input)}) expected ${expected?.s("href")}, got ${actual?.href}")
                else if (expected != null && actual != null) {
                    val got = listOf(actual.scheme, actual.host, kind(actual.hostKind), actual.port?.toString(), actual.path, actual.query, actual.href)
                    val want = listOf(expected.s("scheme"), expected.s("host"), expected.s("hostKind"), expected.s("port"), expected.s("path"), expected.s("query"), expected.s("href"))
                    if (got != want) bad.add("tryNormalize(${show(input)}) expected $want, got $got")
                }
            }
            val raw = if (isHostOnly) input.substring(5) else input
            val host = c.o("host")!!
            val actualHost = urls.tryNormalizeHost(raw)
            if (host.b("ok") != (actualHost != null)) bad.add("tryNormalizeHost(${show(raw)}) expected ${host.s("value")}, got ${actualHost?.first}")
            else if (actualHost != null && (actualHost.first != host.s("value") || kind(actualHost.second) != host.s("kind")))
                bad.add("tryNormalizeHost(${show(raw)}) expected ${host.s("value")}/${host.s("kind")}, got ${actualHost.first}/${kind(actualHost.second)}")
        }
        CorpusSupport.assertNoMismatches("url normalizer", cases.size, bad)
    }

    @Test
    fun youtube_parser_matches_the_oracle() {
        val decider = CorpusSupport.decider()
        val cases = CorpusSupport.cases("youtube-parse.json")
        val bad = ArrayList<String>()
        for (c in cases) {
            val url = c.s("url")!!
            val p = decider.youTube.parse(url)
            val got = listOf(if (p.kind == YouTubeUrlKind.NotYouTube) "not_youtube" else p.kind.name.lowercase(), p.site?.name?.lowercase(), p.channelId, p.handle, p.customName, p.userName,
                p.videoId, p.playlistId, p.searchQuery, p.channelsOnly)
            val want = listOf(c.s("kind"), c.s("site"), c.s("channelId"), c.s("handle"), c.s("customName"), c.s("userName"), c.s("videoId"), c.s("playlistId"), c.s("searchQuery"), c.b("channelsOnly"))
            if (got != want) bad.add("parse(${show(url)}) expected $want, got $got")
            val n = decider.urls.tryNormalize(url)
            val host = n?.let { decider.youTube.isYouTubeHost(it.host) } ?: false
            val sign = n?.let { decider.youTube.isSignInHost(it.host) } ?: false
            if (host != c.b("isYouTubeHost") || sign != c.b("isSignInHost")) bad.add("host flags(${show(url)}) expected ${c.b("isYouTubeHost")}/${c.b("isSignInHost")}, got $host/$sign")
        }
        CorpusSupport.assertNoMismatches("youtube parser", cases.size, bad)
    }

    @Test
    fun patterns_match_the_oracle() {
        val urls = CorpusSupport.urls()
        val matcher = PatternMatcher(urls)
        val doc = CorpusSupport.load("patterns.json")
        val matchUrls = doc["urls"] as JsonArray
        val parsed = matchUrls.map { urls.tryNormalize(it.jsonPrimitive.content) }
        val cases = CorpusSupport.cases("patterns.json")
        val bad = ArrayList<String>()
        for (c in cases) {
            val pattern = c.s("pattern")!!
            val type = PatternType.valueOf(c.s("type")!!.replaceFirstChar { it.uppercase() })
            val result = matcher.tryCompile(pattern, type)
            val compiled = (result as? CompileResult.Ok)?.pattern
            val label = "${c.s("type")} ${show(pattern)}"
            // A regex is let in by RuleValidator (see regex_acceptance_follows_the_rule_validator), not by C# compiling it alone.
            if (type == PatternType.Regex) { if (compiled == null || c.b("compiles") != true || DIVERGENT_CASE.containsMatchIn(pattern)) continue }
            else if ((compiled != null) != c.b("compiles")) { bad.add("$label compiles: expected ${c.b("compiles")}, got ${compiled != null}"); continue }
            if (compiled == null) continue
            if (compiled.canonical != c.s("canonical")) bad.add("$label canonical expected ${c.s("canonical")}, got ${compiled.canonical}")
            val want = c.a("matches")!!.map { m -> (m as JsonArray).map { it.jsonPrimitive.int } }
            val got = ArrayList<List<Int>>()
            for ((idx, url) in parsed.withIndex()) {
                val spec = if (url == null) null else compiled.matches(url)
                if (spec != null) got.add(listOf(idx, spec.tier, spec.labels, spec.pathLength))
            }
            if (got != want) {
                val missing = want - got.toSet()
                val extra = got - want.toSet()
                bad.add("$label matches differ: missing ${missing.map { matchUrls[it[0]].jsonPrimitive.content }}, extra ${extra.map { matchUrls[it[0]].jsonPrimitive.content }}")
            }
        }
        CorpusSupport.assertNoMismatches("patterns", cases.size, bad)
    }

    /** What RuleValidator lets into the bundle must also compile here; a regex it refuses must not. */
    @Test
    fun regex_acceptance_follows_the_rule_validator() {
        val matcher = PatternMatcher(CorpusSupport.urls())
        val cases = CorpusSupport.cases("patterns.json").filter { it.s("type") == "regex" }
        val bad = ArrayList<String>()
        for (c in cases) {
            val ours = matcher.tryCompile(c.s("pattern")!!, PatternType.Regex) is CompileResult.Ok
            // The validator also requires that C# compiles it; ours must agree with both.
            val allowed = c.b("validates") == true && c.b("compiles") == true
            // Known: the engine refuses what it does not translate (class subtraction, inline option n); see Re2Subset.toJava.
            if (ours != allowed && !(allowed && !ours && NOT_TRANSLATED.containsMatchIn(c.s("pattern")!!))) bad.add("regex ${show(c.s("pattern")!!)}: RuleValidator+C# compile=$allowed, Kotlin compiles=$ours")
        }
        CorpusSupport.assertNoMismatches("regex acceptance", cases.size, bad)
    }

    @Test
    fun request_names_and_target_keys_match_the_oracle() {
        val keys = CorpusSupport.decider().targetKeys
        val cases = CorpusSupport.cases("request-names.json")
        val bad = ArrayList<String>()
        for (c in cases) {
            val input = c.s("input")
            val want = c.s("output")
            val got = when (c.s("fn")) {
                "title" -> RequestNames.title(input)
                "searchQuery" -> RequestNames.searchQuery(input)
                "handle" -> RequestNames.handle(input)
                "targetKey" -> keys.of(RequestKind.entries.first { it.name.equals(c.s("kind"), true) }, input!!, LocalDate.parse(c.s("date")!!))
                else -> error("unknown fn")
            }
            if (got != want) bad.add("${c.s("fn")}(${input?.let { show(it) }}) expected ${want?.let { show(it) }}, got ${got?.let { show(it) }}")
        }
        CorpusSupport.assertNoMismatches("request names", cases.size, bad)
    }

    companion object {
        /** U+0130 and U+0131: .NET's invariant culture keeps the Turkish dotted/dotless i apart from i; the JDK's simple case folding does not. */
        private val DIVERGENT_CASE = Regex("[İı]")
        private val NOT_TRANSLATED = Regex("""\(\?n\)|-\[""")

        fun show(s: String): String = "\"" + s.map { if (it.code in 0x20..0x7E) it.toString() else "\\u%04X".format(it.code) }.joinToString("") + "\""
    }
}

private fun show(s: String) = UnitCorpusTest.show(s)
