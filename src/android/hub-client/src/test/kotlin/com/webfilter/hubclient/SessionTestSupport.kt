package com.webfilter.hubclient

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Fast timings so the tests do not wait for the production 10 s poll or 1-30 s backoff. */
fun testTimings(poll: Long = 60_000) = HubTimings(
    pollIntervalMillis = poll, backoffInitialMillis = 20, backoffMaxMillis = 100, requestTimeoutMillis = 2_000, syncTimeoutMillis = 5_000,
    connectTimeoutMillis = 1_000, streamReadTimeoutMillis = 5_000,
)

class RecordingDelegate : HubSyncDelegate {
    val snapshots = LinkedBlockingQueue<SnapshotDto>()
    val states = CopyOnWriteArrayList<HubState>()
    val requeued = CopyOnWriteArrayList<PendingUpload>()
    @Volatile var nextUpload: PendingUpload? = null
    @Volatile var failSnapshots = false

    @Volatile var capabilitiesToReport: List<String>? = null

    override fun capabilities(): List<String>? = capabilitiesToReport

    override fun takeUpload(): PendingUpload = nextUpload.also { nextUpload = null } ?: PendingUpload()
    override fun requeue(upload: PendingUpload) {
        requeued += upload
        nextUpload = upload
    }

    override fun onSnapshot(snapshot: SnapshotDto) {
        if (failSnapshots) throw IllegalStateException("cannot apply")
        snapshots += snapshot
    }

    override fun onStateChanged(state: HubState) {
        states += state
    }
}

/** A paired device against [hub], not yet started. */
class PairedDevice(val hub: FakeHub, val queue: RequestQueueStore = InMemoryRequestQueueStore(), deviceId: String = "android-dev-1") {
    val keys = SoftwareDeviceKeyStore()
    val credentials = InMemoryCredentialStore()
    val delegate = RecordingDelegate()

    init {
        val result = HubPairer(keys, credentials, connectTimeoutMillis = 1_000, callTimeoutMillis = 5_000)
            .pair(PairingTarget(listOf(hub.host), null, hub.displayCode()), deviceId, "Test tablet")
        check(result is PairingResult.Paired) { "pairing failed: $result" }
    }

    fun open(timings: HubTimings = testTimings()): HubSession = HubSession.open(credentials, keys, queue, delegate, timings)!!
}

fun awaitTrue(timeoutMillis: Long = 5_000, message: String = "condition", condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    while (System.nanoTime() < deadline) {
        if (condition()) return
        Thread.sleep(10)
    }
    throw AssertionError("Timed out waiting for $message")
}
