package com.webfilter.hubclient

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionTest {
    private val hub = FakeHub().start()
    private val sessions = mutableListOf<HubSession>()

    @AfterTest
    fun stop() {
        sessions.forEach { it.close() }
        hub.shutdown()
    }

    private fun started(device: PairedDevice, timings: HubTimings = testTimings()): HubSession =
        device.open(timings).also { sessions += it; it.start() }

    @Test
    fun theDelegatesCapabilitiesGoWithTheUpload() {
        val withCaps = PairedDevice(hub)
        withCaps.delegate.capabilitiesToReport = listOf("urlDomain", "urlPath")
        started(withCaps)
        assertNotNull(withCaps.delegate.snapshots.poll(5, TimeUnit.SECONDS))
        assertEquals(listOf("urlDomain", "urlPath"), hub.uploads.first().capabilities)
        assertTrue("\"capabilities\":[\"urlDomain\",\"urlPath\"]" in hub.rawUploads.first())
    }

    @Test
    fun uploadsWhatTheAgentHasThenFetchesTheSnapshotAndHandsTheBundleOverRaw() {
        val device = PairedDevice(hub)
        device.delegate.nextUpload = PendingUpload(
            usage = listOf(UsageDto("kid", "android-dev-1", listOf(100L, 101L))),
            events = listOf(UploadEventDto("e1", EventDto("blocked", "2026-11-30T10:00:00Z", memberId = "kid", deviceId = "android-dev-1", reason = "domain_blocked", url = "bad.example"))),
            accounts = listOf(AccountDto(androidAccountId(10), "Kid", isAdmin = false), AccountDto(androidAccountId(0), "Owner", isAdmin = true)),
        )
        hub.settings = buildJsonObject { put("timeZone", "Asia/Jerusalem"); put("version", 7) }
        hub.snapshotVersion = 7
        started(device)

        val snapshot = assertNotNull(device.delegate.snapshots.poll(5, TimeUnit.SECONDS))
        assertEquals(7, snapshot.version)
        assertEquals("Asia/Jerusalem", snapshot.settings.jsonObject.getValue("timeZone").jsonPrimitive.content)
        val upload = hub.uploads.first()
        assertEquals("android-dev-1", upload.deviceId)
        assertEquals(listOf(100L, 101L), upload.usage.single().minutes)
        assertEquals("e1", upload.events.single().eventId)
        assertEquals(listOf("android-user:10", "android-user:0"), upload.accounts!!.map { it.accountId })
        assertEquals(null, upload.capabilities, "an agent that reports none writes no field (a Windows agent)")
        assertTrue("capabilities" !in hub.rawUploads.first())
        // Upload comes before the snapshot, as in HubSyncService.
        val paths = hub.requests.map { it.path!! }.filter { it.startsWith("/v1/upload") || it.startsWith("/v1/snapshot") }
        assertTrue(paths.first().startsWith("/v1/upload") && paths[1].startsWith("/v1/snapshot"), paths.toString())
        assertEquals("/v1/snapshot?since=-1", paths[1])
    }

    @Test
    fun theNextSyncAsksSinceTheVersionItHasAndGetsNothingNew() {
        val device = PairedDevice(hub)
        started(device, testTimings(poll = 50))
        assertNotNull(device.delegate.snapshots.poll(5, TimeUnit.SECONDS))
        awaitTrue(message = "a second snapshot call") { hub.requests.count { it.path!!.startsWith("/v1/snapshot") } >= 3 }
        val since = hub.requests.filter { it.path!!.startsWith("/v1/snapshot") }.map { it.path }
        assertEquals("/v1/snapshot?since=-1", since[0])
        assertEquals("/v1/snapshot?since=1", since[1])
        assertTrue(device.delegate.snapshots.isEmpty(), "no second snapshot was delivered")
    }

    @Test
    fun aChangeEventTriggersASyncWithoutWaitingForThePollInterval() {
        val device = PairedDevice(hub)
        started(device, testTimings(poll = 60_000))
        assertEquals(1, device.delegate.snapshots.poll(5, TimeUnit.SECONDS)!!.version)
        awaitTrue(message = "the change stream to be open") { hub.streamConnections.get() >= 1 }

        val pushedAt = System.nanoTime()
        hub.snapshotVersion = 2
        hub.pushes.put(2)
        val second = assertNotNull(device.delegate.snapshots.poll(4, TimeUnit.SECONDS), "snapshot after the push")
        assertEquals(2, second.version)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pushedAt) < 4_000)
    }

    @Test
    fun theChangeStreamReconnectsWithBackoffAndKeepsWorkingAfterwards() {
        val device = PairedDevice(hub)
        hub.streamWaitMillis = 50
        started(device)
        // Every response ends the stream (a dropped connection from the client's point of view): it must come back by itself.
        awaitTrue(message = "three stream connections") { hub.streamConnections.get() >= 3 }
        assertEquals(1, device.delegate.snapshots.poll(5, TimeUnit.SECONDS)!!.version)
        hub.snapshotVersion = 5
        hub.pushes.put(5)
        awaitTrue(message = "the snapshot pushed after reconnects") { device.delegate.snapshots.any { it.version == 5 } }
    }

    @Test
    fun aChangeMadeWhileTheStreamWasDownIsPickedUpWhenItReconnects() {
        val device = PairedDevice(hub)
        hub.streamWaitMillis = 100
        started(device, testTimings(poll = 60_000))
        assertEquals(1, device.delegate.snapshots.poll(5, TimeUnit.SECONDS)!!.version)
        // No push at all: the hub only changed. The next (re)connected stream must wake the sync by itself.
        hub.snapshotVersion = 9
        assertEquals(9, device.delegate.snapshots.poll(4, TimeUnit.SECONDS)?.version)
    }

    @Test
    fun goesOfflineWhenTheHubFailsAndRecoversByItself() {
        val device = PairedDevice(hub)
        started(device, testTimings(poll = 50))
        assertEquals(1, device.delegate.snapshots.poll(5, TimeUnit.SECONDS)!!.version)
        awaitTrue { device.delegate.states.contains(HubState.Connected) }

        hub.failAllWith = 503
        hub.snapshotVersion = 2
        awaitTrue(message = "offline") { device.delegate.states.contains(HubState.Offline) }
        hub.failAllWith = null
        assertEquals(2, device.delegate.snapshots.poll(5, TimeUnit.SECONDS)!!.version)
        awaitTrue { device.delegate.states.last() == HubState.Connected }
    }

    @Test
    fun anUploadThatFailsGoesBackToTheAgentAndIsSentAgain() {
        val device = PairedDevice(hub)
        hub.failAllWith = 500
        device.delegate.nextUpload = PendingUpload(usage = listOf(UsageDto("kid", "android-dev-1", listOf(5L))))
        started(device)
        awaitTrue(message = "requeue") { device.delegate.requeued.isNotEmpty() }
        hub.failAllWith = null
        awaitTrue(message = "the upload to arrive") { hub.uploads.any { u -> u.usage.any { it.minutes == listOf(5L) } } }
    }

    @Test
    fun aSnapshotTheAgentCouldNotApplyIsFetchedAgain() {
        val device = PairedDevice(hub)
        device.delegate.failSnapshots = true
        started(device)
        awaitTrue(message = "two snapshot attempts") { hub.requests.count { it.path == "/v1/snapshot?since=-1" } >= 2 }
        device.delegate.failSnapshots = false
        assertEquals(1, device.delegate.snapshots.poll(5, TimeUnit.SECONDS)!!.version)
    }

    @Test
    fun usesTheNextHubAddressWhenTheFirstIsDownAndRemembersTheOneThatWorked() {
        val device = PairedDevice(hub)
        val paired = device.credentials.load()!!
        device.credentials.save(HubCredentials(paired.hubId, listOf("127.0.0.1:1", hub.host), paired.deviceId, paired.hubCaDer, paired.clientCertificateDer))
        started(device, testTimings(poll = 30))
        assertEquals(1, device.delegate.snapshots.poll(5, TimeUnit.SECONDS)!!.version)
        awaitTrue(message = "more syncs") { hub.requests.count { it.path!!.startsWith("/v1/upload") } >= 3 }
        assertEquals(HubState.Connected, device.delegate.states.last())
    }

    // ---- revocation ---------------------------------------------------------------------------------------------------

    @Test
    fun a401MeansRevokedStopsEverythingAndClearsTheCredentials() {
        val device = PairedDevice(hub)
        val session = started(device, testTimings(poll = 30))
        assertEquals(1, device.delegate.snapshots.poll(5, TimeUnit.SECONDS)!!.version)
        awaitTrue { session.state == HubState.Connected }
        assertNotNull(device.credentials.load())

        hub.revokeAll()
        awaitTrue(message = "revoked") { session.state == HubState.Revoked }
        assertNull(device.credentials.load(), "credentials cleared")
        assertNull(device.keys.activeKey(), "key removed")
        assertEquals(HubState.Revoked, device.delegate.states.last())
        // Nothing more is sent.
        Thread.sleep(150)
        val seen = hub.requests.size
        Thread.sleep(300)
        assertEquals(seen, hub.requests.size, "no requests after revocation")
        // And nothing opens from the cleared pairing.
        assertNull(HubSession.open(device.credentials, device.keys, device.queue, device.delegate))
    }

    @Test
    fun theLastSnapshotStaysWithTheAgentWhenItIsRevoked() {
        // The module never drops what it delivered: the agent keeps enforcing its last settings (rule 3).
        val device = PairedDevice(hub)
        val session = started(device, testTimings(poll = 30))
        val delivered = device.delegate.snapshots.poll(5, TimeUnit.SECONDS)
        assertNotNull(delivered)
        hub.revokeAll()
        awaitTrue { session.state == HubState.Revoked }
        assertEquals(1, session.snapshotVersion)
    }

    @Test
    fun aKeyThatDoesNotMatchTheCertificateIsNotAPairing() {
        val device = PairedDevice(hub)
        device.keys.createPendingKey()
        device.keys.commitPending() // another key than the certificate was issued for
        assertNull(HubSession.open(device.credentials, device.keys, device.queue, device.delegate))
        assertNull(device.credentials.load(), "the half-pairing is removed")
    }

    @Test
    fun anAbsentKeyDoesNotWipeTheStoredPairing() {
        val device = PairedDevice(hub)
        device.keys.deleteAll()
        assertNull(HubSession.open(device.credentials, device.keys, device.queue, device.delegate))
        assertNotNull(device.credentials.load(), "kept: the key may only be unreadable right now")
    }

    // ---- unregister ---------------------------------------------------------------------------------------------------

    @Test
    fun unregisterTellsTheHubThenRemovesEverythingLocal() {
        val device = PairedDevice(hub)
        val session = started(device, testTimings(poll = 30))
        awaitTrue { session.state == HubState.Connected }

        assertEquals(UnregisterOutcome.Unregistered, session.unregister())
        assertEquals(listOf("android-dev-1"), hub.unregistered)
        assertNull(device.credentials.load())
        assertNull(device.keys.activeKey())
        assertEquals(HubState.Unregistered, session.state)
        val body = hub.requests.last { it.path == "/v1/unregister" }
        assertEquals("POST", body.method)
    }

    @Test
    fun unregisterWhenAParentAlreadyRevokedTheDeviceStillCleansUp() {
        val device = PairedDevice(hub)
        val session = device.open().also { sessions += it } // not started: no loop notices the revocation first
        hub.revokeAll()
        assertEquals(UnregisterOutcome.AlreadyRevoked, session.unregister())
        assertNull(device.credentials.load())
    }

    @Test
    fun unregisterWithAnUnreachableHubFailsAndKeepsTheCredentialsForALaterTry() {
        val device = PairedDevice(hub)
        val paired = device.credentials.load()!!
        device.credentials.save(HubCredentials(paired.hubId, listOf("127.0.0.1:1"), paired.deviceId, paired.hubCaDer, paired.clientCertificateDer))
        val session = device.open().also { sessions += it }
        val failure = runCatching { session.unregister(timeoutMillis = 1_000) }.exceptionOrNull()
        assertTrue(failure is java.io.IOException, failure.toString())
        assertNotNull(device.credentials.load())
        assertNotNull(device.keys.activeKey())
        assertFalse(hub.unregistered.isNotEmpty())
    }

    @Test
    fun wireJsonMatchesTheCSharpShape() {
        // The C# records are positional: a missing list is null and the hub throws, so every list must be written.
        val empty = Json.parseToJsonElement(HubJson.encodeToString(UploadDto.serializer(), UploadDto("d"))).jsonObject
        assertEquals(setOf("deviceId", "usage", "events", "queuedRequests"), empty.keys)
        val withCaps = Json.parseToJsonElement(HubJson.encodeToString(UploadDto.serializer(), UploadDto("d", capabilities = listOf("urlDomain", "urlPath")))).jsonObject
        assertEquals(setOf("deviceId", "usage", "events", "queuedRequests", "capabilities"), withCaps.keys)
        assertEquals("""["urlDomain","urlPath"]""", withCaps.getValue("capabilities").toString())
        val account = Json.parseToJsonElement(HubJson.encodeToString(AccountDto.serializer(), AccountDto("android-user:10", "Kid", isAdmin = false))).jsonObject
        assertEquals(setOf("accountId", "name", "isAdmin"), account.keys, "member (null) and guest (false) are not written")
        val request = Json.parseToJsonElement(HubJson.encodeToString(RequestDto.serializer(), RequestDto("", "kid", "d", "app", "Com.Foo", "com.foo", null, null, "2026-11-30T10:00:00Z", "pending"))).jsonObject
        assertEquals(setOf("id", "memberId", "deviceId", "kind", "target", "targetKey", "createdAt", "status"), request.keys)
        val parsed: JsonObject = Json.parseToJsonElement("""{"version":3,"settings":{"a":1},"runtime":{"kid":{"grants":[{"localDate":"2026-11-30","extraMinutes":10}]}},"usage":[],"somethingNew":1}""").jsonObject
        assertEquals(3, HubJson.decodeFromString(SnapshotDto.serializer(), parsed.toString()).version)
    }
}
