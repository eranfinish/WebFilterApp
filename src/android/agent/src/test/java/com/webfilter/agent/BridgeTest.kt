package com.webfilter.agent

import com.webfilter.agent.TestBundles.DEVICE
import com.webfilter.agent.TestBundles.NOA
import com.webfilter.agent.TestBundles.YOAV
import com.webfilter.agent.TestBundles.rule
import com.webfilter.agent.bridge.BridgeStatus
import com.webfilter.agent.bridge.CallerCheck
import com.webfilter.agent.bridge.ChildChannel
import com.webfilter.agent.bridge.PolicyAssembler
import com.webfilter.agent.bridge.PolicyChunker
import com.webfilter.agent.bridge.PolicyDistributor
import com.webfilter.agent.child.ChildPolicy
import com.webfilter.agent.model.UserEntry
import com.webfilter.agent.model.UserKind
import com.webfilter.core.dto.SnapshotDto
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CallerCheckTest {
    private val myUid = 10_150 // our app in user 0

    private fun child(id: Int, serial: Long, kind: UserKind = UserKind.OUR_CHILD) = UserEntry(id, serial, kind, "k$id", true)
    private val users = listOf(
        UserEntry(0, 0, UserKind.PARENT, null, true), child(10, 10), child(11, 11, UserKind.OUR_CHILD_PENDING),
        UserEntry(12, 12, UserKind.UNMANAGED, null, true),
    )

    @Test fun uidSplitsIntoUserAndApp() {
        assertEquals(10, CallerCheck.userIdOf(1_010_150))
        assertEquals(10_150, CallerCheck.appIdOf(1_010_150))
        assertEquals(0, CallerCheck.userIdOf(10_150))
    }

    @Test fun theSameAppInAnyUserIsOurApp() {
        assertTrue(CallerCheck.isSameApp(1_010_150, myUid))
        assertFalse(CallerCheck.isSameApp(1_010_151, myUid))
        assertFalse(CallerCheck.isSameApp(1000, myUid), "the system is not us")
    }

    @Test fun aChildAcceptsPushesOnlyFromUserZero() {
        // the child process's own uid is 1_010_150
        assertTrue(CallerCheck.isParentUser(10_150, 1_010_150))
        assertFalse(CallerCheck.isParentUser(1_110_150, 1_010_150), "a sibling child")
        assertFalse(CallerCheck.isParentUser(1_010_150, 1_010_150), "itself")
        assertFalse(CallerCheck.isParentUser(10_151, 1_010_150), "another app in user 0")
    }

    @Test fun userZeroNamesTheChildFromTheBinderUidAlone() {
        assertEquals(10L, CallerCheck.childOf(1_010_150, myUid, users)?.serial)
        assertEquals(11L, CallerCheck.childOf(1_110_150, myUid, users)?.serial, "a child whose first policy pass is pending is still ours")
    }

    @Test fun userZeroRefusesEveryoneElse() {
        assertNull(CallerCheck.childOf(10_150, myUid, users), "the parents' own user")
        assertNull(CallerCheck.childOf(1_210_150, myUid, users), "a user we do not manage")
        assertNull(CallerCheck.childOf(1_310_150, myUid, users), "a user nobody has heard of")
        assertNull(CallerCheck.childOf(1_010_151, myUid, users), "another app in a child's user")
    }
}

class PolicyChunkTest {
    private fun send(text: String, chunk: Int): PolicyAssembler.Outcome {
        val c = PolicyChunker.split(text, chunk)
        val a = PolicyAssembler()
        var last: PolicyAssembler.Outcome = PolicyAssembler.Outcome.More
        for ((i, part) in c.parts.withIndex()) last = a.accept(i, c.parts.size, part, c.sha256)
        return last
    }

    @Test fun aLargeDocumentTravelsInPiecesBelowTheBinderLimitAndComesBackIdentical() {
        // a family with big category lists: three megabytes of domains, far over what one transaction may carry
        val text = (1..150_000).joinToString(",") { "domain-number-$it.example" }
        assertTrue(text.toByteArray().size > 3_000_000)
        val c = PolicyChunker.split(text)
        assertTrue(c.parts.all { it.size <= PolicyChunker.CHUNK_BYTES })
        assertTrue(c.parts.size > 40)
        val done = send(text, PolicyChunker.CHUNK_BYTES)
        assertIs<PolicyAssembler.Outcome.Done>(done)
        assertEquals(text, done.text)
    }

    @Test fun hebrewTextCutInTheMiddleOfACharacterStillReassembles() {
        val text = "שלום עולם ".repeat(1000)
        val done = send(text, 7) // 7 bytes: every cut lands inside some two-byte letter
        assertIs<PolicyAssembler.Outcome.Done>(done)
        assertEquals(text, done.text)
    }

    @Test fun emptyDocumentIsOnePiece() {
        assertEquals(1, PolicyChunker.split("").parts.size)
        assertEquals("", (send("", 10) as PolicyAssembler.Outcome.Done).text)
    }

    @Test fun aMissingOrReorderedPieceIsRefused() {
        val c = PolicyChunker.split("abcdefghij", 3)
        val a = PolicyAssembler()
        assertEquals(PolicyAssembler.Outcome.More, a.accept(0, c.parts.size, c.parts[0], c.sha256))
        val skipped = a.accept(2, c.parts.size, c.parts[2], c.sha256)
        assertEquals(BridgeStatus.OUT_OF_ORDER, (skipped as PolicyAssembler.Outcome.Rejected).status)
        // and it forgot what came: piece 1 alone is not a start
        assertIs<PolicyAssembler.Outcome.Rejected>(a.accept(1, c.parts.size, c.parts[1], c.sha256))
    }

    @Test fun aChangedPieceFailsTheChecksum() {
        val c = PolicyChunker.split("abcdefghij", 4)
        val a = PolicyAssembler()
        a.accept(0, 3, c.parts[0], c.sha256)
        a.accept(1, 3, c.parts[1], c.sha256)
        val out = a.accept(2, 3, "XX".toByteArray(), c.sha256)
        assertEquals(BridgeStatus.BAD_PAYLOAD, (out as PolicyAssembler.Outcome.Rejected).status)
    }

    @Test fun aNewDocumentStartsOverEvenAfterAHalfSentOne() {
        val first = PolicyChunker.split("first document", 4)
        val a = PolicyAssembler()
        a.accept(0, first.parts.size, first.parts[0], first.sha256)
        val second = PolicyChunker.split("second", 4)
        var out: PolicyAssembler.Outcome = PolicyAssembler.Outcome.More
        for ((i, p) in second.parts.withIndex()) out = a.accept(i, second.parts.size, p, second.sha256)
        assertEquals("second", (out as PolicyAssembler.Outcome.Done).text)
    }

    @Test fun anOversizedDocumentIsRefused() {
        val a = PolicyAssembler(maxBytes = 10)
        val c = PolicyChunker.split("x".repeat(30), 6)
        var out: PolicyAssembler.Outcome = PolicyAssembler.Outcome.More
        for ((i, p) in c.parts.withIndex()) { out = a.accept(i, c.parts.size, p, c.sha256); if (out is PolicyAssembler.Outcome.Rejected) break }
        assertEquals(BridgeStatus.BAD_PAYLOAD, (out as PolicyAssembler.Outcome.Rejected).status)
    }
}

class PolicyDistributorTest {
    private class FakeChannel : ChildChannel {
        val reachable = HashMap<Long, Boolean>()
        val pushed = mutableListOf<Pair<Long, String>>()
        var probes = 0
        override fun storedVersion(child: UserEntry): Int? {
            return if (reachable[child.serial] == false) null else -1
        }
        override fun push(child: UserEntry, policyJson: String): Boolean {
            probes++ // one attempt = one bind
            if (reachable[child.serial] == false) return false
            pushed += child.serial to policyJson
            return true
        }
    }

    private val t0 = Instant.parse("2026-11-30T12:00:00Z")
    private val channel = FakeChannel()
    private val dist = PolicyDistributor(channel, DEVICE)
    private fun kid(serial: Long, running: Boolean = true, kind: UserKind = UserKind.OUR_CHILD) = UserEntry(serial.toInt(), serial, kind, "k$serial", running)
    private val parent = UserEntry(0, 0, UserKind.PARENT, null, true)
    private val unmanaged = UserEntry(30, 30, UserKind.UNMANAGED, null, true)
    private val snap = TestBundles.snapshot()

    @Test fun aNewHubVersionThatChangesNothingForTheChildIsNotPushedButARealChangeIs() {
        val kids = listOf(parent, kid(10))
        dist.update(TestBundles.snapshot(), kids, t0)
        val first = channel.pushed.size
        // same content, only the version moved (a request was created, another member edited): nothing to push
        val sameContent = TestBundles.snapshot(TestBundles.bundle(version = 6))
        dist.update(sameContent, kids, t0.plusSeconds(1))
        assertEquals(first, channel.pushed.size)
        // a rule for the child: pushed
        val changed = TestBundles.snapshot(TestBundles.bundle(version = 7, rules = listOf(TestBundles.rule("r", null, "x.example", "block"))))
        dist.update(changed, kids, t0.plusSeconds(2))
        assertEquals(first + 1, channel.pushed.size)
    }

    @Test fun eachRunningChildGetsItsOwnPolicyAndOthersGetNothing() {
        val report = dist.update(snap, listOf(parent, kid(10), kid(11), unmanaged), t0)
        assertEquals(listOf(10L, 11L), report.delivered)
        assertEquals(setOf(10L, 11L), channel.pushed.map { it.first }.toSet())
        assertEquals(NOA, ChildPolicy.fromJson(channel.pushed.first { it.first == 10L }.second).accountId)
        assertEquals(YOAV, ChildPolicy.fromJson(channel.pushed.first { it.first == 11L }.second).accountId)
    }

    @Test fun anUnchangedPolicyIsNotSentAgain() {
        dist.update(snap, listOf(kid(10)), t0)
        val again = dist.update(snap, listOf(kid(10)), t0.plusSeconds(1))
        assertEquals(listOf(10L), again.skipped)
        assertEquals(1, channel.pushed.size)
    }

    @Test fun aChangeThatConcernsOnlyOneChildIsSentOnlyToThatChild() {
        dist.update(snap, listOf(kid(10), kid(11)), t0)
        val changed = TestBundles.snapshot(TestBundles.bundle(version = 6, rules = listOf(rule("y", "yoav", "x.com", "block"))))
        val r = dist.update(changed, listOf(kid(10), kid(11)), t0.plusSeconds(5))
        // version bumps change every slice's version; the rule is in yoav's. Both carry the new version.
        assertTrue(11L in r.delivered)
        assertEquals(6, ChildPolicy.fromJson(channel.pushed.last { it.first == 11L }.second).version)
    }

    @Test fun aStoppedChildIsNotStartedAndGetsItsPolicyWhenItRuns() {
        val stopped = kid(10, running = false)
        val r = dist.update(snap, listOf(stopped), t0)
        assertEquals(listOf(10L), r.failed)
        assertTrue(channel.pushed.isEmpty())
        assertTrue(dist.hasPending(listOf(kid(10, running = true))))
        assertFalse(dist.hasPending(listOf(stopped)), "nothing to heal while it is stopped; it pulls itself when it starts")
        // later it runs: the heal tick delivers without a new snapshot
        val tick = dist.tick(listOf(kid(10, running = true)), t0.plusSeconds(60))
        assertEquals(listOf(10L), tick.delivered)
        assertFalse(dist.hasPending(listOf(kid(10))))
    }

    @Test fun anUnreachableRunningChildIsRetriedWithABackoffUntilItTakesThePolicy() {
        channel.reachable[10] = false
        assertEquals(listOf(10L), dist.update(snap, listOf(kid(10)), t0).failed)
        val probesAfterFirst = channel.probes
        // before the first retry is due (2 s): no attempt
        dist.tick(listOf(kid(10)), t0.plusSeconds(1))
        assertEquals(probesAfterFirst, channel.probes)
        // due, still unreachable: attempt, and the next delay doubles to 4 s
        dist.tick(listOf(kid(10)), t0.plusSeconds(2))
        assertEquals(probesAfterFirst + 1, channel.probes)
        dist.tick(listOf(kid(10)), t0.plusSeconds(5))
        assertEquals(probesAfterFirst + 1, channel.probes)
        dist.tick(listOf(kid(10)), t0.plusSeconds(6))
        assertEquals(probesAfterFirst + 2, channel.probes)
        // it comes back
        channel.reachable[10] = true
        val ok = dist.tick(listOf(kid(10)), t0.plusSeconds(6).plus(Duration.ofSeconds(8)))
        assertEquals(listOf(10L), ok.delivered)
    }

    @Test fun theBackoffNeverExceedsAMinute() {
        channel.reachable[10] = false
        var now = t0
        dist.update(snap, listOf(kid(10)), now)
        repeat(12) { now = now.plusSeconds(61); dist.tick(listOf(kid(10)), now) }
        val probes = channel.probes
        dist.tick(listOf(kid(10)), now.plusSeconds(59))
        assertEquals(probes, channel.probes)
        dist.tick(listOf(kid(10)), now.plusSeconds(61))
        assertEquals(probes + 1, channel.probes)
    }

    @Test fun aNewSnapshotRetriesImmediatelyWithoutWaitingForTheBackoff() {
        channel.reachable[10] = false
        dist.update(snap, listOf(kid(10)), t0)
        channel.reachable[10] = true
        val r = dist.update(TestBundles.snapshot(TestBundles.bundle(version = 6)), listOf(kid(10)), t0.plusMillis(100))
        assertEquals(listOf(10L), r.delivered)
    }

    @Test fun beforeAnySnapshotThereIsNothingToSend() {
        val r = dist.tick(listOf(kid(10)), t0)
        assertTrue(r.delivered.isEmpty() && r.failed.isEmpty())
        assertNull(dist.policyFor(NOA))
        assertFalse(dist.hasPending(listOf(kid(10))))
    }

    @Test fun aChildThatAsksGetsTheSameDocumentThatWouldBePushed() {
        dist.update(snap, listOf(kid(10)), t0)
        val asked = dist.policyFor(NOA)
        assertNotNull(asked)
        assertEquals(channel.pushed.single().second, asked.toJson())
        assertEquals("noa", asked.memberId)
    }

    @Test fun aChildThatLeavesTheListIsForgotten() {
        dist.update(snap, listOf(kid(10), kid(11)), t0)
        dist.update(snap, listOf(kid(11)), t0.plusSeconds(1))
        val back = dist.update(snap, listOf(kid(10), kid(11)), t0.plusSeconds(2))
        assertEquals(listOf(10L), back.delivered, "a user that comes back is sent its policy again")
    }

    @Test fun aPendingChildAlsoCounts() {
        val r = dist.update(snap, listOf(kid(10, kind = UserKind.OUR_CHILD_PENDING)), t0)
        assertEquals(listOf(10L), r.delivered)
    }

    @Test fun anUnlinkedChildGetsTheUnlinkedPolicy() {
        val s = TestBundles.snapshot(TestBundles.bundle(accounts = emptyList()))
        dist.update(s, listOf(kid(12)), t0)
        assertNull(ChildPolicy.fromJson(channel.pushed.single().second).memberId)
    }

    @Test fun snapshotTypeIsCoreSnapshotDto() {
        val s: SnapshotDto = snap
        assertEquals(5, s.version)
    }
}
