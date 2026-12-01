package com.webfilter.agent.link

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec

/**
 * P-256 keys in AndroidKeyStore: the private key cannot be exported, only used to sign. [KeyPair.private] is a handle.
 * Every digest the TLS stack might ask for is allowed (the handshake signature, the CSR's SHA-256, a TLS 1.2 fallback).
 * No user authentication is required: the app signs without anyone present.
 */
class AndroidKeyStoreBackend : KeyBackend {
    private fun store(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun generate(alias: String): KeyPair {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
            .setUserAuthenticationRequired(false)
            .build()
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
        generator.initialize(spec)
        return generator.generateKeyPair()
    }

    override fun load(alias: String): KeyPair? {
        val ks = store()
        if (!ks.containsAlias(alias)) return null
        val key = ks.getKey(alias, null) as? PrivateKey ?: return null
        val certificate = ks.getCertificate(alias) ?: return null
        return KeyPair(certificate.publicKey, key)
    }

    override fun delete(alias: String) {
        val ks = store()
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
    }

    override fun aliases(): List<String> = store().aliases().toList()

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
    }
}
