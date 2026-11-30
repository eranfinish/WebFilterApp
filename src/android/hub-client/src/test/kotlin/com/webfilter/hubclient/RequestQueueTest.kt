package com.webfilter.hubclient

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RequestQueueTest {
    private val hub = FakeHub().start()
    private val sessions = mutableListOf<HubSession>()
    private val dir = Files.createTempDirectory("hub-client-queue").toFile()

    @AfterTest
    fun stop() {
        sessions.forEach { it.close() }
        hub.shutdown()
        dir.deleteRecursively()
    }

    private fun started(device: PairedDevice, poll: Long = 60_000): HubSession =
        device.open(testTimings(poll)).also { sessions += it; it.start() }

    private fun connected(device: PairedDevice): HubSession = started(device).also { awaitTrue(message = "connected") { it.state == HubState.Connected } }

    @Test
    fun sendsARequestAtOnceWhenTheHubIsReachable() {
        val device = PairedDevice(hub)
        val session = connected(device)
        val result = session.submitRequest(RequestDraft.forApp("kid", "Com.Example.Game", message = "please"))
        assertEquals(RequestOutcome.Created, result.outcome)
        assertEquals("hub-req-1", result.requestId)
        val sent = hub.createdRequests.single()
        assertEquals("app", sent.kind)
        assertEquals("kid", sent.memberId)
        assertEquals("android-dev-1", sent.deviceId)
        assertEquals("Com.Example.Game", sent.target)
        assertEquals("com.example.game", sent.targetKey, "the app's TargetKey is the lower-case package name")
        assertEquals("please", sent.message)
    }

    @Test
    fun mapsTheHubsOtherAnswers() {
        val device = PairedDevice(hub)
        val session = connected(device)
        for ((wire, outcome) in listOf("merged" to RequestOutcome.Merged, "rate_limited" to RequestOutcome.RateLimited, "cooldown" to RequestOutcome.Cooldown)) {
            hub.createRequestResult = CreateRequestResult(wire, "r")
            assertEquals(outcome, session.submitRequest(RequestDraft.forApp("kid", "a.b")).outcome)
        }
    }

    @Test
    fun queuesWhileTheHubIsUnreachableAndDeliversInTheNextSync() {
        val device = PairedDevice(hub)
        hub.failAllWith = 503
        val session = started(device, poll = 40)
        awaitTrue(message = "offline") { session.state == HubState.Offline }

        val result = session.submitRequest(RequestDraft("kid", "url", "example.org", "example.org", message = "school"))
        assertEquals(RequestOutcome.Queued, result.outcome)
        assertEquals("android-dev-1-q1", result.requestId)
        assertTrue(hub.createdRequests.isEmpty())

        hub.failAllWith = null
        awaitTrue(message = "the queued request to reach the hub") { hub.uploads.any { it.queuedRequests.isNotEmpty() } }
        val delivered = hub.uploads.first { it.queuedRequests.isNotEmpty() }.queuedRequests.single()
        assertEquals("android-dev-1-q1", delivered.id)
        assertEquals("example.org", delivered.targetKey)
        assertEquals("pending", delivered.status)
        // Delivered once: later uploads no longer carry it.
        awaitTrue { hub.uploads.size > hub.uploads.indexOfFirst { it.queuedRequests.isNotEmpty() } + 2 }
        assertEquals(1, hub.uploads.count { it.queuedRequests.isNotEmpty() })
    }

    @Test
    fun aRequestForTheSameTargetMergesIntoTheQueuedOne() {
        val device = PairedDevice(hub)
        val session = device.open().also { sessions += it } // never connected: everything queues
        val first = session.submitRequest(RequestDraft("kid", "app", "a.b", "a.b"))
        val second = session.submitRequest(RequestDraft("kid", "app", "a.b", "a.b"))
        val other = session.submitRequest(RequestDraft("kid", "app", "c.d", "c.d"))
        assertEquals(first.requestId, second.requestId)
        assertEquals("android-dev-1-q2", other.requestId)
    }

    @Test
    fun queuedRequestsSurviveARestartOfTheAgent() {
        val file = dir.resolve("outbox.json")
        val device = PairedDevice(hub, queue = FileRequestQueueStore(file))
        hub.failAllWith = 503
        val first = device.open(testTimings()).also { sessions += it }
        first.start()
        awaitTrue { first.state == HubState.Offline }
        assertEquals("android-dev-1-q1", first.submitRequest(RequestDraft("kid", "youtube", "UC123", "UC123", title = "Channel")).requestId)
        first.close() // the process dies here
        assertTrue(file.exists())

        hub.failAllWith = null
        val restartedQueue = FileRequestQueueStore(file)
        assertEquals(1, restartedQueue.load().requests.size)
        val second = HubSession.open(device.credentials, device.keys, restartedQueue, device.delegate, testTimings())!!.also { sessions += it }
        // The counter survived too: a new request does not reuse q1.
        assertEquals("android-dev-1-q2", second.submitRequest(RequestDraft("kid", "url", "x.org", "x.org")).requestId)
        second.start()
        awaitTrue(message = "both queued requests delivered") { hub.uploads.flatMap { it.queuedRequests }.map { it.id }.toSet() == setOf("android-dev-1-q1", "android-dev-1-q2") }
        val youtube = hub.uploads.flatMap { it.queuedRequests }.first { it.id == "android-dev-1-q1" }
        assertEquals("Channel", youtube.title)
        awaitTrue(message = "queue emptied") { restartedQueue.load().requests.isEmpty() }
    }

    @Test
    fun aRequestWhoseSendFailsMidWayIsQueuedNotLost() {
        val device = PairedDevice(hub)
        val session = connected(device)
        hub.failAllWith = 500 // the hub answers errors although the last sync was fine
        val result = session.submitRequest(RequestDraft.forApp("kid", "a.b"))
        assertEquals(RequestOutcome.Queued, result.outcome)
        hub.failAllWith = null
        session.syncNow()
        awaitTrue(message = "delivery") { hub.uploads.any { u -> u.queuedRequests.any { it.id == result.requestId } } }
    }

    @Test
    fun a401WhileSendingAQueuedRequestRevokesButKeepsTheRequest() {
        val file = dir.resolve("outbox2.json")
        val device = PairedDevice(hub, queue = FileRequestQueueStore(file))
        val session = connected(device)
        hub.revokeAll()
        val result = session.submitRequest(RequestDraft.forApp("kid", "a.b"))
        assertEquals(RequestOutcome.Queued, result.outcome)
        awaitTrue { session.state == HubState.Revoked }
        assertNull(device.credentials.load())
        assertEquals(1, FileRequestQueueStore(file).load().requests.size, "the request waits for a new pairing")
        assertNotNull(result.requestId)
    }
}
