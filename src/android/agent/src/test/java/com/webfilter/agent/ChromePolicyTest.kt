package com.webfilter.agent

import com.webfilter.agent.TestBundles.DEVICE
import com.webfilter.agent.TestBundles.NOA
import com.webfilter.agent.TestBundles.STRANGER
import com.webfilter.agent.TestBundles.YOAV
import com.webfilter.agent.TestBundles.rule
import com.webfilter.agent.child.ChildPolicyBuilder
import com.webfilter.agent.child.ChildPolicyEngine
import com.webfilter.agent.chrome.ChromeOutput
import com.webfilter.agent.chrome.ChromePolicies
import com.webfilter.agent.chrome.CompilerChromePolicySource
import com.webfilter.agent.chrome.FailClosedChromePolicy
import com.webfilter.core.chrome.ChromeEnforcement
import com.webfilter.core.dto.AccountDto
import com.webfilter.core.dto.DailyLimitDto
import com.webfilter.core.dto.MemberCategoryDto
import com.webfilter.core.dto.RuntimeDto
import com.webfilter.core.dto.SnapshotDto
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChromePolicyTest {
    private val now = Instant.parse("2026-11-30T12:00:00Z")
    private val source = CompilerChromePolicySource(TestBundles.urls())

    private fun engine(snap: SnapshotDto, account: String) = ChildPolicyEngine(ChildPolicyBuilder.build(snap, DEVICE, account), TestBundles.idn)
    private fun compile(snap: SnapshotDto, account: String) = source.compile(engine(snap, account), now)

    @Suppress("UNCHECKED_CAST")
    private fun list(r: ChromeOutput, name: String): List<String>? = r.policies[name] as List<String>?

    private fun assertFixed(r: ChromeOutput) {
        assertEquals("off", r.policies["DnsOverHttpsMode"])
        assertEquals(false, r.policies["EncryptedClientHelloEnabled"])
        assertEquals(1, r.policies["IncognitoModeAvailability"])
    }

    @Test fun fixedPoliciesAreInEveryMap() {
        val paused = TestBundles.snapshot(runtime = mapOf("noa" to RuntimeDto(pausedUntil = "2026-11-30T12:30:00Z")))
        for (snap in listOf(TestBundles.snapshot(), paused))
            for (account in listOf(NOA, YOAV, STRANGER, "android-user:77")) assertFixed(compile(snap, account))
        assertFixed(ChromeOutput(FailClosedChromePolicy.map()))
    }

    @Test fun blocklistMemberGetsTheirGlobalAndOwnBlocksAndBlockedCategoriesAndSafeSearch() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(
                rules = listOf(rule("g", null, "global.com", "block"), rule("n", "noa", "noa.com", "block"), rule("y", "yoav", "yoav.com", "block")),
                categories = mapOf("social" to listOf("tiktok.com", "instagram.com")),
                memberCategories = listOf(MemberCategoryDto("noa", "social", "block")),
            ),
        )
        val r = compile(snap, NOA)
        val block = list(r, "URLBlocklist")!!.toSet()
        for (d in listOf("global.com", "noa.com", "tiktok.com", "instagram.com")) assertTrue(d in block, "$d in $block")
        assertFalse("yoav.com" in block)
        assertEquals(true, r.policies["ForceGoogleSafeSearch"])
        assertFalse("tiktok.com" in list(r, "URLAllowlist")!!, "nothing to open when nothing overrides")
        assertTrue(r.unenforced.any { it.enforcement == ChromeEnforcement.NotEnforceable }, "the IP-literal gate is reported, not hidden")
    }

    @Test fun anApprovedRequestIsAnAllowRuleAndReachesChromeAsAnAllowlistEntry() {
        val blockedByCategory = TestBundles.bundle(
            categories = mapOf("social" to listOf("tiktok.com")),
            memberCategories = listOf(MemberCategoryDto("noa", "social", "block")),
        )
        val before = compile(TestBundles.snapshot(blockedByCategory), NOA)
        assertTrue("tiktok.com" in list(before, "URLBlocklist")!!)
        assertFalse("tiktok.com" in list(before, "URLAllowlist")!!)
        val approved = blockedByCategory.copy(version = 6, rules = listOf(rule("req-1", "noa", "tiktok.com", "allow")))
        val after = compile(TestBundles.snapshot(approved), NOA)
        assertTrue("tiktok.com" in list(after, "URLAllowlist")!!)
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
        val block = list(compile(snap, NOA), "URLBlocklist")!!
        assertTrue("new.com" in block); assertFalse("old.com" in block)
        val e = engine(snap, NOA)
        assertEquals(Instant.parse("2026-11-30T13:00:00Z"), e.nextChange(now))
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
        assertTrue("*" in list(r, "URLBlocklist")!!)
        val allow = list(r, "URLAllowlist")!!.toSet()
        assertTrue("school.org" in allow && "khan.org" in allow, "$allow")
    }

    @Test fun anUnlinkedAccountBlocksEverythingExceptTheGlobalAlwaysAllowedDomains() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(
                rules = listOf(
                    rule("always", null, "school.edu", "allow", always = true),
                    rule("plain", null, "other.com", "allow"),
                    rule("blk", null, "x.com", "block", always = true),
                ),
            ),
        )
        val r = compile(snap, STRANGER)
        assertTrue("*" in list(r, "URLBlocklist")!!)
        val allow = list(r, "URLAllowlist")!!
        assertTrue("school.edu" in allow); assertFalse("other.com" in allow)
    }

    @Test fun anUnrestrictedMemberOnlyGetsTheBaselineAdultBlockAndNoSafeSearch() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(
                members = listOf(TestBundles.member("dana", "unrestricted", "adult")),
                accounts = listOf(AccountDto("android-user:15", "d", "dana", false)),
                categories = mapOf("adult" to listOf("bad.example")),
                rules = listOf(rule("n", "dana", "blocked-for-nobody.com", "block")),
            ),
        )
        val r = compile(snap, "android-user:15")
        assertEquals(listOf("bad.example"), list(r, "URLBlocklist"))
        assertFalse(r.policies.containsKey("ForceGoogleSafeSearch"))
        assertFixed(r)
    }

    @Test fun aPausedMemberHasTheFixedPoliciesOnly() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(rules = listOf(rule("n", "noa", "noa.com", "block"))),
            runtime = mapOf("noa" to RuntimeDto(pausedUntil = "2026-11-30T12:30:00Z")),
        )
        val r = compile(snap, NOA)
        assertEquals(ChromePolicies.FIXED, r.policies)
        assertEquals(Instant.parse("2026-11-30T12:30:00Z"), engine(snap, NOA).nextChange(now))
        // after the pause the rules are back
        val later = source.compile(engine(snap, NOA), Instant.parse("2026-11-30T12:31:00Z"))
        assertTrue("noa.com" in list(later, "URLBlocklist")!!)
    }

    @Test fun aRegexBlockIsReportedAsNotEnforceableByIdAndNeverByItsPattern() {
        val snap = TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("rx-1", "noa", "^https://secret-pattern\\.example/", "block", type = "regex"))))
        val r = compile(snap, NOA)
        val hit = r.unenforced.single { it.id == "rx-1" }
        assertEquals(ChromeEnforcement.NotEnforceable, hit.enforcement)
        assertTrue(r.unenforced.none { "secret-pattern" in it.id })
    }

    @Test fun aPathRuleBecomesAHostAndPathFilter() {
        val snap = TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("p", "noa", "example.com/private", "block", type = "prefix"))))
        assertTrue(list(compile(snap, NOA), "URLBlocklist")!!.any { it.startsWith("example.com/private") })
    }

    // The two rule shapes the hub's Approve writes for a url request (WebFilter.Core Engine/HubCore.cs): a whole site is a
    // Domain allow rule named by the request's target key; one page is a Prefix allow rule "host/path".

    private val blockedBySocial = TestBundles.bundle(
        categories = mapOf("social" to listOf("tiktok.com", "example.com")),
        memberCategories = listOf(MemberCategoryDto("noa", "social", "block")),
    )

    @Test fun aWholeSiteApprovalAsTheHubWritesItOpensTheSite() {
        val approved = blockedBySocial.copy(version = 6, rules = listOf(rule("req-1", "noa", "example.com", "allow", type = "domain", expiresAt = "2026-11-30T13:00:00Z")))
        val r = compile(TestBundles.snapshot(approved), NOA)
        assertTrue("example.com" in list(r, "URLAllowlist")!!)
        assertTrue(engine(TestBundles.snapshot(approved), NOA).explainUrl("https://www.example.com/x", now).isAllowed)
    }

    @Test fun aSinglePageApprovalAsTheHubWritesItBecomesAHostAndPathAllowEntry() {
        val approved = blockedBySocial.copy(version = 6, rules = listOf(rule("req-2", "noa", "example.com/videos/42", "allow", type = "prefix")))
        val allow = list(compile(TestBundles.snapshot(approved), NOA), "URLAllowlist")!!
        assertTrue(allow.any { it.startsWith("example.com/videos/42") }, "$allow")
    }

    @Test fun internationalNamesAreWrittenAsPunycode() {
        val snap = TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("i", "noa", "בדיקה.example", "block"))))
        assertTrue(list(compile(snap, NOA), "URLBlocklist")!!.any { it.startsWith("xn--") && it.endsWith(".example") })
    }

    @Test fun timeUpBlocksEverythingExceptAlwaysAllowedRules() {
        val bundle = TestBundles.bundle(
            rules = listOf(rule("school", "noa", "school.edu", "allow", always = true), rule("n", "noa", "noa.com", "block")),
        ).copy(dailyLimits = listOf(DailyLimitDto("noa", listOf(0, 1, 2, 3, 4, 5, 6), 0)))
        // a daily limit of 0 minutes on every day: time is up all day
        val snap = TestBundles.snapshot(bundle)
        val r = compile(snap, NOA)
        assertTrue("*" in list(r, "URLBlocklist")!!, "time up: everything blocked")
        assertTrue(list(r, "URLAllowlist")!!.contains("school.edu"))
    }

    @Test fun homeworkOpensOnlyAlwaysAllowedAndEducationalSites() {
        val bundle = TestBundles.bundle(
            rules = listOf(rule("school", "noa", "school.edu", "allow", always = true), rule("plain", "noa", "plain.com", "allow")),
            categories = mapOf("educational" to listOf("khan.org")),
        )
        val snap = TestBundles.snapshot(bundle, runtime = mapOf("noa" to RuntimeDto(homeworkUntil = "2026-11-30T13:00:00Z")))
        val r = compile(snap, NOA)
        assertTrue("*" in list(r, "URLBlocklist")!!)
        val allow = list(r, "URLAllowlist")!!
        assertTrue("school.edu" in allow && "khan.org" in allow, "$allow")
        assertFalse("plain.com" in allow, "an ordinary allow rule does not open during homework")
        // the engine agrees about each of them
        val e = engine(snap, NOA)
        assertTrue(e.explainUrl("https://khan.org/", now).isAllowed)
        assertTrue(e.explainUrl("https://school.edu/", now).isAllowed)
        assertFalse(e.explainUrl("https://plain.com/", now).isAllowed)
    }

    @Test fun theThousandEntryCeilingIsReportedNotSilent() {
        val blocks = (1..1200).map { rule("b$it", "noa", "bad$it.com", "block") }
        val b = compile(TestBundles.snapshot(TestBundles.bundle(rules = blocks)), NOA)
        assertEquals(1000, list(b, "URLBlocklist")!!.size)
        assertTrue(b.unenforced.isNotEmpty())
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
