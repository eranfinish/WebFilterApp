package com.webfilter.agent

import com.webfilter.agent.TestBundles.DEVICE
import com.webfilter.agent.TestBundles.NOA
import com.webfilter.agent.TestBundles.STRANGER
import com.webfilter.agent.TestBundles.YOAV
import com.webfilter.agent.child.ChildPolicy
import com.webfilter.agent.child.ChildPolicyBuilder
import com.webfilter.agent.sync.SnapshotBridge
import com.webfilter.core.dto.AccountDto
import com.webfilter.core.dto.MemberCategoryDto
import com.webfilter.core.dto.RuntimeDto
import com.webfilter.core.dto.UsageDto
import com.webfilter.hubclient.HubJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChildPolicyTest {
    private val full = TestBundles.snapshot(
        TestBundles.bundle(
            rules = listOf(
                TestBundles.rule("g1", null, "global-block.com", "block"),
                TestBundles.rule("n1", "noa", "noa-only.com", "block"),
                TestBundles.rule("y1", "yoav", "yoav-only.com", "block"),
            ),
            categories = mapOf("educational" to listOf("khan.org"), "social" to listOf("tiktok.com"), "adult" to listOf("bad.example")),
            memberCategories = listOf(MemberCategoryDto("noa", "social", "block"), MemberCategoryDto("yoav", "educational", "allow")),
        ),
        runtime = mapOf("noa" to RuntimeDto(pausedUntil = null), "yoav" to RuntimeDto()),
        usage = listOf(UsageDto("noa", DEVICE, listOf(1, 2)), UsageDto("yoav", DEVICE, listOf(3))),
    )

    @Test fun aChildGetsItsOwnMemberAndGlobalRulesOnly() {
        val p = ChildPolicyBuilder.build(full, DEVICE, NOA)
        assertEquals("noa", p.memberId)
        val bundle = p.snapshot.settings
        assertEquals(listOf("noa"), bundle.members.map { it.id })
        assertEquals(setOf("g1", "n1"), bundle.rules.map { it.id }.toSet())
        assertEquals(listOf("noa"), bundle.memberCategories.map { it.member })
        // only the categories its member uses, plus the baseline's adult list
        assertEquals(setOf("social", "adult", "educational"), bundle.categories.keys)
        assertEquals(setOf("noa"), p.snapshot.runtime.keys)
        assertEquals(listOf("noa"), p.snapshot.usage.map { it.member })
        assertNull(p.snapshot.decisions)
    }

    @Test fun theSiblingsAndOtherDevicesAreNotInTheSlice() {
        val p = ChildPolicyBuilder.build(full, DEVICE, NOA)
        val devices = p.snapshot.settings.devices
        assertEquals(listOf(DEVICE), devices.map { it.id })
        assertEquals(listOf(NOA), devices.single().accounts.map { it.accountId })
        val text = p.toJson()
        assertTrue("yoav" !in text, "a sibling's name must not travel")
        assertTrue("pc-kids" !in text)
    }

    @Test fun twoChildrenGetDifferentPolicies() {
        assertNotEquals(ChildPolicyBuilder.build(full, DEVICE, NOA).toJson(), ChildPolicyBuilder.build(full, DEVICE, YOAV).toJson())
        assertEquals("yoav", ChildPolicyBuilder.build(full, DEVICE, YOAV).memberId)
    }

    @Test fun anAccountNobodyLinkedIsTheUnlinkedPolicy() {
        val p = ChildPolicyBuilder.build(full, DEVICE, STRANGER)
        assertNull(p.memberId)
        assertTrue(p.snapshot.settings.members.isEmpty())
        assertTrue(p.snapshot.settings.memberCategories.isEmpty())
        assertTrue(p.snapshot.runtime.isEmpty())
        assertEquals(listOf("g1"), p.snapshot.settings.rules.map { it.id })
    }

    @Test fun anAccountMissingFromTheBundleOrAMissingDeviceNeverThrowsAndFailsClosed() {
        val unknown = ChildPolicyBuilder.build(full, DEVICE, "android-user:99")
        assertNull(unknown.memberId)
        assertEquals("android-user:99", unknown.snapshot.settings.devices.single().accounts.single().accountId)
        val noDevice = ChildPolicyBuilder.build(full, "never-reported", NOA)
        assertNull(noDevice.memberId)
    }

    @Test fun aLinkToAMemberThatDoesNotExistIsUnlinked() {
        val snap = TestBundles.snapshot(TestBundles.bundle(accounts = listOf(AccountDto(NOA, "noa", "ghost", false))))
        assertNull(ChildPolicyBuilder.build(snap, DEVICE, NOA).memberId)
    }

    @Test fun jsonRoundTripIsLossless() {
        val p = ChildPolicyBuilder.build(full, DEVICE, NOA)
        assertEquals(p, ChildPolicy.fromJson(p.toJson()))
        // and the document is a valid snapshot for :core
        val engine = SnapshotBridge.toEngine(p.snapshot)
        assertEquals(5, engine.version)
    }

    @Test fun garbageIsRefusedNotInterpreted() {
        assertFailsWith<Exception> { ChildPolicy.fromJson("{not json") }
    }

    @Test fun wireSnapshotWithAlternateNamesReadsThroughCoreSettings() {
        // hub-client keeps the settings raw; the bridge reads them with :core's own settings (its @JsonNames alternates).
        val text = """{"version":9,"settings":{"version":9,"timezone":"Asia/Jerusalem","members":[{"id":"noa","displayName":"n","role":"child","filterMode":"blocklist","youtubeMode":"off"}],
            "devices":[{"id":"tablet","os":"android","role":"agent","accounts":[{"accountId":"android-user:10","name":"n","member":"noa","isAdmin":false}]}]},"runtime":{},"usage":[]}"""
        val wire = HubJson.decodeFromString(com.webfilter.hubclient.SnapshotDto.serializer(), text)
        assertTrue(wire.settings is JsonElement)
        val core = SnapshotBridge.toCore(wire)
        assertEquals("Asia/Jerusalem", core.settings.timeZone)
        assertEquals("noa", ChildPolicyBuilder.build(core, "tablet", "android-user:10").memberId)
        // the raw text the hub sent is what user 0 keeps, and it parses back to the same thing
        assertEquals(core, SnapshotBridge.parse(SnapshotBridge.toJson(wire)))
        val engine = SnapshotBridge.toEngine(core)
        assertEquals(9, engine.version)
        assertEquals("noa", engine.config.device("tablet").accounts.single().memberId)
        Json.parseToJsonElement(SnapshotBridge.toJson(wire)) // valid JSON
    }

    @Test fun ruleOnlyForTheOtherChildDoesNotReachThisOne() {
        val p = ChildPolicyBuilder.build(full, DEVICE, YOAV)
        assertTrue(p.snapshot.settings.rules.none { it.id == "n1" })
    }
}
