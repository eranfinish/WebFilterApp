package com.webfilter.agent.bridge

import com.webfilter.agent.child.ChildPolicy
import com.webfilter.agent.child.ChildPolicyBuilder
import com.webfilter.agent.model.UserEntry
import com.webfilter.agent.model.UserKind
import com.webfilter.core.dto.SnapshotDto
import java.time.Duration
import java.time.Instant

/** User 0's line to one child's user. [push] returns true only when the child confirmed it stored the policy. */
interface ChildChannel {
    /** The version the child holds, or null when the child cannot be reached now (not running, not bound, no policy yet is -1). */
    fun storedVersion(child: UserEntry): Int?

    fun push(child: UserEntry, policyJson: String): Boolean
}

/** 2 s doubling to 60 s per child, reset by a success. */
internal class RetryClock(private val initial: Duration = Duration.ofSeconds(2), private val max: Duration = Duration.ofSeconds(60)) {
    private var delay = initial
    var dueAt: Instant = Instant.MIN
        private set

    fun failed(now: Instant) {
        dueAt = now.plus(delay)
        delay = minOf(max, delay.multipliedBy(2))
    }

    fun succeeded() {
        delay = initial
        dueAt = Instant.MIN
    }
}

/**
 * Carries the hub's snapshot to each child as that child's own [ChildPolicy] (ANDROID-PLAN section 2). It keeps, per child
 * serial, the version it last delivered, so a snapshot that changed nothing for a child is not sent again, and a child that
 * could not be reached is retried with a backoff by [tick] until it takes it. A stopped child is not started for this: it
 * pulls the policy itself when it next runs (and the platform lists only running users as bind targets anyway).
 */
class PolicyDistributor(private val channel: ChildChannel, private val deviceId: String) {
    private var snapshot: SnapshotDto? = null
    private val delivered = HashMap<Long, String>()
    private val retries = HashMap<Long, RetryClock>()

    class Report(val delivered: List<Long>, val skipped: List<Long>, val failed: List<Long>)

    /** A new snapshot arrived (or the set of children changed): deliver to every child that needs it. */
    @Synchronized
    fun update(snapshot: SnapshotDto, children: List<UserEntry>, now: Instant): Report {
        this.snapshot = snapshot
        return run(children, now, force = true)
    }

    /** Retries children whose delivery is pending and due. Cheap when nothing is pending. */
    @Synchronized
    fun tick(children: List<UserEntry>, now: Instant): Report = run(children, now, force = false)

    /** The policy document for [accountId], for a child that asks for it (the pull). Null before the first snapshot. */
    @Synchronized
    fun policyFor(accountId: String): ChildPolicy? = snapshot?.let { ChildPolicyBuilder.build(it, deviceId, accountId) }

    private fun run(children: List<UserEntry>, now: Instant, force: Boolean): Report {
        val snap = snapshot ?: return Report(emptyList(), emptyList(), emptyList())
        val ok = mutableListOf<Long>()
        val skipped = mutableListOf<Long>()
        val failed = mutableListOf<Long>()
        val ours = children.filter { it.kind == UserKind.OUR_CHILD || it.kind == UserKind.OUR_CHILD_PENDING }
        val serials = ours.map { it.serial }.toSet()
        delivered.keys.retainAll(serials)
        retries.keys.retainAll(serials)
        for (child in ours) {
            val policy = ChildPolicyBuilder.build(snap, deviceId, child.accountId.value)
            val json = policy.toJson()
            val clock = retries.getOrPut(child.serial) { RetryClock() }
            if (delivered[child.serial] == policy.contentKey()) { skipped += child.serial; continue }
            if (!force && now < clock.dueAt) { failed += child.serial; continue }
            if (!child.isRunning) { clock.failed(now); failed += child.serial; continue }
            // One bind only: push() says false itself when the child is not reachable (a separate version probe cost a second bind).
            val sent = channel.push(child, json)
            if (sent) {
                delivered[child.serial] = policy.contentKey()
                clock.succeeded()
                ok += child.serial
            } else {
                clock.failed(now)
                failed += child.serial
            }
        }
        return Report(ok, skipped, failed)
    }

    /** True when some child still has an undelivered policy (the host keeps its heal tick going while this is so). */
    @Synchronized
    fun hasPending(children: List<UserEntry>): Boolean {
        val snap = snapshot ?: return false
        return children.filter { it.kind == UserKind.OUR_CHILD || it.kind == UserKind.OUR_CHILD_PENDING }.any {
            it.isRunning && delivered[it.serial] != ChildPolicyBuilder.build(snap, deviceId, it.accountId.value).contentKey()
        }
    }
}
