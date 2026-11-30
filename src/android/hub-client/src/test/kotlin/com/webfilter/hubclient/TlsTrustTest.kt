package com.webfilter.hubclient

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import org.bouncycastle.asn1.x509.KeyUsage
import java.io.IOException
import java.net.InetAddress
import java.security.KeyPair
import java.security.cert.X509Certificate
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What the client accepts as "the hub": the pinned CA's leaf with serverAuth, and nothing else. Real TLS, no trust-all anywhere. */
class TlsTrustTest {
    private val ca = TestPki.authority()
    private val deviceKey = TestPki.keyPair()
    private val deviceCert = TestPki.issue(ca, "device:test", deviceKey.public, listOf(TestPki.CLIENT_AUTH), ipSan = null)
    private val servers = mutableListOf<MockWebServer>()

    @AfterTest
    fun stop() = servers.forEach { it.shutdown() }

    private fun clientPinning(pinned: X509Certificate = ca.certificate): OkHttpClient = HubTls.client(pinned, deviceCert, deviceKey.private)

    private fun serve(leaf: X509Certificate, leafKey: KeyPair, vararg chain: X509Certificate, clientAuth: Boolean = false): MockWebServer {
        val server = MockWebServer()
        server.useHttps(TestPki.serverHandshake(leaf, leafKey, *chain, trusted = ca.certificate).sslSocketFactory(), false)
        if (clientAuth) server.requestClientAuth()
        server.enqueue(MockResponse().setBody("ok"))
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        servers += server
        return server
    }

    private fun get(client: OkHttpClient, server: MockWebServer): String =
        client.newCall(Request.Builder().url("https://${server.hostName}:${server.port}/x").build()).execute().use { it.body!!.string() }

    private fun assertRejected(reason: String, server: MockWebServer, expected: String, client: OkHttpClient = clientPinning()) {
        val failure = assertFailsWith<IOException>(reason) { get(client, server) }
        // The rejection must come from the certificate checks, not from a generic network failure.
        val chain = generateSequence<Throwable>(failure) { it.cause }.toList()
        assertTrue(chain.any { it is javax.net.ssl.SSLException }, "expected a TLS failure for: $reason, got $failure")
        assertTrue(chain.any { expected in (it.message ?: "") }, "expected '$expected' for: $reason, got ${chain.map { it.message }}")
    }

    @Test
    fun acceptsTheHubsLeafWithServerAuth() {
        val key = TestPki.keyPair()
        val server = serve(TestPki.issue(ca, "hub", key.public, listOf(TestPki.SERVER_AUTH)), key, ca.certificate)
        assertEquals("ok", get(clientPinning(), server))
    }

    @Test
    fun acceptsTheHubByAnyAddressOrNameBecauseOnlyTheCaIsPinned() {
        val key = TestPki.keyPair()
        val server = serve(TestPki.issue(ca, "hub", key.public, listOf(TestPki.SERVER_AUTH), ipSan = null), key, ca.certificate)
        // Another name for the same loopback address: no host name matches the certificate, and none is required.
        val url = "https://localhost:${server.port}/x"
        assertEquals("ok", clientPinning().newCall(Request.Builder().url(url).build()).execute().use { it.body!!.string() })
    }

    @Test
    fun rejectsADeviceCertificatePresentedAsTheHub() {
        // A0-8 finding 1: every device certificate is signed by the same CA, so without the EKU check a device could impersonate the hub.
        val server = serve(deviceCert, deviceKey, ca.certificate)
        assertRejected("device certificate (clientAuth only) as the server", server, "not valid for server authentication")
    }

    @Test
    fun rejectsALeafWithNoExtendedKeyUsage() {
        val key = TestPki.keyPair()
        assertRejected("no EKU", serve(TestPki.issue(ca, "hub", key.public, eku = null), key, ca.certificate), "no extended key usage")
    }

    @Test
    fun rejectsALeafThatIsItselfACa() {
        val key = TestPki.keyPair()
        assertRejected("CA leaf", serve(TestPki.issue(ca, "hub", key.public, listOf(TestPki.SERVER_AUTH), isCa = true, keyUsage = KeyUsage.keyCertSign or KeyUsage.digitalSignature), key, ca.certificate), "is a CA certificate")
    }

    @Test
    fun rejectsALeafSignedUnderACaWithTheSameNameButAnotherKey() {
        val forged = TestPki.authority(name = ca.name)
        val key = TestPki.keyPair()
        val server = serve(TestPki.issue(forged, "hub", key.public, listOf(TestPki.SERVER_AUTH)), key, forged.certificate)
        assertRejected("forged CA, same name", server, "Signature check failed")
    }

    @Test
    fun rejectsAnotherHubsLeafWhenTheWrongCaIsPinned() {
        val key = TestPki.keyPair()
        val server = serve(TestPki.issue(ca, "hub", key.public, listOf(TestPki.SERVER_AUTH)), key, ca.certificate)
        assertRejected("wrong pinned CA", server, "not issued by the hub CA", clientPinning(TestPki.authority(name = "Another Hub CA").certificate))
    }

    @Test
    fun rejectsAnExpiredAndANotYetValidLeaf() {
        val key = TestPki.keyPair()
        val expired = TestPki.issue(ca, "hub", key.public, listOf(TestPki.SERVER_AUTH), notBefore = Instant.now().minusSeconds(7200), notAfter = Instant.now().minusSeconds(3600))
        assertRejected("expired", serve(expired, key, ca.certificate), "NotAfter")
        val future = TestPki.issue(ca, "hub", key.public, listOf(TestPki.SERVER_AUTH), notBefore = Instant.now().plusSeconds(3600), notAfter = Instant.now().plusSeconds(7200))
        assertRejected("not yet valid", serve(future, key, ca.certificate), "NotBefore")
    }

    @Test
    fun aCaShippedInTheChainIsNeverTrustedOnItsOwn() {
        // The server sends its own (attacker) CA along; only the pinned CA counts.
        val attacker = TestPki.authority(name = "Attacker CA")
        val key = TestPki.keyPair()
        assertRejected("attacker CA in chain", serve(TestPki.issue(attacker, "hub", key.public, listOf(TestPki.SERVER_AUTH)), key, attacker.certificate), "not issued by the hub CA")
    }

    @Test
    fun theHostnameVerifierDoesNotSayYesWithoutACertificate() {
        assertEquals(false, PinnedCaHostnameVerifier(ca.certificate).verify("anything", null))
    }

    @Test
    fun mutualTlsPresentsTheDeviceCertificateAndTheServerSeesIt() {
        val hub = FakeHub(ca).start()
        try {
            // A device the hub knows: pair it first (the fake hub only knows certificates it issued).
            val keys = SoftwareDeviceKeyStore()
            val store = InMemoryCredentialStore()
            val paired = HubPairer(keys, store).pair(PairingTarget(listOf(hub.host), null, hub.displayCode()), "dev-1", "Tablet")
            assertTrue(paired is PairingResult.Paired, paired.toString())
            val credentials = store.load()!!
            val client = HubTls.client(CertChecks.parse(credentials.hubCaDer), CertChecks.parse(credentials.clientCertificateDer), keys.activeKey()!!.private)
            client.newCall(Request.Builder().url("https://${hub.host}${HubPaths.SNAPSHOT}?since=-1").build()).execute().use { assertEquals(200, it.code) }

            // Without a certificate the TLS handshake still succeeds (the hub asks, does not insist) and the hub answers 401.
            val anonymous = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build()
            // The default host name check applies: the fake hub's leaf names 127.0.0.1.
            val plain = OkHttpClient.Builder().sslSocketFactory(anonymous.sslSocketFactory(), anonymous.trustManager).build()
            plain.newCall(Request.Builder().url("https://${hub.host}${HubPaths.SNAPSHOT}?since=-1").build()).execute().use { assertEquals(401, it.code) }
        } finally {
            hub.shutdown()
        }
    }
}
