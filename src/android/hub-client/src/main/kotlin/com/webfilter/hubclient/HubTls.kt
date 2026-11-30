package com.webfilter.hubclient

import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.ByteArrayInputStream
import java.net.Socket
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Clock
import java.time.Instant
import java.util.Date
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * Certificate rules of the hub's PKI (src/WebFilter.Service/Hub/HubCertificates.cs): one self-signed CA per hub; the server
 * certificate has EKU serverAuth, every device certificate (signed by the same CA) has clientAuth. Because the CA signs both,
 * "chains to the CA" alone would let any paired device present its own certificate as the hub (A0-8 finding 1): a server leaf is
 * therefore also required to carry serverAuth and not to be a CA.
 */
object CertChecks {
    const val SERVER_AUTH = "1.3.6.1.5.5.7.3.1"
    const val CLIENT_AUTH = "1.3.6.1.5.5.7.3.2"

    /** `X509Certificate.verify`, with every failure (bad signature, wrong key type) reported as a [CertificateException]. */
    internal fun verifySignature(certificate: X509Certificate, signer: PublicKey) {
        try {
            certificate.verify(signer)
        } catch (e: java.security.GeneralSecurityException) {
            throw CertificateException("Signature check failed: ${e.message}", e)
        }
    }

    fun parse(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    /** The hub CA: self-signed, valid, allowed to sign certificates. */
    fun requireCa(ca: X509Certificate, now: Instant) {
        ca.checkValidity(Date.from(now))
        if (ca.subjectX500Principal != ca.issuerX500Principal) throw CertificateException("The hub CA is not self-signed")
        verifySignature(ca, ca.publicKey)
        if (ca.basicConstraints < 0) throw CertificateException("The hub CA is not a certificate authority")
        ca.keyUsage?.let { if (it.size <= 5 || !it[5]) throw CertificateException("The hub CA may not sign certificates") }
    }

    /** What every TLS server leaf must be, whoever signed it: current, not a CA, serverAuth, usable for signatures. */
    fun requireServerLeafShape(leaf: X509Certificate, now: Instant) {
        leaf.checkValidity(Date.from(now))
        if (leaf.basicConstraints >= 0) throw CertificateException("The server certificate is a CA certificate")
        val usages = leaf.extendedKeyUsage ?: throw CertificateException("The server certificate has no extended key usage")
        if (SERVER_AUTH !in usages) throw CertificateException("The server certificate is not valid for server authentication")
        leaf.keyUsage?.let { if (it.isEmpty() || !it[0]) throw CertificateException("The server certificate may not sign handshakes") }
    }

    /** The hub's server certificate, as the pinned [ca] vouches for it. */
    fun requireServerLeaf(leaf: X509Certificate, ca: X509Certificate, now: Instant) {
        requireServerLeafShape(leaf, now)
        if (leaf.issuerX500Principal != ca.subjectX500Principal) throw CertificateException("The server certificate was not issued by the hub CA")
        verifySignature(leaf, ca.publicKey)
    }

    /** The certificate the hub issued to this device for [devicePublicKey]. */
    fun requireClientCertificate(certificate: X509Certificate, ca: X509Certificate, devicePublicKey: PublicKey, now: Instant) {
        certificate.checkValidity(Date.from(now))
        if (certificate.issuerX500Principal != ca.subjectX500Principal) throw CertificateException("The client certificate was not issued by the hub CA")
        verifySignature(certificate, ca.publicKey)
        if (certificate.basicConstraints >= 0) throw CertificateException("The client certificate is a CA certificate")
        if (!certificate.publicKey.encoded.contentEquals(devicePublicKey.encoded)) throw CertificateException("The client certificate is not for this device's key")
    }
}

/**
 * Trusts exactly one CA: the hub's, from pairing. The chain the server sends is never consulted for trust (a CA it ships along
 * proves nothing); only the leaf is checked, against the pinned CA's key.
 */
class PinnedCaTrustManager(private val ca: X509Certificate, private val clock: Clock = Clock.systemUTC()) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("Client certificates are not accepted")

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("The server sent no certificate")
        CertChecks.requireServerLeaf(leaf, ca, clock.instant())
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/**
 * The hub is reached by IP, which no certificate names, so host names are not compared: the connection is accepted when the
 * leaf passes the same checks as [PinnedCaTrustManager] (re-run on the session's certificate, not assumed).
 */
class PinnedCaHostnameVerifier(private val ca: X509Certificate, private val clock: Clock = Clock.systemUTC()) : HostnameVerifier {
    override fun verify(hostname: String?, session: SSLSession?): Boolean = try {
        val leaf = session?.peerCertificates?.firstOrNull() as? X509Certificate
        leaf != null && runCatching { CertChecks.requireServerLeaf(leaf, ca, clock.instant()) }.isSuccess
    } catch (_: javax.net.ssl.SSLPeerUnverifiedException) {
        false
    }
}

/** Offers the device's certificate whatever issuers the server lists (the hub's list is empty or irrelevant). */
internal class ClientCertificateKeyManager(
    private val chain: Array<X509Certificate>,
    private val key: PrivateKey,
) : X509ExtendedKeyManager() {
    private val alias = "device"
    override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?): Array<String> = arrayOf(alias)
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: Socket?): String = alias
    override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, engine: SSLEngine?): String = alias
    override fun getServerAliases(keyType: String?, issuers: Array<out java.security.Principal>?): Array<String>? = null
    override fun chooseServerAlias(keyType: String?, issuers: Array<out java.security.Principal>?, socket: Socket?): String? = null
    override fun getCertificateChain(alias: String?): Array<X509Certificate>? = if (alias == this.alias) chain else null
    override fun getPrivateKey(alias: String?): PrivateKey? = if (alias == this.alias) key else null
}

/** Builds the HTTP client for a pairing: client certificate, pinned hub CA. */
internal object HubTls {
    fun client(
        ca: X509Certificate,
        clientCertificate: X509Certificate,
        key: PrivateKey,
        clock: Clock = Clock.systemUTC(),
        connectTimeoutMillis: Long = 5_000,
        callTimeoutMillis: Long = 15_000,
    ): OkHttpClient {
        CertChecks.requireCa(ca, clock.instant())
        val context = SSLContext.getInstance("TLS")
        context.init(
            arrayOf(ClientCertificateKeyManager(arrayOf(clientCertificate), key)),
            arrayOf(PinnedCaTrustManager(ca, clock)),
            SecureRandom(),
        )
        return OkHttpClient.Builder()
            .sslSocketFactory(context.socketFactory, PinnedCaTrustManager(ca, clock))
            .hostnameVerifier(PinnedCaHostnameVerifier(ca, clock))
            .protocols(listOf(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(false)
            .connectTimeout(connectTimeoutMillis, TimeUnit.MILLISECONDS)
            .callTimeout(callTimeoutMillis, TimeUnit.MILLISECONDS)
            .build()
    }
}

/**
 * Trust for the pairing handshake only, when no CA is known yet. The protocol makes this safe by other means: the pairing
 * proof binds the code to the exact leaf seen here, and the hub's answer (MACed with the code) carries the CA that must vouch
 * for that leaf. So this accepts a shape-valid leaf (serverAuth, not a CA, current, and signed by the next certificate when the
 * server sent one) and *pins its exact bytes*: every later handshake of the same pairing attempt must present the same leaf.
 * It sends no data of its own before the code proof; a new instance is made per host and per attempt.
 */
internal class PairingTrust(private val clock: Clock) : X509TrustManager, HostnameVerifier {
    @Volatile
    var leafDer: ByteArray? = null
        private set

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("Client certificates are not accepted")

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("The server sent no certificate")
        CertChecks.requireServerLeafShape(leaf, clock.instant())
        if (chain.size > 1) CertChecks.verifySignature(leaf, chain[1].publicKey)
        val der = leaf.encoded
        synchronized(this) {
            val known = leafDer
            if (known == null) leafDer = der
            else if (!MessageDigest.isEqual(known, der)) throw CertificateException("The server certificate changed during pairing")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    override fun verify(hostname: String?, session: SSLSession?): Boolean {
        val known = leafDer ?: return false
        val leaf = try { session?.peerCertificates?.firstOrNull() as? X509Certificate } catch (_: javax.net.ssl.SSLPeerUnverifiedException) { null }
        return leaf != null && MessageDigest.isEqual(known, leaf.encoded)
    }
}
