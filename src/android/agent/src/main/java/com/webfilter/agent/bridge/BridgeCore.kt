package com.webfilter.agent.bridge

import com.webfilter.agent.model.UserEntry
import com.webfilter.agent.model.UserKind
import java.security.MessageDigest

/**
 * Who is calling, from the Binder's uid and nothing else (ANDROID-PLAN section 2, CLAUDE.md rule 2): an Android uid is
 * `userId * 100000 + appId`, and the platform fills it in; message content is never consulted for identity.
 */
object CallerCheck {
    const val PER_USER_RANGE = 100_000

    fun userIdOf(uid: Int): Int = uid / PER_USER_RANGE

    fun appIdOf(uid: Int): Int = uid % PER_USER_RANGE

    /** Same app (same package, hence same app id) as this process, in any user. The caller's package is checked on top of this. */
    fun isSameApp(callingUid: Int, myUid: Int): Boolean = appIdOf(callingUid) == appIdOf(myUid)

    /** What a child's service accepts: our own app, running in the device owner's user (user 0). */
    fun isParentUser(callingUid: Int, myUid: Int): Boolean = isSameApp(callingUid, myUid) && userIdOf(callingUid) == 0

    /**
     * The child a call in user 0's service comes from: the user the Binder uid belongs to must be one of the children we manage.
     * Not user 0 itself (a parent has no use for requests), and not a user we do not manage.
     */
    fun childOf(callingUid: Int, myUid: Int, users: List<UserEntry>): UserEntry? {
        if (!isSameApp(callingUid, myUid)) return null
        val userId = userIdOf(callingUid)
        if (userId == 0) return null
        return users.firstOrNull { it.userId == userId && (it.kind == UserKind.OUR_CHILD || it.kind == UserKind.OUR_CHILD_PENDING) }
    }
}

/** What a transaction answers. Positive and zero values are statuses of the call; negative values are refusals. */
object BridgeStatus {
    const val OK = 0
    const val COMMITTED = 1
    const val UP_TO_DATE = 2
    const val NO_POLICY = 3

    const val REFUSED_CALLER = -1
    const val BAD_PAYLOAD = -2
    const val OUT_OF_ORDER = -3
    const val NOT_PAIRED = -4
    const val NOT_LINKED = -5
    const val FAILED = -6
}

/**
 * A policy document is sent in pieces: one Binder transaction may carry less than 1 MB for the whole process, and a family's
 * category lists can be large. Pieces are sent in order, each says how many there are, and the receiver checks a SHA-256 of
 * the whole before it replaces anything.
 */
object PolicyChunker {
    const val CHUNK_BYTES = 64 * 1024

    class Chunks(val parts: List<ByteArray>, val sha256: ByteArray)

    fun split(text: String, chunkBytes: Int = CHUNK_BYTES): Chunks {
        require(chunkBytes > 0)
        val bytes = text.toByteArray(Charsets.UTF_8)
        val parts = if (bytes.isEmpty()) listOf(ByteArray(0)) else bytes.asList().chunked(chunkBytes).map { it.toByteArray() }
        return Chunks(parts, sha(bytes))
    }

    fun sha(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}

/** Receives the pieces of [PolicyChunker]. Not thread-safe: the transactions of one sender arrive in order on one thread at a time. */
class PolicyAssembler(private val maxBytes: Int = 8 * 1024 * 1024) {
    private var total = 0
    private var next = 0
    private var buffer = java.io.ByteArrayOutputStream()

    sealed interface Outcome {
        data object More : Outcome
        class Done(val text: String) : Outcome
        class Rejected(val status: Int) : Outcome
    }

    /** Piece [index] of [count]. A piece 0 starts over; anything that is not the next piece is refused and forgets what came. */
    fun accept(index: Int, count: Int, bytes: ByteArray, sha256: ByteArray): Outcome {
        if (index == 0) {
            total = count
            next = 0
            buffer = java.io.ByteArrayOutputStream()
        }
        if (count < 1 || count != total || index != next) return reset(BridgeStatus.OUT_OF_ORDER)
        if (buffer.size() + bytes.size > maxBytes) return reset(BridgeStatus.BAD_PAYLOAD)
        buffer.write(bytes)
        next++
        if (next < total) return Outcome.More
        val all = buffer.toByteArray()
        reset(0)
        return if (MessageDigest.isEqual(PolicyChunker.sha(all), sha256)) Outcome.Done(String(all, Charsets.UTF_8)) else Outcome.Rejected(BridgeStatus.BAD_PAYLOAD)
    }

    private fun reset(status: Int): Outcome {
        total = 0
        next = 0
        buffer = java.io.ByteArrayOutputStream()
        return Outcome.Rejected(status)
    }
}
