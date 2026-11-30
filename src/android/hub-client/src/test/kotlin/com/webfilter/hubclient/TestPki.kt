package com.webfilter.hubclient

import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Date

/**
 * Test certificates, built with BouncyCastle because okhttp-tls's HeldCertificate.Builder cannot set extended key usage (the
 * property under test). They are wrapped in [HeldCertificate] for MockWebServer's [HandshakeCertificates]. The production code
 * under test never sees any of this: it only gets DER bytes and a pinned CA, as on a device.
 */
object TestPki {
    const val SERVER_AUTH = "1.3.6.1.5.5.7.3.1"
    const val CLIENT_AUTH = "1.3.6.1.5.5.7.3.2"

    class Authority(val name: String, val keyPair: KeyPair, val certificate: X509Certificate)

    fun keyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    fun authority(
        name: String = "WebFilter Test Hub CA",
        notBefore: Instant = Instant.now().minusSeconds(3600),
        notAfter: Instant = Instant.now().plusSeconds(86400L * 365),
        key: KeyPair = keyPair(),
    ): Authority {
        val subject = X500Name("CN=$name")
        val builder = JcaX509v3CertificateBuilder(subject, serial(), Date.from(notBefore), Date.from(notAfter), subject, key.public)
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(0))
        builder.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
        return Authority(name, key, sign(builder, key))
    }

    /**
     * A certificate signed by [issuer]. [eku] null means no extended key usage extension at all. [cn] ends up as the subject.
     */
    fun issue(
        issuer: Authority,
        cn: String,
        publicKey: PublicKey,
        eku: List<String>?,
        isCa: Boolean = false,
        notBefore: Instant = Instant.now().minusSeconds(3600),
        notAfter: Instant = Instant.now().plusSeconds(86400L * 365),
        keyUsage: Int? = KeyUsage.digitalSignature,
        ipSan: String? = "127.0.0.1",
    ): X509Certificate {
        val builder = JcaX509v3CertificateBuilder(
            X500Name(issuer.certificate.subjectX500Principal.name), serial(), Date.from(notBefore), Date.from(notAfter), X500Name("CN=$cn"), publicKey,
        )
        builder.addExtension(Extension.basicConstraints, true, if (isCa) BasicConstraints(0) else BasicConstraints(false))
        if (keyUsage != null) builder.addExtension(Extension.keyUsage, true, KeyUsage(keyUsage))
        if (eku != null) builder.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(eku.map { KeyPurposeId.getInstance(ASN1ObjectIdentifier(it)) }.toTypedArray()))
        if (ipSan != null) builder.addExtension(Extension.subjectAlternativeName, false, GeneralNames(GeneralName(GeneralName.iPAddress, ipSan)))
        return sign(builder, issuer.keyPair)
    }

    /** What a hub's TLS server presents: the leaf, with the CA certificate as the rest of the chain. */
    fun serverHandshake(leaf: X509Certificate, leafKey: KeyPair, vararg chain: X509Certificate, trusted: X509Certificate? = null): HandshakeCertificates {
        val builder = HandshakeCertificates.Builder().heldCertificate(HeldCertificate(leafKey, leaf), *chain)
        trusted?.let { builder.addTrustedCertificate(it) }
        return builder.build()
    }

    private fun serial() = BigInteger(64, SecureRandom())

    private fun sign(builder: JcaX509v3CertificateBuilder, signer: KeyPair): X509Certificate =
        JcaX509CertificateConverter().getCertificate(builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(signer.private)))
}
