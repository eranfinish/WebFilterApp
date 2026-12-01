package com.webfilter.agent

import com.webfilter.agent.link.LinkMetaStore
import com.webfilter.agent.link.SnapshotStore
import com.webfilter.agent.model.UserEntry
import com.webfilter.agent.model.UserKind
import com.webfilter.agent.sync.AccountUpload
import com.webfilter.agent.sync.AgentSyncDelegate
import com.webfilter.agent.sync.SnapshotBridge
import com.webfilter.core.dto.SnapshotDto as CoreSnapshotDto
import com.webfilter.core.engine.AgentCore
import com.webfilter.hubclient.AccountDto
import com.webfilter.hubclient.HubJson
import com.webfilter.hubclient.HubState
import com.webfilter.hubclient.PendingUpload
import com.webfilter.hubclient.SnapshotDto
import java.io.File
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncDelegateTest {
    private val dir: File = Files.createTempDirectory("sync-delegate").toFile()
    private val snapshots = SnapshotStore(File(dir, "snapshot.json"))
    private val meta = LinkMetaStore(File(dir, "link.json")) { "android-test" }
    private val core = AgentCore(TestBundles.DEVICE)
    private val fanOut = mutableListOf<CoreSnapshotDto>()
    private val problems = mutableListOf<String>()
    private val states = mutableListOf<HubState>()
    private var throwInFanOut = false
    private val clock = Clock.fixed(Instant.parse("2026-11-30T12:00:00Z"), ZoneOffset.UTC)

    @AfterTest fun cleanup() { dir.deleteRecursively() }

    private fun delegate() = AgentSyncDelegate(
        snapshots, meta, core, clock,
        onSnapshotApplied = { if (throwInFanOut) error("child unreachable"); fanOut += it },
        onProblem = { what, _ -> problems += what },
        onState = { states += it },
    )

    private fun wire(version: Int = 5): SnapshotDto {
        val core = TestBundles.snapshot(TestBundles.bundle(version = version))
        val text = com.webfilter.core.dto.HubJson.encodeToString(CoreSnapshotDto.serializer(), core)
        return HubJson.decodeFromString(SnapshotDto.serializer(), text)
    }

    @Test fun aSnapshotIsStoredBeforeAnythingElseUsesItAndFansOut() {
        val d = delegate()
        d.onSnapshot(wire(7))
        assertNotNull(snapshots.load())
        assertEquals(7, SnapshotBridge.parse(snapshots.load()!!).version)
        assertEquals(7, core.snapshotVersion)
        assertEquals(listOf(7), fanOut.map { it.version })
        assertEquals(7, meta.load().lastSnapshotVersion)
        assertEquals(clock.millis(), meta.load().lastSnapshotAtMillis)
    }

    @Test fun aChildThatCannotBeReachedNeverMakesTheSessionRetryTheSnapshot() {
        throwInFanOut = true
        delegate().onSnapshot(wire(8)) // must not throw
        assertEquals(1, problems.size)
        assertEquals(8, SnapshotBridge.parse(snapshots.load()!!).version, "still stored: user 0 keeps enforcing it")
    }

    @Test fun aBundleThisVersionCannotReadThrowsAndStoresNothing() {
        val bad = HubJson.decodeFromString(SnapshotDto.serializer(), """{"version":3,"settings":{"nonsense":true},"runtime":{},"usage":[]}""")
        assertFailsWith<Exception> { delegate().onSnapshot(bad) }
        assertNull(snapshots.load())
        assertTrue(fanOut.isEmpty())
    }

    @Test fun theStoredCopyOfAnEarlierSnapshotSurvivesABadOne() {
        val d = delegate()
        d.onSnapshot(wire(5))
        val bad = HubJson.decodeFromString(SnapshotDto.serializer(), """{"version":6,"settings":{"nonsense":true},"runtime":{},"usage":[]}""")
        assertFailsWith<Exception> { d.onSnapshot(bad) }
        assertEquals(5, SnapshotBridge.parse(snapshots.load()!!).version)
    }

    @Test fun accountsGoUpOnceAndAgainOnlyWhenTheyChange() {
        val d = delegate()
        assertNull(d.takeUpload().accounts, "nothing known yet")
        val list = listOf(AccountDto("android-user:0", "ההורים", null, true), AccountDto("android-user:10", "noa", null, false))
        d.setAccounts(list)
        assertEquals(list, d.takeUpload().accounts)
        assertNull(d.takeUpload().accounts)
        d.setAccounts(list)
        assertNull(d.takeUpload().accounts, "same list: not dirty")
        d.setAccounts(list + AccountDto("android-user:11", "new", null, false))
        assertEquals(3, d.takeUpload().accounts!!.size)
    }

    @Test fun aFailedUploadPutsTheAccountsBack() {
        val d = delegate()
        d.setAccounts(listOf(AccountDto("android-user:0", "p", null, true)))
        val up = d.takeUpload()
        assertNull(d.takeUpload().accounts)
        d.requeue(up)
        assertNotNull(d.takeUpload().accounts)
    }

    @Test fun requeueOfAnUploadWithoutAccountsChangesNothing() {
        val d = delegate()
        d.setAccounts(listOf(AccountDto("android-user:0", "p", null, true)))
        d.takeUpload()
        d.requeue(PendingUpload())
        assertNull(d.takeUpload().accounts)
    }

    @Test fun aRePairResendsTheList() {
        val d = delegate()
        d.setAccounts(listOf(AccountDto("android-user:0", "p", null, true)))
        d.takeUpload()
        d.resendAccounts()
        assertNotNull(d.takeUpload().accounts)
    }

    @Test fun revocationIsRememberedAcrossARestartAndAPairingClearsIt() {
        val d = delegate()
        d.onStateChanged(HubState.Connected)
        assertFalse(meta.load().revoked)
        d.onStateChanged(HubState.Revoked)
        assertTrue(LinkMetaStore(File(dir, "link.json")).load().revoked)
        assertEquals(listOf(HubState.Connected, HubState.Revoked), states)
        d.onStateChanged(HubState.Unregistered)
        assertFalse(meta.load().revoked, "leaving on purpose is not a revocation")
    }

    @Test fun theDeviceIdIsMadeOnceAndKeptForGood() {
        val first = LinkMetaStore(File(dir, "other.json")) { "android-first" }.load().deviceId
        val again = LinkMetaStore(File(dir, "other.json")) { "android-second" }.load().deviceId
        assertEquals("android-first", first)
        assertEquals(first, again)
    }

    // ---- the account list as the hub sees it ----

    private fun user(id: Int, serial: Long, kind: UserKind, name: String?) = UserEntry(id, serial, kind, name, true)

    @Test fun everyUserIsReportedParentAsAdminAndNobodyLinked() {
        val users = listOf(
            user(12, 14, UserKind.UNMANAGED, null), user(0, 0, UserKind.PARENT, null),
            user(10, 12, UserKind.OUR_CHILD, "דנה"), user(11, 13, UserKind.OUR_CHILD_PENDING, "נעם"),
        )
        val dtos = AccountUpload.toDtos(users) { it.displayName ?: "משתמש ${it.serial}" }
        assertEquals(listOf("android-user:0", "android-user:12", "android-user:13", "android-user:14"), dtos.map { it.accountId })
        assertEquals(listOf(true, false, false, false), dtos.map { it.isAdmin })
        assertTrue(dtos.all { it.member == null && !it.guest })
        assertEquals("משתמש 14", dtos.last().name)
    }
}
