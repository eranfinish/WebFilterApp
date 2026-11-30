package com.webfilter.core.chrome

import com.webfilter.core.urls.UrlNormalizer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The model of Chrome's filters: what the spikes proved is asserted as such; the pessimism is asserted as a property. */
class ChromeUrlFilterModelTest {
    private val urls = UrlNormalizer()
    private fun f(text: String) = ChromeUrlFilter.parse(text) ?: error(text)
    private fun blocked(blocks: List<String>, allows: List<String>, url: String, prefix: Boolean = true, caseSensitive: Boolean = false) =
        ChromeUrlFilterModel(blocks.map(::f), allows.map(::f), prefix, caseSensitive).evaluate(urls.tryNormalize(url)!!).blocked

    @Test
    fun text_and_parse_round_trip() {
        for (t in listOf("*", "example.com", ".example.com", "example.com/a/b", "example.com:8080", "google.com/search?udm=2", "a.b.example.com/x?k=v&j=w", "1.2.3.4", "[::1]/p", "duckduckgo.com/?ia=images"))
            assertEquals(t, f(t).text())
        assertNull(ChromeUrlFilter.parse("https://example.com"), "no scheme in our filters")
        assertEquals("example.com/?a=b", ChromeUrlFilter(host = "example.com", query = listOf("a=b")).text(), "a query needs a path")
    }

    // ---- proved by A0.3 / A0.3b ----

    @Test
    fun spike_A_star_blocks_and_a_host_allow_beats_it() {
        assertTrue(blocked(listOf("*"), listOf("example.org"), "https://example.com/"))
        assertFalse(blocked(listOf("*"), listOf("example.org"), "https://example.org/x"))
    }

    @Test
    fun spike_B_a_path_allow_beats_a_host_block() {
        val blocks = listOf("example.com")
        val allows = listOf("example.com/path.html")
        assertTrue(blocked(blocks, allows, "https://example.com/index.html"))
        assertFalse(blocked(blocks, allows, "https://example.com/path.html"))
    }

    @Test
    fun spike_D_the_same_filter_in_both_lists_is_allowed() {
        assertFalse(blocked(listOf("example.com/x"), listOf("example.com/x"), "https://example.com/x"))
    }

    @Test
    fun spike_W_a_host_filter_also_matches_its_subdomains() {
        assertTrue(blocked(listOf("example.com"), emptyList(), "https://www.example.com/"))
        assertFalse(blocked(listOf(".example.com"), emptyList(), "https://www.example.com/"), "a leading dot is the host only")
        assertTrue(blocked(listOf(".example.com"), emptyList(), "https://example.com/"))
    }

    @Test
    fun spike_port_scope_and_query_pairs() {
        assertTrue(blocked(listOf("10.0.2.2:8130"), emptyList(), "http://10.0.2.2:8130/x"))
        assertFalse(blocked(listOf("10.0.2.2:8130"), emptyList(), "http://10.0.2.2:8131/x"))
        val q = listOf("www.google.com/search?udm=2")
        assertTrue(blocked(q, emptyList(), "https://www.google.com/search?q=test&udm=2"))
        assertTrue(blocked(q, emptyList(), "https://www.google.com/search?udm=2&q=test"))
        assertFalse(blocked(q, emptyList(), "https://www.google.com/search?q=test"))
        assertFalse(blocked(q, emptyList(), "https://www.google.com/search?udm=21"), "udm=21 is not udm=2 (A0.3b Q4)")
    }

    // ---- assumptions, and what depends on them ----

    @Test
    fun path_semantics_are_an_assumption_and_the_model_can_vary_them() {
        val b = listOf("example.com/learn")
        assertTrue(blocked(b, emptyList(), "https://example.com/learnmore"), "plain prefix (assumed)")
        assertFalse(blocked(b, emptyList(), "https://example.com/learnmore", prefix = false), "exact-only reading")
        assertFalse(blocked(b, emptyList(), "https://example.com/learn/x", prefix = false), "exact-only reading misses the subtree")
        assertTrue(blocked(b, emptyList(), "https://example.com/LEARN"), "case-insensitive (assumed)")
        assertFalse(blocked(b, emptyList(), "https://example.com/LEARN", caseSensitive = true))
    }

    @Test
    fun a_block_beats_an_allow_only_when_it_is_more_specific_in_no_dimension_less() {
        // Block: longer host, shorter path. Chromium's order would pick one; the model cannot tell which, so the allow wins.
        assertFalse(blocked(listOf("a.example.com"), listOf("example.com/x"), "https://a.example.com/x"))
        // Block: same host, longer path: the block wins.
        assertTrue(blocked(listOf("example.com/x/private"), listOf("example.com/x"), "https://example.com/x/private/y"))
        // Exact-host allow beats a subdomain-matching block of the same host.
        assertFalse(blocked(listOf("example.com"), listOf(".example.com"), "https://example.com/"))
        assertTrue(blocked(listOf("example.com"), listOf(".example.com"), "https://www.example.com/"))
        // More query pairs beat fewer.
        assertTrue(blocked(listOf("example.com/s?a=1&b=2"), listOf("example.com/s?a=1"), "https://example.com/s?a=1&b=2"))
    }
}
