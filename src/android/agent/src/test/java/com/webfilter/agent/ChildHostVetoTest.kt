package com.webfilter.agent

import com.webfilter.agent.TestBundles.DEVICE
import com.webfilter.agent.TestBundles.NOA
import com.webfilter.agent.TestBundles.STRANGER
import com.webfilter.agent.TestBundles.YOAV
import com.webfilter.agent.TestBundles.rule
import com.webfilter.agent.child.ChildHostVeto
import com.webfilter.agent.child.ChildPolicy
import com.webfilter.agent.child.ChildPolicyBuilder
import com.webfilter.core.dto.AccountDto
import com.webfilter.core.dto.RuntimeDto
import com.webfilter.core.dto.SnapshotDto
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The tunnel's veto as the child builds it from its stored policy (the one implementation; `:core`'s HostVeto does the deciding). */
class ChildHostVetoTest {
    private var nowValue = Instant.parse("2026-11-30T12:00:00Z")
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = nowValue
    }
    private var stored: ChildPolicy? = null

    private fun policy(snap: SnapshotDto, account: String = NOA) = ChildPolicyBuilder.build(snap, DEVICE, account)
    private fun veto(account: String = NOA) = ChildHostVeto({ stored }, account, TestBundles.idn, clock)

    @Test fun noPolicyBlocksEveryNameAndAPolicyThatArrivesIsPickedUpOnReload() {
        val v = veto()
        assertTrue(v.blocks("example.com"))
        stored = policy(TestBundles.snapshot())
        v.reload()
        assertFalse(v.blocks("example.com"))
    }

    @Test fun noPolicyIsRetriedByItselfWithoutAReloadMessage() {
        val v = veto()
        assertTrue(v.blocks("example.com"))
        stored = policy(TestBundles.snapshot())
        nowValue = nowValue.plusSeconds(6)
        assertFalse(v.blocks("example.com"))
    }

    @Test fun aPolicyOfAnotherAccountFailsClosed() {
        stored = policy(TestBundles.snapshot(), YOAV)
        assertTrue(veto(NOA).blocks("example.com"))
    }

    @Test fun domainLevelBlocksIncludeSubdomainsAndOthersStayOpen() {
        stored = policy(TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("n", "noa", "bad.com", "block")))))
        val v = veto()
        assertTrue(v.blocks("bad.com")); assertTrue(v.blocks("cdn.bad.com"))
        assertFalse(v.blocks("fine.com"))
    }

    @Test fun theAllowlistDefaultIsNotAVeto() {
        stored = policy(TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("y", "yoav", "bad.com", "block")))), YOAV)
        val v = veto(YOAV)
        assertFalse(v.blocks("unknown.example"))
        assertTrue(v.blocks("bad.com"))
    }

    @Test fun knownDnsProvidersAreVetoedButTheDevicesOwnDnsHostIsNot() {
        stored = policy(TestBundles.snapshot())
        val v = veto()
        assertTrue(v.blocks("dns.google"))
        assertFalse(v.blocks("family.cloudflare-dns.com"))
    }

    @Test fun anInternationalRuleIsVetoedByItsPunycodeName() {
        stored = policy(TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("i", "noa", "בדיקה.example", "block")))))
        val v = veto()
        val ascii = TestBundles.idn.toAscii("בדיקה.example")!!
        assertTrue(v.blocks(ascii))
    }

    @Test fun anApprovedRequestOpensTheSiteAfterReloadAndABlockedCategoryDoesNotHideIt() {
        val blocked = TestBundles.bundle(
            categories = mapOf("social" to listOf("tiktok.com")),
            memberCategories = listOf(com.webfilter.core.dto.MemberCategoryDto("noa", "social", "block")),
        )
        stored = policy(TestBundles.snapshot(blocked))
        val v = veto()
        assertTrue(v.blocks("tiktok.com"))
        stored = policy(TestBundles.snapshot(blocked.copy(version = 6, rules = listOf(rule("req", "noa", "tiktok.com", "allow")))))
        v.reload()
        assertFalse(v.blocks("tiktok.com"))
    }

    @Test fun aRuleThatExpiresStopsVetoingWithoutAnyMessage() {
        stored = policy(TestBundles.snapshot(TestBundles.bundle(rules = listOf(rule("n", "noa", "temp.com", "block", expiresAt = "2026-11-30T13:00:00Z")))))
        val v = veto()
        assertTrue(v.blocks("temp.com"))
        nowValue = Instant.parse("2026-11-30T13:00:01Z")
        assertFalse(v.blocks("temp.com"))
    }

    @Test fun pauseAllowsEveryNameAndEndsByItself() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(rules = listOf(rule("n", "noa", "bad.com", "block"))),
            runtime = mapOf("noa" to RuntimeDto(pausedUntil = "2026-11-30T12:30:00Z")),
        )
        stored = policy(snap)
        val v = veto()
        assertFalse(v.blocks("bad.com")); assertFalse(v.blocks("dns.google"))
        nowValue = Instant.parse("2026-11-30T12:31:00Z")
        assertTrue(v.blocks("bad.com"))
    }

    @Test fun anUnrestrictedMemberIsNotVetoed() {
        val snap = TestBundles.snapshot(
            TestBundles.bundle(
                members = listOf(TestBundles.member("dana", "unrestricted", "adult")),
                accounts = listOf(AccountDto("android-user:15", "d", "dana", false)),
                rules = listOf(rule("n", "dana", "bad.com", "block")),
            ),
        )
        stored = policy(snap, "android-user:15")
        assertFalse(veto("android-user:15").blocks("bad.com"))
    }

    @Test fun anUnlinkedAccountGetsTheUnlinkedPolicyWhichStillVetoesDnsProviders() {
        stored = policy(TestBundles.snapshot(), STRANGER)
        val v = veto(STRANGER)
        assertTrue(v.blocks("dns.google"))
        assertFalse(v.blocks("example.com"), "the default block of the unlinked policy is the other filter's job")
    }

    @Test fun anUnreadableStoreFailsClosed() {
        val v = ChildHostVeto({ throw java.io.IOException("disk") }, NOA, TestBundles.idn, clock)
        assertTrue(v.blocks("example.com"))
    }
}
