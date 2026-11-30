package com.webfilter.agent

import com.webfilter.agent.TestBundles.DEVICE
import com.webfilter.agent.TestBundles.NOA
import com.webfilter.agent.TestBundles.STRANGER
import com.webfilter.agent.TestBundles.YOAV
import com.webfilter.agent.TestBundles.rule
import com.webfilter.agent.child.ChildPolicyBuilder
import com.webfilter.agent.child.ChildPolicyEngine
import com.webfilter.agent.chrome.ChromePolicies
import com.webfilter.agent.chrome.FailClosedChromePolicy
import com.webfilter.agent.chrome.PlaceholderChromePolicySource
import com.webfilter.core.dto.AccountDto
import com.webfilter.core.dto.MemberCategoryDto
import com.webfilter.core.dto.RuntimeDto
import com.webfilter.core.dto.SnapshotDto
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChromePolicyTest {
    private val now = Instant.parse("2026-11-30T12:00:00Z")
    private val source = PlaceholderChromePolicySource(TestBundles.urls())

    private fun engine(snap: SnapshotDto, account: String) = ChildPolicyEngine(ChildPolicyBuilder.build(snap, DEVICE, account), TestBundles.idn)
    private fun compile(snap: SnapshotDto, account: String) = source.compileWithNotes(engine(snap, account), now)

    @Suppress("UNCHECKED_CAST")
    private fun list(r: PlaceholderChromePolicySource.Result, name: String): List<String>? = r.policies[name] as List<String>?

    private fun assertFixed(r: PlaceholderChromePolicySource.Result) {
        assertEquals("off", r.policies["DnsOverHttpsMode"])
        assertEquals(false, r.policies["EncryptedClientHelloEnabled"])
        assertEquals(1, r.policies["IncognitoModeAvailability"])
    }

    @Test fun fixedPoliciesAreInEveryMap() {
        val snaps = listOf(TestBundles.snapshot())
        for (account in listOf(NOA, YOAV, STRANGER, "android-user:77")) assertFixed(compile(snaps.single(), account))
        assertFixed(PlaceholderChromePolicySource.Result(FailClosedChromePolicy.map(), emptyList()))
    }

    @Test fun blocklistMemberGetsDomainBlockRulesAndBlockedCategories() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(
                rules = listOf(rule("g", null, "global.com", "block"), rule("n", "noa", "noa.com", "block"), rule("y", "yoav", "yoav.com", "block")),
                categories = mapOf("social" to listOf("tiktok.com", "instagram.com")),
                memberCategories = listOf(MemberCategoryDto("noa", "social", "block")),
            ),
        )
        val r = compile(snap, NOA)
        assertEquals(setOf("global.com", "noa.com", "tiktok.com", "instagram.com"), list(r, "URLBlocklist")!!.toSet())
        assertNull(list(r, "URLAllowlist"), "nothing to open when nothing to override")
    }

    @Test fun anApprovedRequestIsAnAllowRuleAndReachesChromeAsAnAllowlistEntry() {
        val blockedByCategory = TestBundles.bundle(
            categories = mapOf("social" to listOf("tiktok.com")),
            memberCategories = listOf(MemberCategoryDto("noa", "social", "block")),
        )
        val before = compile(TestBundles.snapshot(blockedByCategory), NOA)
        assertTrue("tiktok.com" in list(before, "URLBlocklist")!!)
        assertNull(list(before, "URLAllowlist"))
        // the hub's answer to the request: an allow rule in the next snapshot
        val approved = blockedByCategory.copy(version = 6, rules = listOf(rule("req-1", "noa", "tiktok.com", "allow")))
        val after = compile(TestBundles.snapshot(approved), NOA)
        assertEquals(listOf("tiktok.com"), list(after, "URLAllowlist"))
    }

    @Test fun anExpiredRuleIsNotInTheListsAndAFutureOneIs() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(
                rules = listOf(
                    rule("old", "noa", "old.com", "block", expiresAt = "2026-11-30T11:00:00Z"),
                    rule("new", "noa", "new.com", "block", expiresAt = "2026-11-30T13:00:00Z"),
                ),
            ),
        )
        assertEquals(listOf("new.com"), list(compile(snap, NOA), "URLBlocklist"))
        val e = engine(snap, NOA)
        assertEquals(Instant.parse("2026-11-30T13:00:00Z"), e.nextChange(now))
        assertNull(e.nextChange(Instant.parse("2026-11-30T14:00:00Z")))
    }

    @Test fun allowlistMemberBlocksEverythingExceptAllowedDomainsAndCategories() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(
                rules = listOf(rule("a", "yoav", "school.org", "allow"), rule("b", "yoav", "bad.com", "block")),
                categories = mapOf("educational" to listOf("khan.org")),
                memberCategories = listOf(MemberCategoryDto("yoav", "educational", "allow")),
            ),
        )
        val r = compile(snap, YOAV)
        assertEquals(listOf("*"), list(r, "URLBlocklist"))
        assertEquals(setOf("school.org", "khan.org"), list(r, "URLAllowlist")!!.toSet())
    }

    @Test fun anUnlinkedAccountBlocksEverythingExceptTheGlobalAlwaysAllowedDomains() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(
                rules = listOf(
                    rule("always", null, "school.edu", "allow", always = true),
                    rule("plain", null, "other.com", "allow"),
                    rule("blk", null, "x.com", "block", always = true),
                    rule("rx", null, "^https://r\\.com/", "allow", type = "regex", always = true),
                ),
            ),
        )
        val r = compile(snap, STRANGER)
        assertEquals(listOf("*"), list(r, "URLBlocklist"))
        assertEquals(listOf("school.edu"), list(r, "URLAllowlist"))
        assertTrue(r.notes.any { "rx" in it })
    }

    @Test fun anUnrestrictedMemberOnlyGetsTheBaselineAdultBlock() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(
                members = listOf(TestBundles.member("dana", "unrestricted", "adult")),
                accounts = listOf(AccountDto("android-user:15", "d", "dana", false)),
                categories = mapOf("adult" to listOf("bad.example")),
                rules = listOf(rule("n", "dana", "blocked-for-nobody.com", "block")),
            ),
        )
        assertEquals(listOf("bad.example"), list(compile(snap, "android-user:15"), "URLBlocklist"))
    }

    @Test fun aPausedMemberHasNoUrlLists() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(rules = listOf(rule("n", "noa", "noa.com", "block"))),
            runtime = mapOf("noa" to RuntimeDto(pausedUntil = "2026-11-30T12:30:00Z")),
        )
        val r = compile(snap, NOA)
        assertNull(list(r, "URLBlocklist"))
        assertFixed(r)
        assertEquals(Instant.parse("2026-11-30T12:30:00Z"), engine(snap, NOA).nextChange(now))
    }

    @Test fun onlyDomainRulesAreMappedAndTheRestIsReportedNotSilentlyDropped() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(
                rules = listOf(
                    rule("w", "noa", "*.example.com", "block", type = "wildcard"),
                    rule("p", "noa", "example.com/path", "block", type = "prefix"),
                    rule("d", "noa", "ok.com", "block"),
                ),
            ),
        )
        val r = compile(snap, NOA)
        assertEquals(setOf("ok.com", "example.com/path"), list(r, "URLBlocklist")!!.toSet())
        assertEquals(1, r.notes.count { "not mapped" in it }, "only the wildcard")
    }

    // The two rule shapes the hub's Approve writes for a url request (WebFilter.Core Engine/HubCore.cs): a whole site is a
    // Domain allow rule named by the request's target key (host without "www."); one page is a Prefix allow rule "host/path".
    // Both carry the member and, when the parent chose a duration, an expiry; ids are "req-N".

    private val blockedBySocial = TestBundles.bundle(
        categories = mapOf("social" to listOf("tiktok.com", "example.com")),
        memberCategories = listOf(MemberCategoryDto("noa", "social", "block")),
    )

    @Test fun aWholeSiteApprovalAsTheHubWritesItOpensTheSiteAndItsWwwHost() {
        val approved = blockedBySocial.copy(version = 6, rules = listOf(rule("req-1", "noa", "example.com", "allow", type = "domain", expiresAt = "2026-11-30T13:00:00Z")))
        val r = compile(TestBundles.snapshot(approved), NOA)
        assertEquals(listOf("example.com"), list(r, "URLAllowlist"))
        assertTrue("example.com" in list(r, "URLBlocklist")!!, "the category block stays; the allow entry is the more specific answer")
        // the engine agrees that the approval opens www.example.com (a Domain rule covers subdomains)
        val e = engine(TestBundles.snapshot(approved), NOA)
        assertTrue(e.explainUrl("https://www.example.com/x", now).isAllowed)
    }

    @Test fun aSinglePageApprovalAsTheHubWritesItBecomesAHostAndPathAllowEntry() {
        val approved = blockedBySocial.copy(version = 6, rules = listOf(rule("req-2", "noa", "example.com/videos/42", "allow", type = "prefix")))
        val r = compile(TestBundles.snapshot(approved), NOA)
        assertEquals(listOf("example.com/videos/42"), list(r, "URLAllowlist"))
        assertTrue(r.notes.none { "not mapped" in it })
    }

    @Test fun aPageApprovalWithAQueryIsReportedNotInvented() {
        val approved = blockedBySocial.copy(rules = listOf(rule("req-3", "noa", "example.com/watch?v=1", "allow", type = "prefix")))
        val r = compile(TestBundles.snapshot(approved), NOA)
        assertNull(list(r, "URLAllowlist"))
        assertTrue(r.notes.any { "req-3" in it })
    }

    @Test fun internationalNamesAreWrittenAsPunycode() {
        val snap = TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("i", "noa", "בדיקה.example", "block"))))
        val host = list(compile(snap, NOA), "URLBlocklist")!!.single()
        assertTrue(host.startsWith("xn--") && host.endsWith(".example"), host)
    }

    @Test fun theThousandEntryCeilingKeepsTheStarAndSaysSo() {
        val allows = (1..1200).map { rule("a$it", "yoav", "site$it.com", "allow") }
        val r = compile(TestBundles.snapshot(TestBundles.bundle(rules = allows)), YOAV)
        assertEquals(listOf("*"), list(r, "URLBlocklist"))
        assertEquals(1000, list(r, "URLAllowlist")!!.size)
        assertTrue(r.notes.any { "1200 entries" in it })
        val blocks = (1..1200).map { rule("b$it", "noa", "bad$it.com", "block") }
        val b = compile(TestBundles.snapshot(TestBundles.bundle(rules = blocks)), NOA)
        assertEquals(1000, list(b, "URLBlocklist")!!.size)
    }

    @Test fun normalizeTurnsListsIntoStringArraysAndRefusesWhatChromeCannotTake() {
        val out = ChromePolicies.normalize(mapOf("a" to listOf("x", "y"), "b" to 1, "c" to false, "d" to "off"))
        assertEquals(listOf("x", "y"), (out["a"] as Array<*>).toList())
        assertEquals(1, out["b"])
        assertFailsWith<IllegalArgumentException> { ChromePolicies.normalize(mapOf("e" to 1.5)) }
        assertFailsWith<IllegalArgumentException> { ChromePolicies.normalize(mapOf("e" to listOf(1, 2))) }
    }

    @Test fun failClosedBlocksEverything() {
        val m = FailClosedChromePolicy.map()
        assertEquals(listOf("*"), m["URLBlocklist"])
        assertFalse(m.containsKey("URLAllowlist"))
        assertEquals(1, m["IncognitoModeAvailability"])
    }
}
