package com.webfilter.agent

import com.webfilter.agent.TestBundles.DEVICE
import com.webfilter.agent.TestBundles.NOA
import com.webfilter.agent.TestBundles.STRANGER
import com.webfilter.agent.TestBundles.YOAV
import com.webfilter.agent.TestBundles.rule
import com.webfilter.agent.child.ChildEnforcer
import com.webfilter.agent.child.ChildPolicyBuilder
import com.webfilter.agent.child.ChildPolicyEngine
import com.webfilter.agent.child.ChildPolicyStore
import com.webfilter.agent.child.ChromeSink
import com.webfilter.agent.child.PolicyTunnelVeto
import com.webfilter.agent.chrome.PlaceholderChromePolicySource
import com.webfilter.core.decisions.ReasonCode
import com.webfilter.core.dto.MemberCategoryDto
import com.webfilter.core.dto.SnapshotDto
import java.io.File
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChildEnforcerTest {
    private val dir: File = Files.createTempDirectory("child-enforcer").toFile()
    private val file = File(dir, "child-policy.json")
    private var nowValue = Instant.parse("2026-11-30T12:00:00Z")
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = nowValue
    }
    private val applied = mutableListOf<Map<String, Any>>()
    private val sink = ChromeSink { applied += it }

    @AfterTest fun cleanup() { dir.deleteRecursively() }

    private fun enforcer(account: String = NOA) = ChildEnforcer(
        account, ChildPolicyStore(file), sink, PlaceholderChromePolicySource(TestBundles.urls()), TestBundles.idn, clock,
    )

    private fun json(snap: SnapshotDto, account: String = NOA) = ChildPolicyBuilder.build(snap, DEVICE, account).toJson()

    @Suppress("UNCHECKED_CAST")
    private fun blocklist(m: Map<String, Any>) = (m["URLBlocklist"] as Array<String>?)?.toList()

    @Test fun withNoPolicyYetChromeIsBlockedEntirely() {
        val e = enforcer()
        assertNull(e.start())
        assertEquals(listOf("*"), blocklist(applied.single()))
        assertEquals(-1, e.storedVersion)
    }

    @Test fun aPolicyIsStoredAndApplied() {
        val e = enforcer()
        e.start()
        val snap = TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("n", "noa", "noa.com", "block"))))
        val taken = e.take(json(snap))
        assertIs<ChildEnforcer.Taken.Stored>(taken)
        assertEquals(listOf("noa.com"), blocklist(applied.last()))
        assertEquals(5, e.storedVersion)
        assertTrue(file.exists())
    }

    @Test fun afterARestartTheLastCopyIsEnforcedWithNobodyToAsk() {
        val first = enforcer()
        first.start()
        first.take(json(TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("n", "noa", "kept.com", "block"))))))
        applied.clear()
        // a new process: nothing in memory, no hub, no parents' user
        val second = enforcer()
        second.start()
        assertEquals(listOf("kept.com"), blocklist(applied.single()))
        assertEquals(5, second.storedVersion)
    }

    @Test fun aPolicyForAnotherAccountIsRefusedAndChangesNothing() {
        val e = enforcer(NOA)
        e.start()
        e.take(json(TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("n", "noa", "noa.com", "block"))))))
        val before = applied.size
        assertEquals(ChildEnforcer.Taken.WrongAccount, e.take(json(TestBundles.snapshot(), YOAV)))
        assertEquals(before, applied.size)
        assertEquals(5, e.storedVersion)
    }

    @Test fun unreadableInputIsRefusedAndTheOldPolicyStays() {
        val e = enforcer()
        e.start()
        e.take(json(TestBundles.snapshot()))
        assertEquals(ChildEnforcer.Taken.Unreadable, e.take("{broken"))
        assertEquals(ChildEnforcer.Taken.Unreadable, e.take("""{"accountId":"$NOA","deviceId":"x","memberId":null,"snapshot":{"version":1}}"""))
        assertEquals(5, e.storedVersion)
    }

    @Test fun aCorruptStoredFileFailsClosedInsteadOfCrashing() {
        file.writeText("not a policy")
        val e = enforcer()
        e.start()
        assertEquals(listOf("*"), blocklist(applied.single()))
    }

    @Test fun aStoredCopyForAnotherAccountIsNotUsed() {
        file.writeText(json(TestBundles.snapshot(), YOAV))
        val e = enforcer(NOA)
        e.start()
        assertEquals(listOf("*"), blocklist(applied.single()))
    }

    @Test fun anApprovalInTheNextSnapshotOpensTheSite() {
        val blocked = TestBundles.bundle(
            categories = mapOf("social" to listOf("tiktok.com")),
            memberCategories = listOf(MemberCategoryDto("noa", "social", "block")),
        )
        val e = enforcer()
        e.start()
        e.take(json(TestBundles.snapshot(blocked)))
        assertTrue("tiktok.com" in blocklist(applied.last())!!)
        e.take(json(TestBundles.snapshot(blocked.copy(version = 6, rules = listOf(rule("req", "noa", "tiktok.com", "allow"))))))
        @Suppress("UNCHECKED_CAST")
        assertEquals(listOf("tiktok.com"), (applied.last()["URLAllowlist"] as Array<String>).toList())
    }

    @Test fun identicalPolicyIsNotAppliedTwiceButStartAlwaysIs() {
        val e = enforcer()
        e.start()
        val j = json(TestBundles.snapshot())
        e.take(j)
        val n = applied.size
        e.take(j)
        assertEquals(n, applied.size)
        e.start()
        assertEquals(n + 1, applied.size)
    }

    @Test fun aForOneHourApprovalEndsByItselfWhenTheClockPassesIt() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(
                categories = mapOf("social" to listOf("tiktok.com")),
                memberCategories = listOf(MemberCategoryDto("noa", "social", "block")),
                rules = listOf(rule("req", "noa", "tiktok.com", "allow", expiresAt = "2026-11-30T13:00:00Z")),
            ),
        )
        val e = enforcer()
        e.start()
        val next = e.take(json(snap)).let { e.engine!!.nextChange(nowValue) }
        assertEquals(Instant.parse("2026-11-30T13:00:00Z"), next)
        assertNotNull(applied.last()["URLAllowlist"])
        nowValue = Instant.parse("2026-11-30T13:00:01Z")
        assertNull(e.refresh())
        assertNull(applied.last()["URLAllowlist"], "the allow rule expired")
    }

    @Test fun unlinkedChildFailsClosedUntilAParentLinksIt() {
        val e = enforcer(STRANGER)
        e.start()
        e.take(json(TestBundles.snapshot(), STRANGER))
        assertEquals(listOf("*"), blocklist(applied.last()))
        val linked = TestBundles.snapshot(TestBundles.bundle(accounts = listOf(com.webfilter.core.dto.AccountDto(STRANGER, "x", "noa", false))))
        e.take(json(linked, STRANGER))
        assertNull(blocklist(applied.last()), "linked to a blocklist member with no rules: nothing blocked")
    }

    // ---- the hook the tunnel calls ----

    private fun engine(snap: SnapshotDto, account: String) = ChildPolicyEngine(ChildPolicyBuilder.build(snap, DEVICE, account), TestBundles.idn)
    private val soon = Instant.parse("2026-11-30T12:00:00Z")

    @Test fun vetoWithoutAPolicyFailsClosedAndSaysWhy() {
        val v = PolicyTunnelVeto { null }.check("example.com", soon)
        assertTrue(v.block)
        assertEquals(ReasonCode.BlockedServiceUnavailable, v.reason)
        assertNull(v.policyVersion)
    }

    @Test fun vetoBlocksDomainLevelBlocksIncludingSubdomains() {
        val e = engine(TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("n", "noa", "bad.com", "block")))), NOA)
        val veto = PolicyTunnelVeto { e }
        assertTrue(veto.check("bad.com", soon).block)
        assertTrue(veto.check("cdn.bad.com", soon).block)
        assertEquals(5, veto.check("bad.com", soon).policyVersion)
        assertTrue(!veto.check("fine.com", soon).block)
    }

    @Test fun vetoNeverOpensAndDoesNotCountTheAllowlistDefaultAsAVeto() {
        // yoav is in allowlist mode: an unknown host is blocked by default, which is the other filter's job, not a veto.
        val e = engine(TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("y", "yoav", "bad.com", "block")))), YOAV)
        val veto = PolicyTunnelVeto { e }
        val unknown = veto.check("unknown.example", soon)
        assertTrue(!unknown.block)
        assertEquals(ReasonCode.BlockedNotInAllowlist, unknown.reason)
        assertTrue(veto.check("bad.com", soon).block)
    }

    @Test fun vetoFollowsTheCurrentPolicyEachCall() {
        var current: ChildPolicyEngine? = engine(TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("n", "noa", "bad.com", "block")))), NOA)
        val veto = PolicyTunnelVeto { current }
        assertTrue(veto.check("bad.com", soon).block)
        current = engine(TestBundles.snapshot(), NOA)
        assertTrue(!veto.check("bad.com", soon).block)
    }
}
