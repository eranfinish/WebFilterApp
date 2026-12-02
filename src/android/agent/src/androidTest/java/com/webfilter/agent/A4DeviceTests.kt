package com.webfilter.agent

import android.content.Context
import android.content.Intent
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.webfilter.agent.admin.UserDirectory
import com.webfilter.agent.admin.adminComponent
import com.webfilter.agent.admin.dpm
import com.webfilter.agent.bridge.AndroidChildChannel
import com.webfilter.agent.bridge.BridgeStatus
import com.webfilter.agent.bridge.ParentBridgeClient
import com.webfilter.agent.child.ChildPolicy
import com.webfilter.agent.child.ChildPolicyBuilder
import com.webfilter.agent.child.ChildRuntime
import com.webfilter.agent.link.AndroidKeyStoreBackend
import com.webfilter.agent.link.SlotKeyStore
import com.webfilter.agent.model.UserKind
import com.webfilter.agent.sync.SyncHost
import com.webfilter.core.dto.AccountDto
import com.webfilter.core.dto.DeviceDto
import com.webfilter.core.dto.FamilyBundle
import com.webfilter.core.dto.HubJson
import com.webfilter.core.dto.MemberDto
import com.webfilter.core.dto.RuleDto
import com.webfilter.core.dto.SnapshotDto
import com.webfilter.hubclient.HubState
import com.webfilter.hubclient.PairingResult
import com.webfilter.hubclient.PairingTarget
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequest
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

// A4 integration device tests. They are driven by scripts/a4-device-tests.sh (one named emulator, never `connectedAndroidTest`).
// Stages (user 0 and the child are different instrumentation runs):
//   S0 user 0 : KeyStoreDeviceTest, ParentUserTest (creates the child, A3)
//   S1 user 0 : BridgeUser0Test#pushesPolicyToTheRunningChild
//   S2 child  : BridgeChildTest#pushedPolicyIsStoredAndAppliedToChrome
//   S3 user 0 : BridgeUser0Test#acceptsASnapshotForTheChild  (and RealHubDeviceTest when -e hubHost / -e hubCode are given)
//   S4 child  : BridgeChildTest#childPullsItsPolicyFromUserZeroAndChromeFollows, ChromeRestrictionsDeviceTest
//   S5 child, switched to and unlocked (UiAutomator sees only the current user): ShareActivityDeviceTest

private fun context(): Context = InstrumentationRegistry.getInstrumentation().targetContext
private fun arg(name: String): String? = InstrumentationRegistry.getArguments().getString(name)
private val childName: String get() = arg("childName") ?: "wf-a3-test-child"
private val inChildUser: Boolean get() = Process.myUid() / 100000 != 0

private const val CHROME = "com.android.chrome"
private const val PUSHED_BLOCK = "pushed-by-user0.example"
private const val PULLED_BLOCK = "pulled-by-child.example"

private fun snapshotFor(deviceId: String, accountId: String, version: Int, blockedDomain: String): SnapshotDto {
    val bundle = FamilyBundle(
        version = version, timeZone = "Asia/Jerusalem",
        members = listOf(MemberDto("kid", "kid", "child", null, "blocklist", "off")),
        devices = listOf(DeviceDto(deviceId, "android", "agent", listOf(AccountDto(accountId, "kid", "kid", false)))),
        rules = listOf(RuleDto("r1", "kid", blockedDomain, "domain", "block")),
    )
    return SnapshotDto(version, bundle)
}

private fun childAccountId(): String {
    val child = UserDirectory(context()).list().first { it.displayName == childName }
    return child.accountId.value
}

/** The platform's AndroidKeyStore, with Conscrypt: what the JVM tests can only stand in for. */
class KeyStoreDeviceTest {
    private val dir = File(context().cacheDir, "a4-key-test").apply { deleteRecursively(); mkdirs() }
    private val prefix = "wf-test-"
    private fun store() = SlotKeyStore(AndroidKeyStoreBackend(), File(dir, "slots.json"), prefix)

    @After fun cleanup() { store().deleteAll(); dir.deleteRecursively() }

    @Test fun theKeyCannotBeExportedAndSurvivesCommit() {
        val s = store()
        val pair = s.createPendingKey()
        assertNull("private key bytes must not be available", pair.private.encoded)
        assertEquals("EC", pair.private.algorithm)
        assertNull(s.activeKey())
        s.commitPending()
        val active = s.activeKey()!!
        assertArrayEquals(pair.public.encoded, active.public.encoded)
        // signs and verifies with the platform provider
        val msg = "hello".toByteArray()
        val sig = Signature.getInstance("SHA256withECDSA").apply { initSign(active.private); update(msg) }.sign()
        assertTrue(Signature.getInstance("SHA256withECDSA").apply { initVerify(active.public); update(msg) }.verify(sig))
        // a second store object on the same files finds the same key (restart)
        assertArrayEquals(pair.public.encoded, store().activeKey()!!.public.encoded)
    }

    @Test fun aPendingKeyThatIsDiscardedLeavesTheWorkingKey() {
        val s = store()
        val good = s.createPendingKey(); s.commitPending()
        s.createPendingKey()
        s.discardPending()
        assertArrayEquals(good.public.encoded, s.activeKey()!!.public.encoded)
    }

    @Test fun aCsrCanBeSignedByTheKeystoreKeyWithoutNamingAProvider() {
        // HubPairer builds its CSR exactly like this (BouncyCastle, SHA256withECDSA, the provider chosen by the JCA).
        val pair = store().createPendingKey()
        val subject = X500Name("CN=device:test")
        val csr = JcaPKCS10CertificationRequestBuilder(subject, pair.public)
            .build(JcaContentSignerBuilder("SHA256withECDSA").build(pair.private))
        assertTrue(JcaPKCS10CertificationRequest(csr.encoded).isSignatureValid(JcaContentVerifierProviderBuilder().build(pair.public)))
    }

    @Test fun aMutualTlsHandshakeWorksWithTheKeystoreKey() {
        val pair = store().createPendingKey()
        val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("Test Hub CA").ecdsa256().build()
        val serverCert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").signedBy(ca).ecdsa256().build()
        val clientCert = issueClientCertificate(ca, pair.public)

        val serverTls = HandshakeCertificates.Builder().heldCertificate(serverCert, ca.certificate).addTrustedCertificate(ca.certificate).build()
        val server = MockWebServer()
        server.useHttps(serverTls.sslSocketFactory(), false)
        server.requireClientAuth()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("hi"))
        server.start()
        try {
            val trust = HandshakeCertificates.Builder().addTrustedCertificate(ca.certificate).build()
            val context = SSLContext.getInstance("TLS")
            context.init(arrayOf(FixedKeyManager(clientCert, pair.private)), arrayOf(trust.trustManager), SecureRandom())
            val client = OkHttpClient.Builder().sslSocketFactory(context.socketFactory, trust.trustManager).build()
            client.newCall(Request.Builder().url(server.url("/")).build()).execute().use { assertEquals("hi", it.body!!.string()) }
            val seen = server.takeRequest().handshake!!.peerCertificates.first() as X509Certificate
            assertEquals(clientCert, seen)
        } finally {
            server.shutdown()
        }
    }

    private fun issueClientCertificate(ca: HeldCertificate, key: java.security.PublicKey): X509Certificate {
        val issuer = ca.certificate
        val builder = JcaX509v3CertificateBuilder(
            X500Name(issuer.subjectX500Principal.name), BigInteger(64, SecureRandom()), Date(System.currentTimeMillis() - 3_600_000),
            Date(System.currentTimeMillis() + 86_400_000), X500Name("CN=device:test"), key,
        )
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
        builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature))
        builder.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_clientAuth))
        return JcaX509CertificateConverter().getCertificate(builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(ca.keyPair.private)))
    }

    private class FixedKeyManager(private val cert: X509Certificate, private val key: PrivateKey) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = arrayOf("device")
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: Socket?) = "device"
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, engine: SSLEngine?) = "device"
        override fun getServerAliases(keyType: String?, issuers: Array<out java.security.Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out java.security.Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?) = arrayOf(cert)
        override fun getPrivateKey(alias: String?) = key
    }
}

/** User 0: delivery to a running child over `bindDeviceAdminServiceAsUser`. The child must already be running (the script starts it). */
class BridgeUser0Test {
    private val c = context()

    @Test fun pushesPolicyToTheRunningChild() {
        assumeTrue(!inChildUser)
        val dir = UserDirectory(c)
        val child = dir.list().first { it.displayName == childName }
        assertEquals(UserKind.OUR_CHILD, child.kind)
        assertTrue("the script starts the child first", child.isRunning)
        val channel = AndroidChildChannel(c)
        assertNotNull("the child is a bind target", channel.storedVersion(child))
        val policy = ChildPolicyBuilder.build(snapshotFor("a4-test-device", child.accountId.value, 77, PUSHED_BLOCK), "a4-test-device", child.accountId.value)
        assertTrue("push committed", channel.push(child, policy.toJson()))
        assertEquals(77, channel.storedVersion(child))
    }

    @Test fun aPolicyForAnotherAccountIsRefusedByTheChild() {
        assumeTrue(!inChildUser)
        val child = UserDirectory(c).list().first { it.displayName == childName }
        val other = ChildPolicyBuilder.build(snapshotFor("a4-test-device", "android-user:9999", 99, "x.example"), "a4-test-device", "android-user:9999")
        assertFalse(AndroidChildChannel(c).push(child, other.toJson()))
        assertTrue("the child's own policy is untouched", (AndroidChildChannel(c).storedVersion(child) ?: -1) != 99)
    }

    @Test fun acceptsASnapshotForTheChild() {
        assumeTrue(!inChildUser)
        val host = SyncHost.get(c)
        val json = HubJson.encodeToString(SnapshotDto.serializer(), snapshotFor(host.deviceId, childAccountId(), 78, PULLED_BLOCK))
        host.acceptSnapshot(json)
        // the fan-out runs on the host's worker thread
        val end = System.currentTimeMillis() + 10_000
        while (host.policyFor(childAccountId())?.version != 78 && System.currentTimeMillis() < end) Thread.sleep(100)
        val policy = host.policyFor(childAccountId())!!
        assertEquals("kid", policy.memberId)
        assertEquals(78, policy.version)
    }
}

/** Against a REAL hub (tools/RealHub.cs on the PC, reached at 10.0.2.2). Skipped unless `-e hubHost 10.0.2.2:PORT -e hubCode XXXX-XXXX-XXXX` are given. */
class RealHubDeviceTest {
    @Test fun pairsAndReceivesTheFamilySettings() {
        val host = arg("hubHost")
        val code = arg("hubCode")
        assumeTrue("no real hub given", host != null && code != null && !inChildUser)
        val sync = SyncHost.get(context())
        val result = sync.pair(PairingTarget(listOf(host!!), "RealHub", code!!))
        assertTrue(result.toString(), result is PairingResult.Paired)
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline && !(sync.status().paired && sync.status().state == HubState.Connected)) Thread.sleep(500)
        val status = sync.status()
        assertTrue(status.paired)
        assertEquals(HubState.Connected, status.state)
        assertNotNull("a snapshot arrived", status.snapshotVersion)
    }
}

/** Inside the child user (`am instrument --user N`). */
class BridgeChildTest {
    private val c = context()
    private val d = dpm(c)

    private fun restrictions() = d.getApplicationRestrictions(adminComponent(c), CHROME)

    @Test fun pushedPolicyIsStoredAndAppliedToChrome() {
        assumeTrue(inChildUser)
        // a fresh process (am instrument restarts it) loads the stored copy in start(), as ChildRuntime does
        val enforcer = ChildRuntime.enforcer(c).also { it.start() }
        assertEquals(77, enforcer.storedVersion)
        assertEquals("off", restrictions().getString("DnsOverHttpsMode"))
        assertTrue(PUSHED_BLOCK in restrictions().getStringArray("URLBlocklist")!!)
        assertTrue(File(c.filesDir, "child-policy.json").exists())
    }

    @Test fun childPullsItsPolicyFromUserZeroAndChromeFollows() {
        assumeTrue(inChildUser)
        var json: String? = null
        for (i in 1..10) { json = ParentBridgeClient(c).pullPolicy(); if (json != null) break; Thread.sleep(1500) } // user 0 loads its stored snapshot after a process start
        assertNotNull("user 0 answered with this user's policy", json)
        val policy = ChildPolicy.fromJson(json!!)
        assertEquals(ChildRuntime.ownAccountId(c), policy.accountId)
        assertEquals("kid", policy.memberId)
        assertEquals(BridgeStatus.COMMITTED, ChildRuntime.takePolicy(c, json))
        assertTrue(PULLED_BLOCK in restrictions().getStringArray("URLBlocklist")!!)
        assertFalse(PUSHED_BLOCK in restrictions().getStringArray("URLBlocklist")!!)
    }

    @Test fun aPolicyAddressedToAnotherUserIsRefusedInsideTheChild() {
        assumeTrue(inChildUser)
        val other = ChildPolicyBuilder.build(snapshotFor("x", "android-user:9999", 5, "x.example"), "x", "android-user:9999").toJson()
        assertEquals(BridgeStatus.REFUSED_CALLER, ChildRuntime.takePolicy(c, other))
    }
}

/** What Chrome's managed configuration looks like once the applier has run, read back from the platform. */
class ChromeRestrictionsDeviceTest {
    private val c = context()

    @Test fun theFixedPoliciesAreSetAsTypedValues() {
        assumeTrue(inChildUser)
        ChildRuntime.takePolicy(
            c,
            ChildPolicyBuilder.build(snapshotFor("x", ChildRuntime.ownAccountId(c), 3, "typed.example"), "x", ChildRuntime.ownAccountId(c)).toJson(),
        )
        val r = dpm(c).getApplicationRestrictions(adminComponent(c), CHROME)
        assertEquals("off", r.getString("DnsOverHttpsMode"))
        assertTrue(r.containsKey("EncryptedClientHelloEnabled"))
        assertFalse(r.getBoolean("EncryptedClientHelloEnabled", true))
        assertEquals(1, r.getInt("IncognitoModeAvailability", -1))
        val block = r.getStringArray("URLBlocklist")!!.toList()
        assertEquals("ForceGoogleSafeSearch", true, r.getBoolean("ForceGoogleSafeSearch", false))
        assertEquals(true, r.getBoolean("ForceGoogleSafeSearch", false))
    }
}

/** The Share menu target in the child: Chrome shares "title + address" as text/plain. */
/** User 0: prints what the hub link says (diagnostics for the end-to-end run). */
class SyncStatusProbe {
    @Test fun printStatus() {
        assumeTrue(!inChildUser)
        val host = SyncHost.get(context()); host.ensureStarted(); Thread.sleep(((androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("seconds") ?: "15").toLong()) * 1000)
        val s = host.status()
        android.util.Log.i("WFProbe", "paired=${s.paired} revoked=${s.revoked} state=${s.state} addr=${s.hubAddress} snapshot=${s.snapshotVersion}")
    }
}

class ShareActivityDeviceTest {
    private val c = context()
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    /**
     * The outcomes [expectShare] accepts: `-e expectShare share_sent` (string resource names, comma-separated); default: the device
     * is not paired, so the child is told so. Against a real hub, `share_sent,share_rate_limited` keeps a rerun within the hour
     * passing: the hub counts every request of the hour, approved ones too, and its "too many" answer also proves the request
     * reached it for a linked child.
     */
    private fun expectedOutcomes(): List<String> = (arg("expectShare") ?: "share_not_paired").split(',').map { name ->
        val id = c.resources.getIdentifier(name.trim(), "string", c.packageName)
        assertTrue("unknown string $name", id != 0)
        c.getString(id)
    }

    private fun anyOutcomeAppears(texts: List<String>, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (texts.any { device.hasObject(By.text(it)) }) return true
            Thread.sleep(250)
        }
        return false
    }

    @Test fun sharingAnAddressShowsTheOutcomeInHebrew() {
        assumeTrue(inChildUser)
        val expected = expectedOutcomes()
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").setClassName(c.packageName, "com.webfilter.agent.share.ShareActivity")
            // A site of its own each run: against a real hub, the last run's request may still be pending ("already requested").
            .putExtra(Intent.EXTRA_TEXT, "דף לדוגמה\nhttps://share-${System.currentTimeMillis()}.example.com/page?x=1").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        device.wakeUp()
        c.startActivity(intent)
        assertTrue("the outcome text appeared", anyOutcomeAppears(expected, 20_000))
    }

    @Test fun sharingTextWithoutAnAddressSaysSo() {
        assumeTrue(inChildUser)
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").setClassName(c.packageName, "com.webfilter.agent.share.ShareActivity")
            .putExtra(Intent.EXTRA_TEXT, "no address here").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        device.wakeUp()
        c.startActivity(intent)
        assertTrue(device.wait(Until.hasObject(By.text(c.getString(R.string.share_no_address))), 15_000))
    }

    /** A second share while the screen is still open is a new request: its own outcome replaces the first one's. */
    @Test fun aSecondShareWhileOpenIsHandled() {
        assumeTrue(inChildUser)
        fun share(text: String) = c.startActivity(
            Intent(Intent.ACTION_SEND).setType("text/plain").setClassName(c.packageName, "com.webfilter.agent.share.ShareActivity")
                .putExtra(Intent.EXTRA_TEXT, text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        device.wakeUp()
        share("no address here")
        assertTrue(device.wait(Until.hasObject(By.text(c.getString(R.string.share_no_address))), 15_000))
        // A site of its own, so this request is never merged with an earlier one ("already requested").
        share("https://second-share-${System.currentTimeMillis()}.example.org/")
        assertTrue("the second share's outcome appeared", anyOutcomeAppears(expectedOutcomes(), 20_000))
    }
}
