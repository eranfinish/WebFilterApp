package com.webfilter.core.chrome

import com.webfilter.core.model.FilterMode
import com.webfilter.core.model.PatternType
import com.webfilter.core.model.Role
import com.webfilter.core.model.RuleAction
import com.webfilter.core.model.YouTubeMode
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Per rule kind: where Chrome is exact, stricter, or cannot enforce (ANDROID-PLAN section 3). Every row states what the engine
 * (the real [com.webfilter.core.engine.Decider]) and Chrome (the filters written, read by [ChromeUrlFilterModel]) decide for a URL.
 * "same" = equal, "stricter" = Chrome blocks what the engine allows, "LOOSER" = the engine blocks and Chrome does not: only a rule
 * that is reported as partial or not enforceable may have one.
 */
class ChromePolicyCompilerTest {
    private fun table(title: String, f: Fixture, expected: Map<String, String>) {
        val lines = ArrayList<String>()
        val wrong = ArrayList<String>()
        for ((url, want) in expected) {
            val got = f.compare(url)
            lines.add("  %-9s %-52s engine=%-5s chrome=%-5s".format(got, url, if (f.engineBlocks(url)) "block" else "allow", if (f.chromeBlocks(url)) "block" else "allow"))
            if (got != want) wrong.add("$url: expected $want, got $got")
        }
        println("== $title\n" + lines.joinToString("\n"))
        assertTrue(wrong.isEmpty(), "$title: " + wrong.joinToString("; "))
    }

    // ---- block rules, blocklist mode ----

    @Test
    fun domain_block_is_exact() {
        val f = Fixture(rules = listOf(block("r", PatternType.Domain, "example.com")))
        table("domain block example.com", f, mapOf(
            "https://example.com/" to "same", "https://www.example.com/x?y=1" to "same", "http://example.com:8080/" to "same", "https://example.org/" to "same",
            "https://notexample.com/" to "same", "https://example.com.evil.org/" to "same"))
        assertEquals(ChromeEnforcement.Exact, f.finding("r").enforcement)
        assertEquals(listOf("example.com"), f.compilation.policies.urlBlocklist)
    }

    @Test
    fun domain_block_is_normalized_like_the_engine() {
        val f = Fixture(rules = listOf(block("r", PatternType.Domain, "  Example.COM. ")))
        assertEquals(listOf("example.com"), f.compilation.policies.urlBlocklist)
        table("domain block, messy pattern", f, mapOf("https://EXAMPLE.com/" to "same", "https://a.example.com/" to "same"))
    }

    @Test
    fun wildcard_block_is_widened_to_the_base_host_and_reported() {
        val f = Fixture(rules = listOf(block("r", PatternType.Wildcard, "*.example.com")))
        table("wildcard block *.example.com", f, mapOf(
            "https://a.example.com/" to "same", "https://a.b.example.com/x" to "same", "https://example.com/" to "stricter", "https://example.org/" to "same"))
        val finding = f.finding("r")
        assertEquals(ChromeEnforcement.Stricter, finding.enforcement)
        assertEquals(ChromeFindingReason.WildcardBlockWidenedToBaseHost, finding.reason)
        assertEquals(listOf("example.com"), finding.filters)
    }

    @Test
    fun a_path_block_with_letters_is_partial_because_chrome_compares_the_path_case_sensitively() {
        // Checked in real Chrome (2026-12-01): a lowercase filter let /wiki/Roblox and /wiki/ROBLOX through.
        val f = Fixture(rules = listOf(block("r", PatternType.Prefix, "reddit.com/r/learn")))
        table("prefix block reddit.com/r/learn", f, mapOf(
            "https://reddit.com/r/learn" to "same", "https://www.reddit.com/r/learn/top?x=1" to "same", "https://reddit.com/r/learn?x=1" to "same",
            "https://reddit.com/r/learnmore" to "stricter", "https://reddit.com/r/other" to "same", "https://reddit.com/" to "same",
            "https://reddit.com/R/LEARN" to "LOOSER"))
        val finding = f.finding("r")
        assertEquals(ChromeEnforcement.Partial, finding.enforcement)
        assertEquals(ChromeFindingReason.PathCaseSensitiveInChrome, finding.reason)
        assertFalse(finding.dependsOnUnverifiedChrome)
        assertTrue(finding in f.compilation.unenforcedBlocks, "reported, so the parents can be told")
        assertTrue(explainedLooser(f.decider.url(f.view, "kid", "https://reddit.com/R/LEARN", NOW), f.compilation, f.urls.tryNormalize("https://reddit.com/R/LEARN")))
    }

    @Test
    fun a_path_rule_is_written_as_the_parents_wrote_it_and_in_lowercase() {
        // The parents' decision of 2026-12-01: the page's real spelling is blocked in Chrome, and so is the lowercase one.
        val f = Fixture(rules = listOf(block("r", PatternType.Prefix, "en.wikipedia.org/wiki/Roblox")))
        assertEquals(listOf("en.wikipedia.org/wiki/Roblox", "en.wikipedia.org/wiki/roblox"), f.finding("r").filters)
        table("block wikipedia /wiki/Roblox", f, mapOf(
            "https://en.wikipedia.org/wiki/Roblox" to "same", "https://en.wikipedia.org/wiki/roblox" to "same",
            "https://en.wikipedia.org/wiki/Tablet_computer" to "same", "https://en.wikipedia.org/wiki/ROBLOX" to "LOOSER"))
        // An approval keeps the page's spelling too, so a page with capitals opens.
        val g = Fixture(mode = FilterMode.Allowlist, rules = listOf(allow("a", PatternType.Prefix, "en.wikipedia.org/wiki/Roblox")))
        assertEquals(listOf("en.wikipedia.org/wiki/Roblox", "en.wikipedia.org/wiki/roblox"), g.finding("a").filters)
        assertFalse(g.chromeBlocks("https://en.wikipedia.org/wiki/Roblox"))
        assertTrue(g.chromeBlocks("https://en.wikipedia.org/wiki/ROBLOX"), "other spellings stay closed: safe")
    }

    @Test
    fun a_hebrew_path_is_written_with_the_escapes_a_browser_sends() {
        // The engine's path is percent-encoded and lowercased (/wiki/%d7%a8...); Chrome sees /wiki/%D7%A8... and compares case-sensitively.
        val f = Fixture(rules = listOf(block("r", PatternType.Prefix, "he.wikipedia.org/wiki/רובלוקס")))
        val upper = "/wiki/%D7%A8%D7%95%D7%91%D7%9C%D7%95%D7%A7%D7%A1"
        assertEquals(listOf("he.wikipedia.org$upper", "he.wikipedia.org${upper.lowercase()}"), f.finding("r").filters)
        table("block a Hebrew wiki page", f, mapOf(
            "https://he.wikipedia.org/wiki/רובלוקס" to "same", "https://he.wikipedia.org$upper" to "same",
            "https://he.wikipedia.org/wiki/רובלוקס/x" to "same", "https://he.wikipedia.org/wiki/שלום" to "same"))
        // Typed already encoded, in either case, it is the same page.
        val g = Fixture(rules = listOf(block("r", PatternType.Prefix, "https://he.wikipedia.org${upper.lowercase()}")))
        assertEquals(f.finding("r").filters.toSet(), g.finding("r").filters.toSet())
        assertFalse(g.chromeBlocks("https://he.wikipedia.org/wiki/שלום"))
        assertTrue(g.chromeBlocks("https://he.wikipedia.org/wiki/רובלוקס"))
    }

    @Test
    fun the_parents_spelling_survives_backslashes_and_dot_segments() {
        val f = Fixture(rules = listOf(block("r", PatternType.Prefix, "en.wikipedia.org\\wiki\\x\\..\\Roblox")))
        assertEquals(listOf("en.wikipedia.org/wiki/Roblox", "en.wikipedia.org/wiki/roblox"), f.finding("r").filters)
    }

    @Test
    fun an_allow_in_another_spelling_does_not_open_a_page_a_more_specific_block_covers() {
        // Allowlist mode: the allow is written as /Foo/ and /foo/, the block as /foo/bar. Chrome's /Foo/ would open /Foo/bar,
        // which the engine blocks (the block ignores case). The compiler adds /Foo/bar to the block instead of dropping the allow.
        val f = Fixture(mode = FilterMode.Allowlist, rules = listOf(
            allow("a", PatternType.Prefix, "example.com/Foo/"), block("b", PatternType.Prefix, "example.com/foo/bar")))
        table("allow /Foo/ with block /foo/bar", f, mapOf(
            "https://example.com/Foo/bar" to "same", "https://example.com/foo/bar" to "same", "https://example.com/Foo/bar/x" to "same",
            "https://example.com/Foo/x" to "same", "https://example.com/foo/x" to "same", "https://example.com/" to "same"))
        assertEquals(listOf("example.com/Foo/", "example.com/foo/"), f.finding("a").filters)
        assertContains(f.finding("b").filters, "example.com/Foo/bar")
    }

    @Test
    fun path_blocks_without_letters_keep_their_old_classification() {
        val f = Fixture(rules = listOf(block("a", PatternType.Prefix, "example.org/2024/"), block("b", PatternType.Prefix, "example.com/"),
            block("c", PatternType.Prefix, "example.net/123")))
        table("prefix blocks without letters", f, mapOf(
            "https://example.org/2024/" to "same", "https://example.org/2024/x" to "same", "https://example.org/2024" to "same",
            "https://example.com/anything" to "same", "https://sub.example.com/" to "same", "https://example.net/1234" to "stricter"))
        assertEquals(ChromeEnforcement.Exact, f.finding("a").enforcement)
        assertEquals(ChromeEnforcement.Exact, f.finding("b").enforcement)
        assertEquals(ChromeEnforcement.Stricter, f.finding("c").enforcement)
        assertEquals(ChromeFindingReason.PathBlockIsAPrefixInChrome, f.finding("c").reason)
    }

    @Test
    fun regex_block_cannot_be_enforced_and_is_reported() {
        val f = Fixture(rules = listOf(block("r", PatternType.Regex, "^https?://[^/]+/.*porn")))
        table("regex block", f, mapOf("https://x.com/porn" to "LOOSER", "https://x.com/ok" to "same"))
        val finding = f.finding("r")
        assertEquals(ChromeEnforcement.NotEnforceable, finding.enforcement)
        assertEquals(ChromeFindingReason.RegexBlockNotExpressible, finding.reason)
        assertTrue(f.compilation.unenforcedBlocks.any { it.ruleId == "r" })
        assertTrue(f.compilation.policies.urlBlocklist.isEmpty())
    }

    @Test
    fun ip_literal_gate_of_blocklist_mode_is_reported_not_enforceable() {
        val f = Fixture()
        table("ip literal, blocklist mode", f, mapOf("http://1.2.3.4/" to "LOOSER", "http://[::1]/" to "LOOSER", "https://example.com/" to "same"))
        val gate = f.compilation.findings.single { it.reason == ChromeFindingReason.IpLiteralGateNotExpressible }
        assertEquals(ChromeEnforcement.NotEnforceable, gate.enforcement)
        assertContains(f.compilation.unenforcedBlocks, gate)
    }

    @Test
    fun ip_literal_in_allowlist_mode_is_blocked_by_the_default() {
        val f = Fixture(mode = FilterMode.Allowlist)
        table("ip literal, allowlist mode", f, mapOf("http://1.2.3.4/" to "same", "http://[::1]/" to "same"))
        assertTrue(f.compilation.findings.none { it.reason == ChromeFindingReason.IpLiteralGateNotExpressible })
    }

    @Test
    fun category_blocks_are_domain_blocks() {
        val f = Fixture(categories = mapOf("social" to listOf("instagram.com", "tiktok.com")), categoryActions = mapOf("social" to RuleAction.Block))
        table("category block", f, mapOf("https://instagram.com/" to "same", "https://www.tiktok.com/@x" to "same", "https://example.com/" to "same"))
        assertEquals(listOf("instagram.com", "tiktok.com"), f.compilation.policies.urlBlocklist)
    }

    @Test
    fun invalid_patterns_never_match_in_the_engine_and_are_written_nowhere() {
        val f = Fixture(rules = listOf(block("r", PatternType.Domain, "*.example.com")))
        assertEquals(ChromeFindingReason.InvalidPatternNeverMatches, f.finding("r").reason)
        assertTrue(f.compilation.policies.urlBlocklist.isEmpty())
        table("invalid pattern", f, mapOf("https://a.example.com/" to "same"))
    }

    // ---- built-in blocks ----

    @Test
    fun image_search_builtins_are_enumerated_and_report_the_country_domains_they_miss() {
        val f = Fixture(imageSearch = true)
        table("image search built-ins", f, mapOf(
            "https://www.google.com/search?q=cats&udm=2" to "same", "https://google.com/search?tbm=isch&q=x" to "same", "https://www.google.co.il/imghp" to "same",
            "https://images.google.de/" to "same", "https://www.google.com/search?q=cats" to "same", "https://www.google.com/search?udm=21" to "same",
            "https://lens.google.com/" to "same", "https://www.bing.com/images/search?q=x" to "same", "https://duckduckgo.com/?q=x&ia=images" to "same",
            "https://yandex.ru/images/search" to "same", "https://www.bing.com/search?q=x" to "same",
            // a country domain that the list does not name: the engine's pattern covers it, the filters do not
            "https://www.google.com.bd/search?udm=2" to "LOOSER"))
        assertEquals(ChromeEnforcement.Partial, f.finding("builtin-image-search-google").enforcement)
        assertEquals(ChromeFindingReason.BuiltinOnlyListedCountryDomains, f.finding("builtin-image-search-google").reason)
        assertEquals(ChromeEnforcement.Exact, f.finding("builtin-image-search-duckduckgo").enforcement)
        assertTrue(f.compilation.unenforcedBlocks.any { it.ruleId == "builtin-image-search-google" })
    }

    @Test
    fun every_enumerated_builtin_filter_is_blocked_by_the_engine_too() {
        val f = Fixture(imageSearch = true, categories = mapOf("ai-chat" to listOf("chat.example")), categoryActions = mapOf("ai-chat" to RuleAction.Block))
        val bad = ArrayList<String>()
        for (finding in f.compilation.findings.filter { it.origin == RuleOrigin.Builtin }) {
            for (text in finding.filters) {
                val filter = ChromeUrlFilter.parse(text)!!
                val sample = "https://" + filter.host + (filter.path.ifEmpty { "/" }) + (if (filter.query.isEmpty()) "" else "?" + filter.query.joinToString("&"))
                if (!f.engineBlocks(sample)) bad.add("$text ($sample) is not blocked by the engine")
                if (!f.chromeBlocks(sample)) bad.add("$text ($sample) is not blocked by its own filter")
            }
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    @Test
    fun ai_mode_builtin_follows_the_ai_chat_category() {
        val f = Fixture(categories = mapOf("ai-chat" to listOf("chat.example")), categoryActions = mapOf("ai-chat" to RuleAction.Block))
        table("ai mode", f, mapOf("https://www.google.com/search?q=x&udm=50" to "same", "https://www.google.com/search?q=x" to "same", "https://chat.example/" to "same"))
        assertEquals(ChromeEnforcement.Partial, f.finding("builtin-ai-mode-google").enforcement)
    }

    // ---- allow rules ----

    @Test
    fun allowlist_mode_blocks_everything_and_a_domain_allow_opens_the_domain() {
        val f = Fixture(mode = FilterMode.Allowlist, rules = listOf(allow("r", PatternType.Domain, "example.com")))
        table("allowlist + domain allow", f, mapOf("https://example.com/" to "same", "https://www.example.com/x" to "same", "https://example.org/" to "same"))
        assertEquals("*", f.compilation.policies.urlBlocklist.first(), "the match-all filter comes first")
        assertContains(f.compilation.policies.urlAllowlist, "example.com")
        // Allowlist mode blocks the AI chatbots category by default, so the AI-mode built-in block is part of the list.
        assertTrue(f.compilation.findings.any { it.ruleId == "builtin-ai-mode-google" })
    }

    @Test
    fun wildcard_allow_that_would_also_open_the_base_host_is_left_out_and_reported_stricter() {
        val f = Fixture(mode = FilterMode.Allowlist, rules = listOf(allow("r", PatternType.Wildcard, "*.school.edu")))
        table("allowlist + wildcard allow", f, mapOf("https://a.school.edu/" to "stricter", "https://school.edu/" to "same"))
        val finding = f.finding("r")
        assertEquals(ChromeEnforcement.Stricter, finding.enforcement)
        assertEquals(ChromeFindingReason.AllowNarrowedOrDropped, finding.reason)
        assertTrue(finding.filters.isEmpty())
    }

    @Test
    fun wildcard_allow_next_to_a_root_allow_is_harmless() {
        val f = Fixture(mode = FilterMode.Allowlist, rules = listOf(allow("a", PatternType.Wildcard, "*.school.edu"), allow("b", PatternType.Domain, "school.edu")))
        table("allowlist + wildcard allow + root allow", f, mapOf("https://a.school.edu/" to "same", "https://school.edu/" to "same"))
    }

    @Test
    fun an_approved_page_opens_in_chrome_and_its_sibling_paths_are_the_accepted_widening() {
        // The parents' decision of 2026-12-01: the approved page must open; Chrome's plain prefix then also opens /schoolbus.
        val f = Fixture(mode = FilterMode.Allowlist, rules = listOf(allow("r", PatternType.Prefix, "example.com/school")))
        table("allowlist + prefix allow", f, mapOf(
            "https://example.com/school" to "same", "https://example.com/school/" to "same", "https://example.com/school/x" to "same",
            "https://example.com/schoolbus" to "LOOSER", "https://example.com/" to "same", "https://example.com/schoo" to "same",
            "https://sub.example.com/school/x" to "same"))
        assertContains(f.compilation.policies.urlAllowlist, "example.com/school")
        val finding = f.finding("r")
        assertEquals(ChromeFindingReason.PathAllowAlsoOpensSiblings, finding.reason)
        assertEquals(ChromeEnforcement.Wider, finding.enforcement)
        assertFalse(finding.dependsOnUnverifiedChrome, "checked in real Chrome on 2026-12-01")
        assertTrue(explainedLooser(f.decider.url(f.view, "kid", "https://example.com/schoolbus", NOW), f.compilation,
            f.urls.tryNormalize("https://example.com/schoolbus")), "the sibling is the reported, accepted widening")
    }

    @Test
    fun a_page_approval_does_not_open_a_more_specific_block_on_its_own_path() {
        // The widening is about sibling paths only: a block deeper in the approved page still wins in Chrome.
        val f = Fixture(mode = FilterMode.Blocklist, rules = listOf(
            allow("page", PatternType.Prefix, "example.com/explore"), block("deep", PatternType.Prefix, "example.com/explore/private")))
        table("page approval + deeper block", f, mapOf(
            "https://example.com/explore" to "same", "https://example.com/explore/private/x" to "same"))
    }

    @Test
    fun a_page_approval_under_a_blocked_site_opens_the_page_and_keeps_the_rest_of_the_site_closed() {
        // The case seen in real Chrome: tiktok.com blocked by a category, the parents approve the page /explore only.
        val f = Fixture(mode = FilterMode.Blocklist, rules = listOf(
            block("site", PatternType.Domain, "tiktok.com"), allow("page", PatternType.Prefix, "www.tiktok.com/explore")))
        table("blocked site + page approval", f, mapOf(
            "https://www.tiktok.com/explore" to "same", "https://www.tiktok.com/explore/x" to "same",
            "https://www.tiktok.com/" to "same", "https://www.tiktok.com/exploration" to "same", "https://tiktok.com/explore" to "same",
            "https://www.tiktok.com/explorex" to "LOOSER"))
    }

    @Test
    fun regex_allow_is_not_written_and_is_stricter() {
        val f = Fixture(mode = FilterMode.Allowlist, rules = listOf(allow("r", PatternType.Regex, "^https://x\\.org/ok")))
        table("allowlist + regex allow", f, mapOf("https://x.org/ok" to "stricter", "https://x.org/no" to "same"))
        assertEquals(ChromeFindingReason.RegexAllowNotExpressible, f.finding("r").reason)
        assertTrue(f.finding("r").filters.isEmpty())
    }

    @Test
    fun a_more_specific_block_still_wins_over_a_domain_allow() {
        val f = Fixture(mode = FilterMode.Allowlist, rules = listOf(allow("a", PatternType.Domain, "example.com"), block("b", PatternType.Prefix, "example.com/private")))
        table("allow + path block", f, mapOf("https://example.com/private/x" to "same", "https://example.com/public" to "same", "https://example.com/privatex" to "stricter"))
    }

    @Test
    fun a_member_block_beats_a_global_allow_in_the_engine_and_the_chrome_allow_is_dropped() {
        // Engine: member rules decide before global ones, so www.example.com is blocked. Chrome ranks by specificity: the longer host would win.
        val f = Fixture(rules = listOf(block("b", PatternType.Domain, "example.com"), allow("a", PatternType.Domain, "www.example.com", member = null)))
        table("member block vs more specific global allow", f, mapOf("https://www.example.com/" to "same", "https://example.com/" to "same", "https://other.example.com/" to "same"))
        assertTrue(f.compilation.policies.urlAllowlist.isEmpty())
        assertEquals(ChromeFindingReason.AllowChangedWithoutLoss, f.finding("a").reason)
        assertEquals(ChromeEnforcement.Exact, f.finding("a").enforcement)
    }

    @Test
    fun wildcard_block_with_a_root_allow_keeps_the_root_open_through_an_exact_host_allow() {
        val f = Fixture(rules = listOf(block("b", PatternType.Wildcard, "*.example.com"), allow("a", PatternType.Domain, "example.com")))
        table("wildcard block + root allow", f, mapOf("https://example.com/" to "same", "https://a.example.com/" to "same", "https://a.b.example.com/" to "same"))
        assertEquals(listOf(".example.com"), f.compilation.policies.urlAllowlist, "narrowed to the exact host: Chrome ranks it above the same host with subdomains")
    }

    @Test
    fun an_allow_that_Chrome_would_rank_equal_to_a_block_is_dropped_when_the_engine_blocks() {
        // Same filter text in both lists: Chrome lets the allow win (spike D); the engine's tie goes to the block.
        val f = Fixture(rules = listOf(block("b", PatternType.Domain, "example.com"), allow("a", PatternType.Domain, "example.com")))
        table("block and allow of the same domain", f, mapOf("https://example.com/" to "same", "https://www.example.com/" to "same"))
        assertTrue(f.compilation.policies.urlAllowlist.isEmpty())
    }

    @Test
    fun tie_cases_across_member_and_global_rules_never_leak() {
        // A global block and a member allow on the same host: the member rule wins in the engine, which allows; Chrome must not block more than that? It may (stricter).
        val f = Fixture(rules = listOf(block("b", PatternType.Domain, "example.com", member = null), allow("a", PatternType.Domain, "example.com")))
        for (url in listOf("https://example.com/", "https://www.example.com/x"))
            assertTrue(f.compare(url) != "LOOSER", url)
    }

    // ---- an allow on a more specific host against a path or query block of the parent ----

    @Test
    fun an_allow_on_a_subdomain_does_not_open_what_a_builtin_query_block_closes() {
        val f = Fixture(mode = FilterMode.Allowlist, imageSearch = true, rules = listOf(allow("a", PatternType.Domain, "www.google.com")))
        table("allow www.google.com vs image-search built-in", f, mapOf(
            "https://www.google.com/search?q=x&udm=2" to "same", "https://www.google.com/search?tbm=isch" to "same", "https://www.google.com/search?q=x" to "same",
            "https://www.google.com/" to "same", "https://news.google.com/" to "same"))
        // The allow is kept, with the overlap added to the block that should win: the child keeps Google search in Chrome.
        assertContains(f.compilation.policies.urlAllowlist, "www.google.com")
        assertContains(f.compilation.policies.urlBlocklist, "www.google.com/search?udm=2")
    }

    @Test
    fun the_same_in_time_up_with_an_always_allowed_subdomain() {
        val f = Fixture(timeUp = true, imageSearch = true, rules = listOf(allow("a", PatternType.Domain, "www.google.com", always = true)))
        table("time up: always-allowed www.google.com vs image-search built-in", f, mapOf(
            "https://www.google.com/search?q=x&udm=2" to "same", "https://www.google.com/search?q=x" to "same", "https://www.google.com/" to "same"))
        assertContains(f.compilation.policies.urlAllowlist, "www.google.com")
    }

    @Test
    fun a_path_block_on_the_parent_and_a_domain_allow_on_a_subdomain() {
        val f = Fixture(rules = listOf(block("b", PatternType.Prefix, "example.com/x"), allow("a", PatternType.Domain, "a.example.com")))
        table("prefix block on the parent, domain allow on a subdomain", f, mapOf(
            "https://a.example.com/x" to "same", "https://a.example.com/x/y" to "same", "https://a.example.com/other" to "same", "https://example.com/x" to "same", "https://b.example.com/x" to "same"))
    }

    @Test
    fun a_member_block_on_a_subdomain_and_a_global_path_allow_on_the_parent() {
        val f = Fixture(rules = listOf(block("b", PatternType.Domain, "a.example.com"), allow("a", PatternType.Prefix, "example.com/x/", member = null)))
        table("member subdomain block, global path allow", f, mapOf("https://a.example.com/x/y" to "same", "https://example.com/x/y" to "same", "https://b.example.com/x/y" to "same"))
    }

    // ---- YouTube ----

    @Test
    fun youtube_off_blocks_the_hosts_except_the_sign_in_host() {
        val f = Fixture(youTube = YouTubeMode.Off)
        table("youtube off", f, mapOf("https://www.youtube.com/watch?v=1" to "same", "https://youtu.be/x" to "same", "https://www.youtube-nocookie.com/embed/x" to "same",
            "https://accounts.youtube.com/accounts/SetSID" to "same", "https://example.com/" to "same"))
    }

    @Test
    fun youtube_channel_allowlist_mode_blocks_the_hosts_in_chrome_which_is_stricter_than_the_engine() {
        val f = Fixture(youTube = YouTubeMode.Allowlist)
        table("youtube channels mode", f, mapOf("https://www.youtube.com/watch?v=1" to "stricter", "https://accounts.youtube.com/x" to "same"))
        assertTrue(f.compilation.findings.any { it.reason == ChromeFindingReason.YouTubeChannelAllowlistBlocksHosts && it.enforcement == ChromeEnforcement.Stricter })
    }

    @Test
    fun youtube_restricted_in_allowlist_mode_keeps_the_hosts_open() {
        val f = Fixture(mode = FilterMode.Allowlist, youTube = YouTubeMode.Restricted)
        table("youtube restricted + allowlist", f, mapOf("https://www.youtube.com/watch?v=1" to "same", "https://youtu.be/x" to "same", "https://example.com/" to "same"))
    }

    @Test
    fun a_url_rule_on_a_youtube_host_is_ignored_by_the_engine_and_therefore_not_written() {
        val f = Fixture(youTube = YouTubeMode.Restricted, rules = listOf(block("r", PatternType.Domain, "youtube.com"), block("s", PatternType.Prefix, "m.youtube.com/shorts")))
        assertTrue(f.compilation.policies.urlBlocklist.isEmpty())
        assertEquals(ChromeFindingReason.UrlRuleOnYouTubeHostIgnoredByEngine, f.finding("r").reason)
        table("url rule on a youtube host", f, mapOf("https://www.youtube.com/watch?v=1" to "same", "https://m.youtube.com/shorts/x" to "same"))
    }

    // ---- time-up ----

    @Test
    fun time_up_blocks_everything_except_the_always_allowed_and_built_in_blocks_still_win() {
        val f = Fixture(
            timeUp = true, imageSearch = true,
            rules = listOf(allow("school", PatternType.Domain, "school.example", always = true), allow("g", PatternType.Domain, "google.com", always = true),
                allow("plain", PatternType.Domain, "plain.example"), block("blocked", PatternType.Domain, "bad.example")),
        )
        table("time up", f, mapOf(
            "https://school.example/" to "same", "https://www.school.example/x" to "same", "https://plain.example/" to "same", "https://example.org/" to "same",
            "https://bad.example/" to "same", "https://www.google.com/" to "same", "https://www.google.com/search?udm=2" to "same", "https://www.google.com/search?q=x" to "same"))
        assertEquals(listOf("school.example", "google.com"), f.compilation.policies.urlAllowlist)
        assertContains(f.compilation.policies.urlBlocklist, "*")
        assertFalse("bad.example" in f.compilation.policies.urlBlocklist, "rules are not part of the time-up state")
    }

    @Test
    fun time_up_blocks_youtube_unless_always_allowed() {
        val f = Fixture(timeUp = true, youTube = YouTubeMode.Unrestricted)
        table("time up youtube", f, mapOf("https://www.youtube.com/" to "same", "https://accounts.youtube.com/" to "same"))
    }

    // ---- limits ----

    @Test
    fun entries_beyond_the_limit_are_reported_never_dropped_silently() {
        val domains = (1..1500).map { "site$it.example" }
        val f = Fixture(categories = mapOf("big" to domains), categoryActions = mapOf("big" to RuleAction.Block), rules = listOf(block("first", PatternType.Domain, "important.example")))
        val p = f.compilation.policies
        assertEquals(ChromePolicyCompiler.MAX_ENTRIES_PER_LIST, p.urlBlocklist.size)
        assertEquals("important.example", p.urlBlocklist.first(), "explicit rules come before categories")
        val dropped = f.compilation.findings.filter { it.reason == ChromeFindingReason.OverEntryLimit }
        assertEquals(1500 + 1 - ChromePolicyCompiler.MAX_ENTRIES_PER_LIST, dropped.size)
        assertTrue(dropped.all { it.enforcement == ChromeEnforcement.NotEnforceable && it.filters.isEmpty() })
        assertEquals(dropped.size, f.compilation.unenforcedBlocks.count { it.reason == ChromeFindingReason.OverEntryLimit })
        // The written ones plus the reported ones are all of them.
        val written = f.compilation.findings.count { it.origin != RuleOrigin.Mode && it.filters.isNotEmpty() }
        assertEquals(1501, written + dropped.size)
    }

    @Test
    fun the_allowlist_mode_filter_survives_the_limit() {
        val f = Fixture(mode = FilterMode.Allowlist, categories = mapOf("big" to (1..1200).map { "ok$it.example" }), categoryActions = mapOf("big" to RuleAction.Allow))
        assertEquals("*", f.compilation.policies.urlBlocklist.first())
        assertEquals(ChromePolicyCompiler.MAX_ENTRIES_PER_LIST, f.compilation.policies.urlAllowlist.size)
        val over = f.compilation.findings.filter { it.reason == ChromeFindingReason.OverEntryLimit && it.action == RuleAction.Allow }
        assertTrue(over.size >= 200, "at least the 200 domains that did not fit are reported")
        assertTrue(over.all { it.enforcement == ChromeEnforcement.Stricter }, "an allow that does not fit only makes Chrome stricter")
        // Every URL the engine blocks is still blocked in Chrome.
        assertTrue(f.chromeBlocks("https://ok1200.example/"))
        assertFalse(f.chromeBlocks("https://ok5.example/"))
    }

    // ---- the other policies ----

    @Test
    fun the_other_policies_are_set_for_a_restricted_member() {
        val child = Fixture(role = Role.Child, youTube = YouTubeMode.Restricted).compilation.policies.toRestrictions()
        assertEquals(1, child["IncognitoModeAvailability"])
        assertEquals("off", child["DnsOverHttpsMode"])
        assertEquals(false, child["EncryptedClientHelloEnabled"])
        assertEquals(true, child["ForceGoogleSafeSearch"])
        assertEquals(2, child["ForceYouTubeRestrict"])
        assertNull(child["BrowserSignin"], "BrowserSignin is an open decision")
        assertEquals(listOf<String>(), child["URLBlocklist"])
        assertEquals(1, Fixture(role = Role.Teen, youTube = YouTubeMode.Restricted).compilation.policies.toRestrictions()["ForceYouTubeRestrict"])
        assertEquals(0, Fixture(role = Role.Child, youTube = YouTubeMode.Unrestricted).compilation.policies.toRestrictions()["ForceYouTubeRestrict"])
    }

    @Test
    fun an_unrestricted_member_and_the_baseline_get_no_policy() {
        val f = Fixture(mode = FilterMode.Unrestricted)
        assertTrue(f.compilation.policies.toRestrictions().isEmpty())
        assertTrue(f.compilation.findings.isEmpty())
    }

    @Test
    fun the_output_is_deterministic() {
        val rules = listOf(block("a", PatternType.Domain, "b.example"), block("b", PatternType.Prefix, "a.example/x"), allow("c", PatternType.Domain, "c.example"))
        val one = Fixture(mode = FilterMode.Allowlist, rules = rules).compilation
        val two = Fixture(mode = FilterMode.Allowlist, rules = rules).compilation
        assertEquals(one.policies, two.policies)
        assertEquals(one.findings, two.findings)
    }
}
