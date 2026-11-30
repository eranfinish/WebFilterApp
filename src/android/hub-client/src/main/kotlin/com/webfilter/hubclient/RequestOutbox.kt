package com.webfilter.hubclient

import java.time.Clock

/**
 * What the child asks for: [kind] is url | youtube | app | time (RequestDto.Kind). For `app`, [targetKey] is the package name in
 * lower case (ANDROID-PLAN §4); see [forApp].
 */
class RequestDraft(
    val memberId: String,
    val kind: String,
    val target: String,
    val targetKey: String,
    val minutes: Int? = null,
    val message: String? = null,
    val title: String? = null,
    val handle: String? = null,
    val searchQuery: String? = null,
) {
    companion object {
        fun forApp(memberId: String, packageName: String, message: String? = null) =
            RequestDraft(memberId, "app", packageName, packageName.lowercase(java.util.Locale.ROOT), message = message)
    }
}

enum class RequestOutcome { Created, Merged, RateLimited, Cooldown, Queued }

/** The result of [HubSession.submitRequest]: [requestId] is the hub's id, or the agent's own id for a queued request. */
class SubmitResult(val outcome: RequestOutcome, val requestId: String?)

/**
 * Requests the hub could not take yet. They are persisted ([RequestQueueStore]) so a restart loses nothing, and go to the hub in
 * the next upload (`UploadDto.QueuedRequests`) as the Windows agent does. Same member and target as a queued one merges into it.
 * Ids are `{deviceId}-q{n}`; the hub reports decisions of such a request under that id.
 */
class RequestOutbox(private val store: RequestQueueStore, private val deviceId: String, private val clock: Clock = Clock.systemUTC()) {
    private var state: OutboxState = store.load()

    @Synchronized
    fun enqueue(draft: RequestDraft): RequestDto {
        state.requests.firstOrNull { it.memberId == draft.memberId && it.targetKey == draft.targetKey }?.let { existing ->
            val named = existing.copy(
                title = existing.title ?: draft.title,
                handle = existing.handle ?: draft.handle,
                searchQuery = existing.searchQuery ?: draft.searchQuery,
            )
            if (named != existing) replace(state.copy(requests = state.requests.map { if (it === existing) named else it }))
            return named
        }
        val counter = state.counter + 1
        val request = RequestDto(
            id = "$deviceId-q$counter", memberId = draft.memberId, deviceId = deviceId, kind = draft.kind, target = draft.target,
            targetKey = draft.targetKey, minutes = draft.minutes, message = draft.message, createdAt = clock.instant().toString(),
            status = "pending", title = draft.title, handle = draft.handle, searchQuery = draft.searchQuery,
        )
        replace(OutboxState(counter, state.requests + request))
        return request
    }

    @Synchronized
    fun pending(): List<RequestDto> = state.requests

    /** Forgets requests the hub has taken. Requests queued meanwhile stay. */
    @Synchronized
    fun delivered(ids: Collection<String>) {
        if (ids.isEmpty()) return
        replace(state.copy(requests = state.requests.filter { it.id !in ids }))
    }

    private fun replace(next: OutboxState) {
        store.save(next)
        state = next
    }
}
