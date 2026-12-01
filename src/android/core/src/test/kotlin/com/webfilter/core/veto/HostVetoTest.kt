package com.webfilter.core.veto

import com.webfilter.core.chrome.Fixture
import com.webfilter.core.chrome.NOW
import com.webfilter.core.chrome.allow
import com.webfilter.core.chrome.block
import com.webfilter.core.model.FilterMode
import com.webfilter.core.model.PatternType
import com.webfilter.core.model.RuleAction
import com.webfilter.core.model.YouTubeMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostVetoTest {
    private fun veto(f: Fixture, options: HostVetoOptions = HostVetoOptions()) = HostVeto.compile(f.config, "kid", NOW, options, f.urls)

    private fun HostVeto.blocks(name: String?) = check(name).block
    private fun HostVeto.reason(name: String?) = check(name).reason

    // ---- no name ----

    @Test
    fun a_connection_without_a_name_is_blocked_by_default_and_the_policy_is_configurable() {
        val v = veto(Fixture())
        assertEquals(VetoReason.NoName, v.reason(null))
        assertTrue(v.blocks(null))
        assertTrue(v.blocks(""))
        assertTrue(v.blocks("   "))
        val open = veto(Fixture(), HostVetoOptions(noName = NoNamePolicy.Allow))
        assertFalse(open.blocks(null))
        assertFalse(open.blocks(""))
        assertEquals(VetoReason.NoName, open.reason(null))
    }

    @Test
    fun a_name_that_is_not_a_host_counts_as_no_name() {
        val v = veto(Fixture())
        for (bad in listOf("exa mple.com", "[::1", "host:port", "exa%mple.com", ".")) {
            assertTrue(v.blocks(bad), bad)
            assertEquals(VetoReason.InvalidName, v.reason(bad), bad)
        }
        assertFalse(veto(Fixture(), HostVetoOptions(noName = NoNamePolicy.Allow)).blocks("exa mple.com"))
    }

    // ---- DoH / DoT providers ----

    @Test
    fun known_dns_providers_are_vetoed_with_their_subdomains() {
        val v = veto(Fixture())
        for (name in listOf("dns.google", "x.dns.google", "cloudflare-dns.com", "mozilla.cloudflare-dns.com", "one.one.one.one", "dns.quad9.net", "doh.opendns.com", "dns.nextdns.io", "abc.dns.nextdns.io")) {
            assertEquals(VetoReason.KnownDnsProvider, v.reason(name), name)
            assertTrue(v.blocks(name))
        }
        assertFalse(v.blocks("google.com"))
        assertFalse(v.blocks("notdns.google.example"))
        assertFalse(v.blocks("evildns.google"), "a label boundary is required")
    }

    @Test
    fun the_devices_own_dns_host_is_exempt_although_its_parent_is_listed() {
        val v = veto(Fixture())
        assertTrue(v.blocks("cloudflare-dns.com"))
        assertTrue(v.blocks("other.cloudflare-dns.com"))
        assertEquals(VetoReason.DeviceDnsHost, v.reason("family.cloudflare-dns.com"))
        assertFalse(v.blocks("family.cloudflare-dns.com"))
        assertFalse(v.blocks("FAMILY.Cloudflare-DNS.com."), "case and a trailing dot do not matter")
        assertFalse(v.blocks("family.cloudflare-dns.com:443"))
        // The exemption also beats a parent's own rule on that host, and a custom device host replaces it.
        val blocked = veto(Fixture(rules = listOf(block("r", PatternType.Domain, "family.cloudflare-dns.com"))))
        assertFalse(blocked.blocks("family.cloudflare-dns.com"))
        val custom = veto(Fixture(), HostVetoOptions(deviceDnsHost = "dns.example.net", dnsProviders = setOf("example.net")))
        assertFalse(custom.blocks("dns.example.net"))
        assertTrue(custom.blocks("x.example.net"))
        assertTrue(custom.blocks("family.cloudflare-dns.com".replace("cloudflare-dns.com", "example.net")))
    }

    @Test
    fun the_provider_list_can_be_replaced() {
        val v = veto(Fixture(), HostVetoOptions(dnsProviders = emptySet()))
        assertFalse(v.blocks("dns.google"))
    }

    // ---- rules at host level ----

    @Test
    fun a_domain_rule_vetoes_the_host_and_its_subdomains() {
        val v = veto(Fixture(rules = listOf(block("r", PatternType.Domain, "example.com"))))
        assertEquals(VetoReason.BlockedHost, v.reason("example.com"))
        assertTrue(v.blocks("www.example.com"))
        assertTrue(v.blocks("A.B.Example.com."))
        assertTrue(v.blocks("example.com:8080"))
        assertFalse(v.blocks("example.org"))
        assertFalse(v.blocks("notexample.com"))
    }

    @Test
    fun a_wildcard_rule_vetoes_subdomains_only() {
        val v = veto(Fixture(rules = listOf(block("r", PatternType.Wildcard, "*.example.com"))))
        assertTrue(v.blocks("a.example.com"))
        assertFalse(v.blocks("example.com"))
    }

    @Test
    fun category_blocks_and_host_level_builtins_are_vetoed() {
        val f = Fixture(categories = mapOf("social" to listOf("instagram.com")), categoryActions = mapOf("social" to RuleAction.Block), imageSearch = true)
        val v = veto(f)
        assertTrue(v.blocks("www.instagram.com"))
        assertTrue(v.blocks("lens.google.com"), "a built-in domain block")
        assertFalse(v.blocks("www.google.com"), "its image search is a path rule")
        assertFalse(v.blocks("www.bing.com"), "bing.com/images is a path rule")
    }

    @Test
    fun path_and_regex_rules_are_left_to_chrome() {
        val v = veto(Fixture(rules = listOf(
            block("p", PatternType.Prefix, "reddit.com/r/learn"), block("x", PatternType.Regex, "^https?://[^/]+/.*porn"), block("slash", PatternType.Prefix, "host.example/"))))
        assertFalse(v.blocks("reddit.com"))
        assertFalse(v.blocks("x.com"))
        assertTrue(v.blocks("host.example"), "a prefix rule with the path / is a host rule")
    }

    @Test
    fun a_more_specific_allow_keeps_its_host_open() {
        val v = veto(Fixture(rules = listOf(block("b", PatternType.Domain, "example.com"), allow("a", PatternType.Domain, "school.example.com"))))
        assertFalse(v.blocks("school.example.com"))
        assertFalse(v.blocks("x.school.example.com"))
        assertTrue(v.blocks("other.example.com"))
    }

    @Test
    fun a_path_allow_keeps_the_host_open_but_a_regex_allow_does_not() {
        val withPath = veto(Fixture(rules = listOf(block("b", PatternType.Domain, "example.com"), allow("a", PatternType.Prefix, "example.com/school"))))
        assertFalse(withPath.blocks("example.com"), "or the path allow could never be reached")
        assertFalse(withPath.blocks("www.example.com"))
        val global = veto(Fixture(rules = listOf(block("b", PatternType.Domain, "example.com"), allow("a", PatternType.Prefix, "example.com/school", member = null))))
        assertFalse(global.blocks("example.com"))
        val regex = veto(Fixture(rules = listOf(block("b", PatternType.Domain, "example.com"), allow("a", PatternType.Regex, "^https://example\\.com/school"))))
        assertTrue(regex.blocks("example.com"), "stricter: a regex allow does not lift a host veto")
        val other = veto(Fixture(rules = listOf(block("b", PatternType.Domain, "example.com"), allow("a", PatternType.Prefix, "example.org/school"))))
        assertTrue(other.blocks("example.com"))
    }

    @Test
    fun the_allowlist_mode_default_is_not_a_veto_but_an_explicit_block_is() {
        val f = Fixture(mode = FilterMode.Allowlist, rules = listOf(allow("a", PatternType.Domain, "example.com"), block("b", PatternType.Domain, "ads.example.com")))
        val v = veto(f)
        assertFalse(v.blocks("random.org"), "decided by the family DNS and Chrome, ANDROID-PLAN section 3")
        assertFalse(v.blocks("example.com"))
        assertTrue(v.blocks("ads.example.com"))
        assertTrue(v.blocks("x.ads.example.com"))
    }

    // ---- IP literals ----

    @Test
    fun an_ip_literal_name_follows_the_engines_ip_gate() {
        val v = veto(Fixture())
        for (name in listOf("1.2.3.4", "1.2.3.4:8080", "[::1]", "[2001:db8::1]:80", "2001:db8::1")) {
            assertEquals(VetoReason.IpLiteral, v.reason(name), name)
        }
        val allowed = veto(Fixture(rules = listOf(allow("a", PatternType.Domain, "1.2.3.4"))))
        assertFalse(allowed.blocks("1.2.3.4"))
        assertFalse(allowed.blocks("1.2.3.4:80"))
        assertTrue(allowed.blocks("1.2.3.5"))
    }

    @Test
    fun odd_ip_spellings_are_normalized_before_the_gate() {
        val v = veto(Fixture())
        assertEquals(VetoReason.IpLiteral, v.reason("0x7f.1"), "the engine reads 127.0.0.1")
        assertEquals(VetoReason.IpLiteral, v.reason("2130706433"))
    }

    // ---- YouTube ----

    @Test
    fun youtube_off_is_vetoed_except_the_sign_in_host() {
        val v = veto(Fixture(youTube = YouTubeMode.Off))
        for (name in listOf("youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be", "www.youtube-nocookie.com"))
            assertEquals(VetoReason.YouTubeOff, v.reason(name), name)
        assertFalse(v.blocks("accounts.youtube.com"))
        assertFalse(v.blocks("example.com"))
    }

    @Test
    fun other_youtube_modes_are_not_vetoed_and_url_rules_on_youtube_hosts_do_not_count() {
        for (mode in listOf(YouTubeMode.Restricted, YouTubeMode.Allowlist, YouTubeMode.Unrestricted)) {
            val v = veto(Fixture(youTube = mode, rules = listOf(block("r", PatternType.Domain, "youtube.com"))))
            assertFalse(v.blocks("www.youtube.com"), "$mode")
        }
    }

    // ---- who is not vetoed at all ----

    @Test
    fun an_unrestricted_member_is_never_vetoed() {
        val v = veto(Fixture(mode = FilterMode.Unrestricted))
        assertFalse(v.blocks(null))
        assertFalse(v.blocks("dns.google"))
        assertFalse(v.blocks("1.2.3.4"))
    }

    // ---- speed ----

    @Test
    fun a_big_policy_is_checked_quickly_and_most_names_never_reach_the_engine() {
        val f = Fixture(categories = mapOf("big" to (1..20_000).map { "site$it.example" }), categoryActions = mapOf("big" to RuleAction.Block))
        val v = veto(f)
        assertTrue(v.blocks("www.site777.example"))
        assertFalse(v.blocks("www.fine.example"))
        val names = (0 until 200_000).map { "www.fine$it.example.org" }
        val start = System.nanoTime()
        var blocked = 0
        for (n in names) if (v.check(n).block) blocked++
        val perCheckNanos = (System.nanoTime() - start) / names.size
        println("host veto: $perCheckNanos ns per allowed name (20,000 blocked domains)")
        assertEquals(0, blocked)
        assertTrue(perCheckNanos < 20_000, "a check took $perCheckNanos ns")
    }

    // ---- veto only adds blocks the engine makes ----

    @Test
    fun a_host_veto_always_matches_an_engine_block_of_the_root_url() {
        val f = Fixture(
            rules = listOf(block("a", PatternType.Domain, "example.com"), allow("b", PatternType.Domain, "ok.example.com"), block("c", PatternType.Wildcard, "*.wild.example"),
                block("d", PatternType.Prefix, "path.example/x"), block("e", PatternType.Regex, "^https://rx\\.example/")),
            categories = mapOf("c1" to listOf("cat.example")), categoryActions = mapOf("c1" to RuleAction.Block),
        )
        val v = veto(f)
        val names = listOf("example.com", "www.example.com", "ok.example.com", "z.ok.example.com", "wild.example", "a.wild.example", "path.example", "rx.example", "cat.example", "x.cat.example", "other.org")
        for (n in names) {
            val decision = v.check(n)
            if (decision.reason == VetoReason.BlockedHost) assertTrue(f.engineBlocks("https://$n/"), "$n is vetoed at host level, so the engine must block its root")
        }
        assertEquals(listOf("example.com", "www.example.com", "a.wild.example", "cat.example", "x.cat.example"), names.filter { v.check(it).block })
    }
}
