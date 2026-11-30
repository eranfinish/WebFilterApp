package com.webfilter.hubclient

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder
import java.io.IOException
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.time.Clock
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * The pairing proofs of `HubPairing.cs` (the source of truth): HMAC-SHA256 keyed by the normalized code (UTF-8).
 * The agent's proof covers its CSR and the SHA-256 of the server's TLS **leaf** certificate (not the CA; the comment in HubApi.cs
 * saying otherwise is wrong); the hub's proof covers the client certificate and the CA, in that order.
 */
object PairingProof {
    fun mac(code: String, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(PairingCode.normalize(code).toByteArray(Charsets.UTF_8), "HmacSHA256"))
        for (part in parts) mac.update(part)
        return mac.doFinal()
    }

    /** `HubPairing.AgentProofData`: CSR ‖ SHA-256(server leaf DER). */
    fun agentData(csrDer: ByteArray, serverLeafDer: ByteArray): ByteArray = csrDer + MessageDigest.getInstance("SHA-256").digest(serverLeafDer)

    fun agent(code: String, csrDer: ByteArray, serverLeafDer: ByteArray): ByteArray = mac(code, agentData(csrDer, serverLeafDer))

    fun hub(code: String, clientCertificateDer: ByteArray, caDer: ByteArray): ByteArray = mac(code, clientCertificateDer, caDer)
}

enum class PairingFailure {
    /** No address answered (hub off, another network, firewall). */
    Unreachable,

    /** The hub refused the proof (403): the code is wrong, expired or already used. */
    CodeRefused,

    /** The hub's answer did not prove it knows the code: possibly someone else is answering on that address. */
    HubCannotProveCode,

    /** The hub's certificate is not one this protocol accepts (not a server certificate, or not vouched for by the CA it sent). */
    CertificateRejected,

    /** The hub answered something unexpected. */
    HubError,
}

sealed interface PairingResult {
    class Paired(val credentials: HubCredentials) : PairingResult
    class Failed(val reason: PairingFailure, val detail: String) : PairingResult
}

/**
 * Pairs with the hub by code (ANDROID-PLAN §4, `HubLink.PairAsync`). Each address of the target is tried in order; the next is
 * tried only when connecting fails. A wrong code (403) or a hub that cannot prove the code stops at once.
 */
class HubPairer(
    private val keys: DeviceKeyStore,
    private val credentials: CredentialStore,
    private val clock: Clock = Clock.systemUTC(),
    private val connectTimeoutMillis: Long = 5_000,
    private val callTimeoutMillis: Long = 15_000,
) {
    private sealed interface Attempt {
        class Done(val credentials: HubCredentials) : Attempt
        class Retry(val failure: PairingFailure, val detail: String) : Attempt
        class Stop(val failure: PairingFailure, val detail: String) : Attempt
    }

    fun pair(target: PairingTarget, deviceId: String, deviceName: String): PairingResult {
        val code = PairingCode.parse(target.code) ?: return PairingResult.Failed(PairingFailure.CodeRefused, "The pairing code is not valid")
        val pair = keys.createPendingKey()
        val csr = try { csr(pair, deviceId) } catch (e: Exception) { keys.discardPending(); throw e }
        var worst: Attempt.Retry? = null
        for (host in target.hosts) {
            when (val attempt = tryHost(host, target, code, deviceId, deviceName, pair, csr)) {
                is Attempt.Done -> return PairingResult.Paired(attempt.credentials)
                is Attempt.Stop -> {
                    keys.discardPending()
                    return PairingResult.Failed(attempt.failure, attempt.detail)
                }
                is Attempt.Retry -> if (worst == null || attempt.failure == PairingFailure.CertificateRejected) worst = attempt
            }
        }
        keys.discardPending()
        return PairingResult.Failed(worst?.failure ?: PairingFailure.Unreachable, worst?.detail ?: "No hub address")
    }

    private fun csr(pair: KeyPair, deviceId: String): ByteArray {
        val subject = X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, "device:$deviceId").build()
        val signer = JcaContentSignerBuilder("SHA256withECDSA").apply { keys.signatureProvider?.let { setProvider(it) } }.build(pair.private)
        return JcaPKCS10CertificationRequestBuilder(subject, pair.public).build(signer).encoded
    }

    private fun tryHost(host: String, target: PairingTarget, code: String, deviceId: String, deviceName: String, pair: KeyPair, csr: ByteArray): Attempt {
        val trust = PairingTrust(clock)
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }
        val (hostName, port) = HubAddress.split(host)

        // Handshake only, nothing sent: it shows us the leaf the proof must cover.
        try {
            (context.socketFactory.createSocket() as SSLSocket).use { socket ->
                socket.soTimeout = callTimeoutMillis.toInt()
                socket.connect(InetSocketAddress(hostName, port), connectTimeoutMillis.toInt())
                socket.startHandshake()
            }
        } catch (e: IOException) {
            return Attempt.Retry(classify(e), "$host: ${e.message}")
        }
        val leafDer = trust.leafDer ?: return Attempt.Retry(PairingFailure.CertificateRejected, "$host: no server certificate")

        val client = OkHttpClient.Builder()
            .sslSocketFactory(context.socketFactory, trust)
            .hostnameVerifier(trust)
            .protocols(listOf(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(false)
            .connectTimeout(connectTimeoutMillis, TimeUnit.MILLISECONDS)
            .callTimeout(callTimeoutMillis, TimeUnit.MILLISECONDS)
            .build()
        try {
            val encoder = Base64.getEncoder()
            val body = HubJson.encodeToString(
                PairRequest.serializer(),
                PairRequest(deviceId, deviceName, OS_ANDROID, encoder.encodeToString(csr), encoder.encodeToString(PairingProof.agent(code, csr, leafDer))),
            )
            val request = Request.Builder().url("https://$host${HubPaths.PAIR}").post(body.toRequestBody(JSON)).build()
            val text = client.newCall(request).execute().use { response ->
                when {
                    response.code == 403 -> return Attempt.Stop(PairingFailure.CodeRefused, "The hub refused the pairing (403). Check the code.")
                    !response.isSuccessful -> return Attempt.Stop(PairingFailure.HubError, "The hub answered ${response.code} to the pairing.")
                    else -> response.body!!.string()
                }
            }
            return finish(HubJson.decodeFromString(PairResponse.serializer(), text), host, target, code, deviceId, pair, leafDer)
        } catch (e: IOException) {
            return Attempt.Retry(classify(e), "$host: ${e.message}")
        } catch (e: kotlinx.serialization.SerializationException) {
            return Attempt.Stop(PairingFailure.HubError, "The hub's pairing answer could not be read.")
        }
    }

    private fun finish(response: PairResponse, host: String, target: PairingTarget, code: String, deviceId: String, pair: KeyPair, leafDer: ByteArray): Attempt {
        val decoder = Base64.getDecoder()
        val clientDer: ByteArray
        val caDer: ByteArray
        val proof: ByteArray
        try {
            clientDer = decoder.decode(response.clientCertificateBase64)
            caDer = decoder.decode(response.hubCaCertificateBase64)
            proof = decoder.decode(response.proof)
        } catch (e: IllegalArgumentException) {
            return Attempt.Stop(PairingFailure.HubError, "The hub's pairing answer could not be read.")
        }
        // The hub proves it knows the code, and over exactly these certificates.
        if (!MessageDigest.isEqual(PairingProof.hub(code, clientDer, caDer), proof))
            return Attempt.Stop(PairingFailure.HubCannotProveCode, "The hub could not prove it knows the pairing code.")
        try {
            val now = clock.instant()
            val ca = CertChecks.parse(caDer)
            CertChecks.requireCa(ca, now)
            CertChecks.requireServerLeaf(CertChecks.parse(leafDer), ca, now)
            CertChecks.requireClientCertificate(CertChecks.parse(clientDer), ca, pair.public, now)
        } catch (e: CertificateException) {
            return Attempt.Stop(PairingFailure.CertificateRejected, "The hub's certificates were rejected: ${e.message}")
        } catch (e: java.security.GeneralSecurityException) {
            return Attempt.Stop(PairingFailure.CertificateRejected, "The hub's certificates were rejected: ${e.message}")
        }

        val stored = HubCredentials(response.hubId, listOf(host) + target.hosts.filter { it != host }, deviceId, caDer, clientDer)
        // The key first, then the link (as HubLink does): a link without its key is worse than no link at all.
        keys.commitPending()
        credentials.save(stored)
        return Attempt.Done(stored)
    }

    private fun classify(e: Throwable): PairingFailure {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is CertificateException) return PairingFailure.CertificateRejected
            cause = cause.cause
        }
        return PairingFailure.Unreachable
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
