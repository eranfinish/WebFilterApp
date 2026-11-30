package com.webfilter.hubclient

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.time.Clock
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The hub answered 401: this device is revoked (a parent revoked it, or it unregistered). */
class HubRevokedException : RuntimeException("This device is no longer accepted by the hub")

/** The hub answered something other than success (not 401). */
class HubHttpException(val code: Int) : IOException("The hub answered $code")

enum class HubState {
    /** Started; no sync has succeeded yet. */
    Connecting,
    Connected,

    /** The last attempt failed; retrying with backoff. The last snapshot stays in force (rule 3). */
    Offline,

    /** The hub answered 401. Credentials are cleared and the session has stopped; pair again to rejoin. */
    Revoked,

    /** [HubSession.unregister] succeeded. */
    Unregistered,
}

enum class UnregisterOutcome {
    /** The hub revoked this device; its Devices screen shows it as uninstalled. */
    Unregistered,

    /** The hub no longer accepted this device anyway. */
    AlreadyRevoked,
}

/** What the agent has not delivered yet. [accounts] is non-null only when they changed since the last delivery. */
class PendingUpload(
    val usage: List<UsageDto> = emptyList(),
    val events: List<UploadEventDto> = emptyList(),
    val accounts: List<AccountDto>? = null,
)

/** The agent's side of a sync: what to upload, and where snapshots go. Called from the session's threads. */
interface HubSyncDelegate {
    /** Takes what must go to the hub. If the upload fails, [requeue] gets it back. */
    fun takeUpload(): PendingUpload

    fun requeue(upload: PendingUpload)

    /** A new snapshot (the bundle is raw JSON for the engine). Throwing keeps the previous version and retries later. */
    fun onSnapshot(snapshot: SnapshotDto)

    fun onStateChanged(state: HubState) {}

    /** What this device enforces, sent with every upload (the hub stores it only when it changed). Null: not reported. */
    fun capabilities(): List<String>? = null
}

class HubTimings(
    val pollIntervalMillis: Long = 10_000,
    val backoffInitialMillis: Long = 1_000,
    val backoffMaxMillis: Long = 30_000,
    /** An immediate access request: if the hub does not answer in this time it is queued instead. */
    val requestTimeoutMillis: Long = 3_000,
    val syncTimeoutMillis: Long = 10_000,
    val connectTimeoutMillis: Long = 3_000,
    /** The hub's keep-alive comes every 25 s, so a silence this long means the stream is dead. */
    val streamReadTimeoutMillis: Long = 60_000,
)

/** 1 s, doubling to 30 s (HubSyncService); reset by a success. */
internal class Backoff(private val initial: Long, private val max: Long) {
    private var current = initial
    fun next(): Long = current.also { current = minOf(max, current * 2) }
    fun reset() {
        current = initial
    }
}

/**
 * The agent's live link to the hub (HubSyncService.cs): a sync loop (upload, then snapshot, immediately on a change and
 * otherwise every poll interval), an SSE listener that wakes it, queued requests, and revocation. Blocking, on its own two
 * daemon threads; no Android APIs.
 *
 * A 401 anywhere means revoked: the loops stop, the credentials and key are removed, the state becomes [HubState.Revoked].
 * (The Windows agent keeps retrying; stopping is the Android plan's behavior.) The delegate's cached snapshot is untouched: the
 * agent keeps enforcing its last settings.
 */
class HubSession private constructor(
    private val credentials: HubCredentials,
    private val credentialStore: CredentialStore,
    private val keys: DeviceKeyStore,
    private val outbox: RequestOutbox,
    private val delegate: HubSyncDelegate,
    private val timings: HubTimings,
    baseClient: OkHttpClient,
) : AutoCloseable {
    private val syncClient = baseClient.newBuilder().callTimeout(timings.syncTimeoutMillis, TimeUnit.MILLISECONDS)
        .connectTimeout(timings.connectTimeoutMillis, TimeUnit.MILLISECONDS).build()
    private val requestClient = baseClient.newBuilder().callTimeout(timings.requestTimeoutMillis, TimeUnit.MILLISECONDS)
        .connectTimeout(timings.connectTimeoutMillis, TimeUnit.MILLISECONDS).build()
    private val streamClient = baseClient.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(timings.connectTimeoutMillis, TimeUnit.MILLISECONDS)
        .readTimeout(timings.streamReadTimeoutMillis, TimeUnit.MILLISECONDS).build()
    private val dispatcher = baseClient.dispatcher
    private val hosts = credentials.hubAddresses
    @Volatile
    private var preferredHost = 0

    private val running = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)
    private val wake = Semaphore(0)
    private val threads = mutableListOf<Thread>()
    private var fullSnapshotTaken = false
    private var lastVersion = -1

    @Volatile
    var state: HubState = HubState.Connecting
        private set

    /** The last failure of the sync loop or the stream, for diagnostics. */
    @Volatile
    var lastError: Throwable? = null
        private set

    val deviceId: String get() = credentials.deviceId

    /** The version of the last snapshot handed to the delegate, or -1. */
    val snapshotVersion: Int get() = lastVersion

    fun start() {
        if (finished.get() || !running.compareAndSet(false, true)) return
        synchronized(threads) {
            threads += Thread(::syncLoop, "hub-sync").apply { isDaemon = true; start() }
            threads += Thread(::streamLoop, "hub-changes").apply { isDaemon = true; start() }
        }
    }

    /** Asks for a sync now (after local changes worth delivering quickly). */
    fun syncNow() {
        wake.release()
    }

    // ---- requests -----------------------------------------------------------------------------------------------------

    /**
     * Sends an access request now when the hub is reachable (and answers within the request timeout); otherwise queues it, and
     * the next sync delivers it. Never throws for network trouble.
     */
    fun submitRequest(draft: RequestDraft): SubmitResult {
        if (state == HubState.Connected) {
            val dto = RequestDto(
                id = "", memberId = draft.memberId, deviceId = credentials.deviceId, kind = draft.kind, target = draft.target,
                targetKey = draft.targetKey, minutes = draft.minutes, message = draft.message, createdAt = Clock.systemUTC().instant().toString(),
                status = "pending", title = draft.title, handle = draft.handle, searchQuery = draft.searchQuery,
            )
            try {
                val result = execute(requestClient, { h -> post(h, HubPaths.REQUESTS, HubJson.encodeToString(CreateRequestDto.serializer(), CreateRequestDto(dto))) }) { r ->
                    requireSuccess(r)
                    HubJson.decodeFromString(CreateRequestResult.serializer(), r.body!!.string())
                }
                return SubmitResult(
                    when (result.result) {
                        "created" -> RequestOutcome.Created
                        "merged" -> RequestOutcome.Merged
                        "rate_limited" -> RequestOutcome.RateLimited
                        else -> RequestOutcome.Cooldown
                    },
                    result.requestId,
                )
            } catch (_: HubRevokedException) {
                val queued = outbox.enqueue(draft)
                revoke()
                return SubmitResult(RequestOutcome.Queued, queued.id)
            } catch (_: IOException) {
                // Unreachable after all: queue it below.
            }
        }
        val queued = outbox.enqueue(draft)
        return SubmitResult(RequestOutcome.Queued, queued.id)
    }

    // ---- leaving ------------------------------------------------------------------------------------------------------

    /**
     * Tells the hub this device leaves (`POST /v1/unregister`), then stops and removes the credentials and key. Throws
     * [IOException] when the hub cannot be reached in [timeoutMillis]: nothing is removed then, and the hub still lists the device.
     */
    fun unregister(timeoutMillis: Long = 5_000): UnregisterOutcome {
        val client = requestClient.newBuilder().callTimeout(timeoutMillis, TimeUnit.MILLISECONDS).build()
        val outcome = try {
            execute(client, { h -> post(h, HubPaths.UNREGISTER, HubJson.encodeToString(UnregisterRequest.serializer(), UnregisterRequest(UnregisterRequest.UNINSTALL))) }) { r ->
                requireSuccess(r)
                UnregisterOutcome.Unregistered
            }
        } catch (_: HubRevokedException) {
            UnregisterOutcome.AlreadyRevoked
        }
        stopWith(HubState.Unregistered)
        return outcome
    }

    override fun close() {
        running.set(false)
        wake.release()
        dispatcher.cancelAll()
        synchronized(threads) { threads.forEach { it.interrupt() } }
        synchronized(threads) { threads.toList() }.forEach { if (it !== Thread.currentThread()) it.join(2_000) }
        dispatcher.executorService.shutdown()
        syncClient.connectionPool.evictAll()
    }

    // ---- the loops ----------------------------------------------------------------------------------------------------

    private fun syncLoop() {
        val backoff = Backoff(timings.backoffInitialMillis, timings.backoffMaxMillis)
        while (running.get()) {
            val pause: Long = try {
                syncOnce()
                setState(HubState.Connected)
                backoff.reset()
                timings.pollIntervalMillis
            } catch (_: HubRevokedException) {
                revoke()
                return
            } catch (e: Exception) {
                if (!running.get()) return
                lastError = e
                setState(HubState.Offline)
                backoff.next()
            }
            try {
                if (wake.tryAcquire(pause, TimeUnit.MILLISECONDS)) wake.drainPermits()
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun syncOnce() {
        val pending = delegate.takeUpload()
        val queued = outbox.pending()
        try {
            val dto = UploadDto(credentials.deviceId, pending.usage, pending.events, queued, pending.accounts, delegate.capabilities())
            execute(syncClient, { h -> post(h, HubPaths.UPLOAD, HubJson.encodeToString(UploadDto.serializer(), dto)) }) { requireSuccess(it) }
            outbox.delivered(queued.map { it.id })
        } catch (e: Throwable) {
            delegate.requeue(pending)
            throw e
        }

        val since = if (fullSnapshotTaken) lastVersion else -1
        val snapshot = execute(syncClient, { h -> get(h, "${HubPaths.SNAPSHOT}?since=$since") }) { r ->
            if (r.code == 204) null
            else {
                requireSuccess(r)
                HubJson.decodeFromString(SnapshotDto.serializer(), r.body!!.string())
            }
        }
        if (snapshot != null) {
            delegate.onSnapshot(snapshot)
            lastVersion = snapshot.version
        }
        fullSnapshotTaken = true
    }

    private fun streamLoop() {
        val backoff = Backoff(timings.backoffInitialMillis, timings.backoffMaxMillis)
        while (running.get()) {
            try {
                execute(streamClient, { h -> get(h, HubPaths.CHANGES) }) { r ->
                    requireSuccess(r)
                    val source = r.body!!.source()
                    var first = true
                    while (running.get()) {
                        val line = source.readUtf8Line() ?: break
                        if (first) {
                            backoff.reset()
                            first = false
                            // The hub sends nothing to catch up on when a stream (re)connects: a change made while it was
                            // down would wait for the poll. One sync now closes that gap.
                            wake.release()
                        }
                        if (line.startsWith("data:")) wake.release()
                    }
                }
            } catch (_: HubRevokedException) {
                revoke()
                return
            } catch (e: Exception) {
                if (!running.get()) return
                lastError = e
            }
            if (!running.get()) return
            try {
                Thread.sleep(backoff.next())
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    // ---- plumbing -----------------------------------------------------------------------------------------------------

    private fun get(host: String, path: String) = Request.Builder().get().url("https://$host$path").build()
    private fun post(host: String, path: String, json: String) = Request.Builder().post(json.toRequestBody(JSON)).url("https://$host$path").build()

    /**
     * Runs the request against the hub's addresses, the last one that worked first. The next address is tried only when the
     * connection fails; once the hub answers (any status) that answer is the result. 401 throws [HubRevokedException].
     */
    private fun <T> execute(client: OkHttpClient, build: (String) -> Request, read: (Response) -> T): T {
        var failure: IOException? = null
        for (i in hosts.indices) {
            val index = (preferredHost + i) % hosts.size
            val request = build(hosts[index])
            try {
                client.newCall(request).execute().use { response ->
                    if (response.code == 401) throw HubRevokedException()
                    preferredHost = index
                    return read(response)
                }
            } catch (e: HubHttpException) {
                throw e
            } catch (e: IOException) {
                failure = e
            }
        }
        throw failure ?: IOException("No hub address")
    }

    private fun requireSuccess(response: Response) {
        if (!response.isSuccessful) throw HubHttpException(response.code)
    }

    private val stateLock = Any()

    private fun setState(next: HubState) {
        synchronized(stateLock) {
            if (finished.get() || state == next) return
            state = next
        }
        delegate.onStateChanged(next)
    }

    private fun revoke() {
        if (finished.get()) return
        stopWith(HubState.Revoked)
    }

    private fun stopWith(final: HubState) {
        synchronized(stateLock) {
            if (!finished.compareAndSet(false, true)) return
            running.set(false)
            state = final
        }
        try {
            credentialStore.clear()
            keys.deleteAll()
        } finally {
            delegate.onStateChanged(final)
            wake.release()
            dispatcher.cancelAll()
        }
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /**
         * The session for the stored pairing, or null when there is none (never paired, revoked, no key, or the key and certificate
         * no longer belong together). Only a key that is present but does not match its certificate removes the stored pairing, so
         * that the user pairs again; an absent key leaves it alone ([DeviceKeyStore.activeKey] must throw, not return null, when
         * the key store cannot be read right now).
         */
        fun open(
            credentialStore: CredentialStore,
            keys: DeviceKeyStore,
            queue: RequestQueueStore,
            delegate: HubSyncDelegate,
            timings: HubTimings = HubTimings(),
            clock: Clock = Clock.systemUTC(),
        ): HubSession? {
            val credentials = credentialStore.load() ?: return null
            val key = keys.activeKey()
            val ca = CertChecks.parse(credentials.hubCaDer)
            val certificate = CertChecks.parse(credentials.clientCertificateDer)
            if (key == null) return null
            if (!certificate.publicKey.encoded.contentEquals(key.public.encoded)) {
                credentialStore.clear()
                return null
            }
            val client = HubTls.client(ca, certificate, key.private, clock)
            return HubSession(credentials, credentialStore, keys, RequestOutbox(queue, credentials.deviceId, clock), delegate, timings, client)
        }
    }
}
