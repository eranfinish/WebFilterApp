package com.webfilter.agent

import com.webfilter.agent.child.ChildPolicyStore
import com.webfilter.agent.link.DurableFile
import com.webfilter.agent.link.FileCredentialStore
import com.webfilter.agent.link.KeyBackend
import com.webfilter.agent.link.SlotKeyStore
import com.webfilter.agent.ui.PairInput
import com.webfilter.hubclient.HubCredentials
import com.webfilter.hubclient.PairingFailure
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinkStoresTest {
    private val dir: File = Files.createTempDirectory("link-stores").toFile()

    @AfterTest fun cleanup() { dir.deleteRecursively() }

    @Test fun credentialsRoundTripAndClear() {
        val store = FileCredentialStore(File(dir, "c.json"))
        assertNull(store.load())
        val c = HubCredentials("hub-1", listOf("192.168.1.5:47800", "[::1]:47800"), "android-x", byteArrayOf(1, 2, 3), byteArrayOf(9, 8, 7, 0, -1))
        store.save(c)
        val back = FileCredentialStore(File(dir, "c.json")).load()!!
        assertEquals(c.hubId, back.hubId)
        assertEquals(c.hubAddresses, back.hubAddresses)
        assertEquals(c.deviceId, back.deviceId)
        assertContentEquals(c.hubCaDer, back.hubCaDer)
        assertContentEquals(c.clientCertificateDer, back.clientCertificateDer)
        store.clear()
        assertNull(store.load())
    }

    @Test fun aSaveReplacesTheOldContentWholeAndLeavesNoTempFile() {
        val f = File(dir, "x.json")
        DurableFile.write(f, "old old old old old")
        DurableFile.write(f, "new")
        assertEquals("new", f.readText())
        assertTrue(dir.list()!!.none { it.endsWith(".tmp") })
    }

    @Test fun aFailedWriteLeavesTheOldFileAlone() {
        val f = File(dir, "keep.json")
        DurableFile.write(f, "good")
        // the temp path is a directory: the write must fail and not touch the target
        File(dir, "keep.json.tmp").mkdir()
        assertFailsWith<IOException> { DurableFile.write(f, "bad") }
        assertEquals("good", f.readText())
    }

    @Test fun childPolicyStoreReadsBackAndTreatsGarbageAsNoPolicy() {
        val store = ChildPolicyStore(File(dir, "p.json"))
        assertNull(store.load())
        store.save(com.webfilter.agent.child.ChildPolicyBuilder.build(TestBundles.snapshot(), TestBundles.DEVICE, TestBundles.NOA).toJson())
        assertEquals("noa", store.load()!!.memberId)
        File(dir, "p.json").writeText("garbage")
        assertNull(store.load())
    }

    // ---- keys ----

    /** A software stand-in for AndroidKeyStore: the real one is exercised on a device (KeyStoreDeviceTest). */
    private class FakeBackend : KeyBackend {
        val keys = LinkedHashMap<String, KeyPair>()
        var failLoad = false
        override fun generate(alias: String): KeyPair {
            val g = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            return g.generateKeyPair().also { keys[alias] = it }
        }
        override fun load(alias: String): KeyPair? {
            if (failLoad) throw java.security.KeyStoreException("locked")
            return keys[alias]
        }
        override fun delete(alias: String) { keys.remove(alias) }
        override fun aliases(): List<String> = keys.keys.toList()
    }

    private val backend = FakeBackend()
    private var n = 0
    private fun slots() = SlotKeyStore(backend, File(dir, "slots.json")) { "wf-hub-${++n}" }

    @Test fun noKeyAtFirst() {
        assertNull(slots().activeKey())
    }

    @Test fun aKeyIsActiveOnlyAfterCommit() {
        val s = slots()
        val k = s.createPendingKey()
        assertNull(s.activeKey(), "a pending key is not the pairing's key")
        s.commitPending()
        assertEquals(k.public, s.activeKey()!!.public)
        assertEquals(listOf("wf-hub-1"), backend.aliases())
    }

    @Test fun aFailedPairingNeverReplacesTheKeyOfAWorkingOne() {
        val s = slots()
        val good = s.createPendingKey()
        s.commitPending()
        val pending = s.createPendingKey()
        assertNotEquals(good.public, pending.public)
        s.discardPending()
        assertEquals(good.public, s.activeKey()!!.public)
        assertEquals(listOf("wf-hub-1"), backend.aliases(), "the discarded key is gone from the keystore")
    }

    @Test fun commitReplacesTheOldKeyAndDeletesIt() {
        val s = slots()
        s.createPendingKey(); s.commitPending()
        val second = s.createPendingKey()
        s.commitPending()
        assertEquals(second.public, s.activeKey()!!.public)
        assertEquals(listOf("wf-hub-2"), backend.aliases())
    }

    @Test fun theChoiceSurvivesARestartOfTheStore() {
        val first = slots()
        val k = first.createPendingKey(); first.commitPending()
        assertEquals(k.public, slots().activeKey()!!.public)
    }

    @Test fun aCrashAfterGeneratingBeforeRecordingLeavesNoOrphan() {
        val s = slots()
        s.createPendingKey(); s.commitPending()
        backend.generate("wf-hub-orphan") // the process died here
        s.createPendingKey()
        assertTrue("wf-hub-orphan" !in backend.aliases())
    }

    @Test fun commitWithoutAPendingKeyIsAnError() {
        assertFailsWith<IllegalStateException> { slots().commitPending() }
    }

    @Test fun anUnreadableKeystoreThrowsInsteadOfPretendingTheKeyIsAbsent() {
        val s = slots()
        s.createPendingKey(); s.commitPending()
        backend.failLoad = true
        assertFailsWith<java.security.KeyStoreException> { s.activeKey() }
    }

    @Test fun aKeyThatIsRecordedButGoneIsAbsent() {
        val s = slots()
        s.createPendingKey(); s.commitPending()
        backend.keys.clear()
        assertNull(s.activeKey())
    }

    @Test fun deleteAllRemovesEveryKeyOfOurs() {
        val s = slots()
        s.createPendingKey(); s.commitPending(); s.createPendingKey()
        backend.generate("someone-elses")
        s.deleteAll()
        assertEquals(listOf("someone-elses"), backend.aliases())
        assertNull(s.activeKey())
    }

    // ---- what the pairing screen accepts ----

    @Test fun theQrOfTheParentsComputerIsParsedByTheHubClient() {
        val ok = PairInput.fromQr("webfilter://pair?h=192.168.1.5,10.0.0.2,Parents-PC&p=47800&c=ABCD-EFGH-JKMN")
        assertIs<PairInput.Parsed.Ok>(ok)
        assertEquals(listOf("192.168.1.5:47800", "10.0.0.2:47800"), ok.target.hosts)
        assertEquals("Parents-PC", ok.target.hubName)
    }

    @Test fun somethingThatIsNotOurQrIsRejectedWithAMessage() {
        for (text in listOf("https://example.com", "webfilter://pair?h=1.2.3.4&p=47800", "webfilter://pair?c=ABCD-EFGH-JKMN", "", null))
            assertIs<PairInput.Parsed.Bad>(PairInput.fromQr(text))
        assertEquals(R.string.pair_scan_bad, (PairInput.fromQr("x") as PairInput.Parsed.Bad).messageRes)
    }

    @Test fun typedAddressAndCode() {
        val ok = PairInput.fromManual(" 192.168.1.5 ", "abcd efgh jkmn")
        assertIs<PairInput.Parsed.Ok>(ok)
        assertEquals(listOf("192.168.1.5:47800"), ok.target.hosts)
        assertIs<PairInput.Parsed.Bad>(PairInput.fromManual("", "ABCD-EFGH-JKMN"))
        assertIs<PairInput.Parsed.Bad>(PairInput.fromManual("192.168.1.5", "short"))
        assertIs<PairInput.Parsed.Bad>(PairInput.fromManual("192.168.1.5:99999", "ABCD-EFGH-JKMN"))
    }

    @Test fun everyPairingFailureHasItsOwnHebrewMessage() {
        val res = PairingFailure.entries.map { PairInput.messageFor(it) }
        assertEquals(res.size, res.toSet().size)
        assertNotNull(res.firstOrNull())
    }
}
