package com.webfilter.agent

import com.webfilter.agent.TestBundles.DEVICE
import com.webfilter.agent.TestBundles.NOA
import com.webfilter.agent.TestBundles.rule
import com.webfilter.agent.child.ChildPolicyBuilder
import com.webfilter.agent.child.ChildPolicyEngine
import com.webfilter.agent.share.PendingShares
import java.io.File
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The pages a child asked for, kept until an approval opens them (then the child is told) or a day passes. */
class PendingSharesTest {
    private val dir: File = Files.createTempDirectory("pending").toFile()
    private var nowMs = Instant.parse("2026-12-01T09:00:00Z").toEpochMilli()
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant(): Instant = Instant.ofEpochMilli(nowMs)
    }
    private fun store() = PendingShares(File(dir, PendingShares.FILE_NAME), clock)

    @Test fun aPageWaitsUntilThePolicyOpensItAndIsAnnouncedOnce() {
        store().add("https://www.tiktok.com/explore")
        assertEquals(emptyList(), store().takeAllowed { false }, "still closed: nothing to announce")
        assertEquals(listOf("https://www.tiktok.com/explore"), store().takeAllowed { true })
        assertEquals(emptyList(), store().takeAllowed { true }, "announced once")
    }

    @Test fun theSamePageAskedTwiceIsKeptOnce() {
        store().add("https://a.example/")
        nowMs += 1000
        store().add("https://a.example/")
        assertEquals(1, store().all().size)
    }

    @Test fun aPageNobodyAnswersIsDroppedAfterADay() {
        store().add("https://a.example/")
        nowMs += PendingShares.MAX_AGE.toMillis() + 1
        assertEquals(emptyList(), store().takeAllowed { true })
        assertTrue(store().all().isEmpty())
    }

    @Test fun theListKeepsTheNewestPages() {
        repeat(PendingShares.MAX_ITEMS + 5) { store().add("https://p$it.example/"); nowMs += 1 }
        val urls = store().all().map { it.url }
        assertEquals(PendingShares.MAX_ITEMS, urls.size)
        assertEquals("https://p${PendingShares.MAX_ITEMS + 4}.example/", urls.last())
    }

    @Test fun aCheckThatThrowsKeepsThePage() {
        store().add("https://a.example/")
        assertEquals(emptyList(), store().takeAllowed { error("engine failed") })
        assertEquals(1, store().all().size)
    }

    @Test fun anUnreadableFileIsAnEmptyList() {
        File(dir, PendingShares.FILE_NAME).writeText("garbage\n\tno-time\nabc\thttps://x/\n")
        assertTrue(store().all().isEmpty())
        store().add("https://b.example/")
        assertEquals(listOf("https://b.example/"), store().all().map { it.url })
    }

    /** The real decision: a page under a blocked site opens once the parents' page approval is in the child's policy. */
    @Test fun thePageOpensWhenTheChildsPolicyCarriesTheApproval() {
        val social = mapOf("social" to listOf("tiktok.com"))
        val blockSocial = listOf(com.webfilter.core.dto.MemberCategoryDto("noa", "social", "block"))
        fun engine(rules: List<com.webfilter.core.dto.RuleDto>) = ChildPolicyEngine(
            ChildPolicyBuilder.build(TestBundles.snapshot(TestBundles.bundle(categories = social, memberCategories = blockSocial, rules = rules)), DEVICE, NOA),
            TestBundles.idn)
        val at = Instant.parse("2026-12-01T09:00:00Z")
        val page = "https://www.tiktok.com/explore"
        store().add(page)
        val before = engine(emptyList())
        assertEquals(emptyList(), store().takeAllowed { before.explainUrl(it, at).isAllowed })
        val after = engine(listOf(rule("req-1", "noa", "www.tiktok.com/explore", "allow", type = "prefix", expiresAt = "2026-12-01T10:00:00Z")))
        assertEquals(listOf(page), store().takeAllowed { after.explainUrl(it, at).isAllowed })
    }
}
