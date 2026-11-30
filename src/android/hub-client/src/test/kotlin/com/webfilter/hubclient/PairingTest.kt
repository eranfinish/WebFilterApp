package com.webfilter.hubclient

import org.bouncycastle.pkcs.PKCS10CertificationRequest
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PairingTest {
    private val hubs = mutableListOf<FakeHub>()
    private val keys = SoftwareDeviceKeyStore()
    private val store = InMemoryCredentialStore()

    @AfterTest
    fun stop() = hubs.forEach { it.shutdown() }

    private fun hub(configure: () -> FakeHub = { FakeHub() }) = configure().start().also { hubs += it }

    private fun pairer() = HubPairer(keys, store, connectTimeoutMillis = 1_000, callTimeoutMillis = 5_000)

    private fun assertNothingKept() {
        assertNull(store.load(), "no credentials")
        assertNull(keys.activeKey(), "no active key")
    }

    @Test
    fun pairsByCodeAndKeepsTheHubsCaTheClientCertificateAndTheKey() {
        val hub = hub()
        val result = pairer().pair(PairingTarget(listOf(hub.host), "Parents-PC", hub.displayCode()), "android-dev-1", "Kids tablet")

        val credentials = assertIs<PairingResult.Paired>(result).credentials
        assertEquals("test-hub", credentials.hubId)
        assertEquals(listOf(hub.host), credentials.hubAddresses)
        assertEquals("android-dev-1", credentials.deviceId)
        assertEquals(credentials.hubCaDer.toList(), hub.ca.certificate.encoded.toList())
        assertNotNull(store.load())
        val key = assertNotNull(keys.activeKey())
        assertContentEquals(key.public.encoded, CertChecks.parse(credentials.clientCertificateDer).publicKey.encoded)

        val request = hub.pairRequests.single()
        assertEquals("android", request.os)
        assertEquals("android-dev-1", request.deviceId)
        assertEquals("Kids tablet", request.deviceName)
        val csr = PKCS10CertificationRequest(Base64.getDecoder().decode(request.csrBase64))
        assertEquals("CN=device:android-dev-1", csr.subject.toString())
        assertEquals("1.2.840.10045.4.3.2", csr.signatureAlgorithm.algorithm.id) // ecdsa-with-SHA256
    }

    @Test
    fun theCodeCanBeTypedInAnyCaseWithDashes() {
        val hub = hub()
        val result = pairer().pair(PairingTarget.manual(hub.host, hub.displayCode().lowercase()), "d", "n")
        assertIs<PairingResult.Paired>(result)
    }

    @Test
    fun aWrongCodeIsRefusedAndNothingIsKept() {
        val hub = hub()
        val result = pairer().pair(PairingTarget(listOf(hub.host), null, "ZZZZ-ZZZZ-ZZZZ"), "d", "n")
        assertEquals(PairingFailure.CodeRefused, assertIs<PairingResult.Failed>(result).reason)
        assertNothingKept()
        assertEquals(0, hub.deviceCount)
    }

    @Test
    fun aCodeWorksOnce() {
        val hub = hub()
        assertIs<PairingResult.Paired>(pairer().pair(PairingTarget(listOf(hub.host), null, hub.displayCode()), "d1", "n"))
        val second = pairer().pair(PairingTarget(listOf(hub.host), null, hub.displayCode()), "d2", "n")
        assertEquals(PairingFailure.CodeRefused, assertIs<PairingResult.Failed>(second).reason)
    }

    @Test
    fun aFailedPairingDoesNotReplaceTheKeyOfAWorkingOne() {
        val hub = hub()
        assertIs<PairingResult.Paired>(pairer().pair(PairingTarget(listOf(hub.host), null, hub.displayCode()), "d", "n"))
        val before = keys.activeKey()!!.public.encoded
        val second = pairer().pair(PairingTarget(listOf(hub.host), null, "ZZZZ-ZZZZ-ZZZZ"), "d", "n")
        assertIs<PairingResult.Failed>(second)
        assertContentEquals(before, keys.activeKey()!!.public.encoded)
        assertNotNull(store.load())
    }

    @Test
    fun aHubThatCannotProveTheCodeIsRefused() {
        val hub = hub { FakeHub().also { it.hubProofOverride = Base64.getEncoder().encodeToString(ByteArray(32)) } }
        val result = pairer().pair(PairingTarget(listOf(hub.host), null, hub.displayCode()), "d", "n")
        assertEquals(PairingFailure.HubCannotProveCode, assertIs<PairingResult.Failed>(result).reason)
        assertNothingKept()
    }

    @Test
    fun aCaThatDoesNotVouchForTheServerCertificateIsRefusedEvenWithAValidProof() {
        val other = TestPki.authority(name = "Someone else's CA")
        // The proof is computed over the substituted CA, so only the certificate checks can catch it.
        val hub = hub { FakeHub().also { it.caOverrideForResponse = other.certificate } }
        val result = pairer().pair(PairingTarget(listOf(hub.host), null, hub.displayCode()), "d", "n")
        assertEquals(PairingFailure.CertificateRejected, assertIs<PairingResult.Failed>(result).reason)
        assertNothingKept()
    }

    @Test
    fun aServerCertificateWithoutServerAuthIsRefusedBeforeAnythingIsSent() {
        for (eku in listOf(null, listOf(TestPki.CLIENT_AUTH))) {
            val hub = hub { FakeHub(serverEku = eku) }
            val result = pairer().pair(PairingTarget(listOf(hub.host), null, hub.displayCode()), "d", "n")
            assertEquals(PairingFailure.CertificateRejected, assertIs<PairingResult.Failed>(result).reason, "eku=$eku")
            assertTrue(hub.pairRequests.isEmpty(), "the code proof must not be sent to such a server")
            assertNothingKept()
        }
    }

    @Test
    fun triesTheAddressesInOrderAndMovesOnOnlyWhenConnectingFails() {
        val hub = hub()
        val dead = "127.0.0.1:1"
        val result = pairer().pair(PairingTarget(listOf(dead, hub.host), null, hub.displayCode()), "d", "n")
        val credentials = assertIs<PairingResult.Paired>(result).credentials
        assertEquals(listOf(hub.host, dead), credentials.hubAddresses, "the address that worked comes first")
    }

    @Test
    fun doesNotTryTheNextAddressAfterTheFirstOneRefusedTheCode() {
        val first = hub()
        val second = hub()
        val result = pairer().pair(PairingTarget(listOf(first.host, second.host), null, second.displayCode().replace("A", "B")), "d", "n")
        assertEquals(PairingFailure.CodeRefused, assertIs<PairingResult.Failed>(result).reason)
        assertTrue(second.pairRequests.isEmpty())
    }

    @Test
    fun stopsAtTheFirstAddressThatWorks() {
        val first = hub()
        val second = hub { FakeHub(code = first.code) }
        val result = pairer().pair(PairingTarget(listOf(first.host, second.host), null, first.displayCode()), "d", "n")
        assertEquals(listOf(first.host, second.host), assertIs<PairingResult.Paired>(result).credentials.hubAddresses)
        assertTrue(second.pairRequests.isEmpty())
    }

    @Test
    fun reportsAnUnreachableHub() {
        val result = pairer().pair(PairingTarget(listOf("127.0.0.1:1", "127.0.0.1:2"), null, "ABCD-EFGH-JKMN"), "d", "n")
        assertEquals(PairingFailure.Unreachable, assertIs<PairingResult.Failed>(result).reason)
        assertNothingKept()
    }

    @Test
    fun theServerCertificateIsPinnedForTheWholePairingAttempt() {
        val clock = java.time.Clock.systemUTC()
        val trust = PairingTrust(clock)
        val ca = TestPki.authority()
        fun leaf(): java.security.cert.X509Certificate = TestPki.issue(ca, "hub", TestPki.keyPair().public, listOf(TestPki.SERVER_AUTH))
        val first = leaf()
        trust.checkServerTrusted(arrayOf(first, ca.certificate), "ECDHE_ECDSA")
        trust.checkServerTrusted(arrayOf(first, ca.certificate), "ECDHE_ECDSA") // the same leaf again: fine
        assertFailsWith<java.security.cert.CertificateException> { trust.checkServerTrusted(arrayOf(leaf(), ca.certificate), "ECDHE_ECDSA") }
        // A chain whose second certificate did not sign the leaf is refused outright.
        assertFailsWith<java.security.cert.CertificateException> { PairingTrust(clock).checkServerTrusted(arrayOf(first, TestPki.authority().certificate), "x") }
    }
}
