package com.webfilter.hubclient

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * End to end against the REAL C# hub (FamilyService + HubServer, unmodified), in a process started from tools/RealHub.cs with
 * all its state in a temp folder. Opt-in because it needs the .NET 10 SDK and a first build of the hub (about a minute):
 *
 *     WEBFILTER_REAL_HUB=1 ./gradlew :hub-client:test --tests '*RealHubTest' --no-daemon
 *
 * Without the variable the test is skipped (and says so).
 */
class RealHubTest {
    private var process: Process? = null
    private var out: BufferedReader? = null
    private var input: BufferedWriter? = null
    private val dataDir = Files.createTempDirectory("hub-client-real-hub").toFile()
    private val sessions = mutableListOf<HubSession>()

    @AfterTest
    fun stop() {
        sessions.forEach { it.close() }
        runCatching { input?.apply { write("quit\n"); flush() } }
        process?.let { if (!it.waitFor(15, TimeUnit.SECONDS)) it.destroyForcibly() }
        dataDir.deleteRecursively()
    }

    private fun command(text: String, expectPrefix: String): String {
        input!!.write(text + "\n")
        input!!.flush()
        return readUntil(expectPrefix)
    }

    private fun readUntil(prefix: String): String {
        while (true) {
            val line = out!!.readLine() ?: error("the hub harness exited (see ${File(dataDir, "stderr.log")})")
            if (line.startsWith(prefix)) return line.removePrefix(prefix).trim()
        }
    }

    @Test
    fun pairsSyncsReceivesPushesSendsRequestsAndLeavesAgainstTheRealHub() {
        assumeTrue(System.getenv("WEBFILTER_REAL_HUB") == "1", "set WEBFILTER_REAL_HUB=1 to run against the real C# hub")
        val project = File(".").canonicalFile // the :hub-client directory
        val bundle = File(project, "../../../tests/simulation/fixtures/family-base.json").canonicalFile
        check(bundle.exists()) { "fixture not found: $bundle" }
        process = ProcessBuilder("dotnet", "run", File(project, "tools/RealHub.cs").path, "--", dataDir.path, bundle.path)
            .redirectError(File(dataDir, "stderr.log")).start()
        out = process!!.inputStream.bufferedReader()
        input = process!!.outputStream.bufferedWriter()
        val ready = Regex("""port=(\d+) code=(\S+)""").matchEntire(readUntil("READY "))!!
        val host = "127.0.0.1:${ready.groupValues[1]}"

        // ---- pairing by the code the hub shows ----
        val keys = SoftwareDeviceKeyStore()
        val credentials = InMemoryCredentialStore()
        val result = HubPairer(keys, credentials).pair(PairingTarget(listOf(host), "Parents-PC", ready.groupValues[2]), "android-e2e", "Emulator")
        assertIs<PairingResult.Paired>(result, result.toString())

        // ---- sync: upload (accounts) and the snapshot with the family bundle ----
        val delegate = RecordingDelegate()
        delegate.nextUpload = PendingUpload(accounts = listOf(AccountDto(androidAccountId(10), "Kid", isAdmin = false)))
        val session = HubSession.open(credentials, keys, InMemoryRequestQueueStore(), delegate, testTimings(poll = 60_000))!!.also { sessions += it }
        session.start()
        val first = delegate.snapshots.poll(30, TimeUnit.SECONDS) ?: error("no snapshot from the real hub")
        val members = first.settings.jsonObject.getValue("members").jsonArray
        assertTrue(members.any { it.jsonObject.getValue("id").jsonPrimitive.content == "noa" })
        awaitTrue(message = "connected") { session.state == HubState.Connected }
        val devices = Json.parseToJsonElement(command("devices", "DEVICES ")) as JsonArray
        val me = devices.single { it.jsonObject.getValue("id").jsonPrimitive.content == "android-e2e" }.jsonObject
        assertEquals("android", me.getValue("os").jsonPrimitive.content)
        assertEquals("true", me.getValue("lastSeen").jsonPrimitive.content, "the hub saw this device")

        // ---- a settings change reaches the device through the real SSE stream, well inside the 5 s of the A2 exit criterion ----
        Thread.sleep(1_000) // let the change stream open
        val before = System.nanoTime()
        command("push", "PUSHED ")
        val pushed = delegate.snapshots.poll(10, TimeUnit.SECONDS) ?: error("the push did not arrive")
        val millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before)
        assertTrue(pushed.version > first.version)
        println("A2-real-hub: settings change reached the client in $millis ms")
        assertTrue(millis < 5_000, "took $millis ms")

        // The bundle lists this device as Android, with its account unlinked (a parent links it on the "new account" card).
        val device = pushed.settings.jsonObject.getValue("devices").jsonArray.single { it.jsonObject.getValue("id").jsonPrimitive.content == "android-e2e" }.jsonObject
        assertEquals("android", device.getValue("os").jsonPrimitive.content)
        val account = device.getValue("accounts").jsonArray.single().jsonObject
        assertEquals("android-user:10", account.getValue("accountId").jsonPrimitive.content)
        assertNull(account["member"]?.takeUnless { it is kotlinx.serialization.json.JsonNull })

        // ---- an access request, sent at once ----
        val sent = session.submitRequest(RequestDraft.forApp("noa", "Com.Example.Game", "please"))
        assertEquals(RequestOutcome.Created, sent.outcome)

        // ---- a parent revokes the device: 401 everywhere, credentials gone ----
        assertEquals("True", command("revoke android-e2e", "REVOKED "))
        session.syncNow()
        awaitTrue(message = "revoked by the real hub") { session.state == HubState.Revoked }
        assertNull(credentials.load())

        // ---- pairing again (a new code) and leaving by itself ----
        val code = command("newcode", "CODE ")
        assertIs<PairingResult.Paired>(HubPairer(keys, credentials).pair(PairingTarget(listOf(host), null, code), "android-e2e", "Emulator"))
        val again = HubSession.open(credentials, keys, InMemoryRequestQueueStore(), RecordingDelegate(), testTimings())!!.also { sessions += it }
        assertEquals(UnregisterOutcome.Unregistered, again.unregister())
        assertNull(credentials.load())
        val after = Json.parseToJsonElement(command("devices", "DEVICES ")).jsonArray.single { it.jsonObject.getValue("id").jsonPrimitive.content == "android-e2e" }.jsonObject
        assertEquals("true", after.getValue("revoked").jsonPrimitive.content)
        assertEquals("uninstall", after.getValue("revokedReason").jsonPrimitive.content)
    }
}
