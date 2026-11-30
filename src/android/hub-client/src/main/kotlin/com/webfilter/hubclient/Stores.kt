package com.webfilter.hubclient

import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Provider
import java.security.spec.ECGenParameterSpec

/**
 * The device's P-256 key. The production implementation (in :agent) keeps it in AndroidKeyStore, where it cannot be exported:
 * so this interface hands out a [PrivateKey] handle to sign with, never key bytes.
 *
 * A key made for pairing is *pending* until the pairing succeeded ([commitPending]); a failed pairing never replaces the key of
 * a working pairing.
 */
interface DeviceKeyStore {
    /** Provider that must be used to sign with these keys (the keystore's), or null for the default. */
    val signatureProvider: Provider? get() = null

    /** Makes a new P-256 key pair, kept as the pending key (replacing an earlier pending one), and returns it. */
    fun createPendingKey(): KeyPair

    /** Makes the pending key the active one (replacing the active one). */
    fun commitPending()

    fun discardPending()

    /**
     * The key the current pairing's certificate was issued for. Null only when the key is definitely absent; throw when the key
     * store cannot be read right now (locked, unavailable), so a transient failure is never taken for "no key".
     */
    fun activeKey(): KeyPair?

    /** Removes the active and the pending key. */
    fun deleteAll()
}

/** Software P-256 keys in memory: for tests and tools. Not for production use (the key is not protected). */
class SoftwareDeviceKeyStore : DeviceKeyStore {
    private var pending: KeyPair? = null
    private var active: KeyPair? = null

    @Synchronized
    override fun createPendingKey(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        return generator.generateKeyPair().also { pending = it }
    }

    @Synchronized
    override fun commitPending() {
        active = pending ?: throw IllegalStateException("No pending key")
        pending = null
    }

    @Synchronized
    override fun discardPending() {
        pending = null
    }

    @Synchronized
    override fun activeKey(): KeyPair? = active

    @Synchronized
    override fun deleteAll() {
        pending = null
        active = null
    }
}

/**
 * What pairing leaves behind. [hubAddresses] are "host:port" strings in the order they are tried (IPv6 as "[::1]:47800").
 * The certificates are public data; the private key lives in the [DeviceKeyStore].
 */
class HubCredentials(
    val hubId: String,
    val hubAddresses: List<String>,
    val deviceId: String,
    val hubCaDer: ByteArray,
    val clientCertificateDer: ByteArray,
)

/** Persists [HubCredentials] (a file or the app's private storage in production). [save] must be atomic. */
interface CredentialStore {
    fun load(): HubCredentials?
    fun save(credentials: HubCredentials)
    fun clear()
}

class InMemoryCredentialStore(private var credentials: HubCredentials? = null) : CredentialStore {
    @Synchronized
    override fun load(): HubCredentials? = credentials

    @Synchronized
    override fun save(credentials: HubCredentials) {
        this.credentials = credentials
    }

    @Synchronized
    override fun clear() {
        credentials = null
    }
}

/** Requests the agent could not deliver yet, and the counter that names them (so ids stay unique across restarts). */
@Serializable
data class OutboxState(val counter: Long = 0, val requests: List<RequestDto> = emptyList())

/** Persists the [OutboxState] so queued requests survive a restart. [save] must be atomic. */
interface RequestQueueStore {
    fun load(): OutboxState
    fun save(state: OutboxState)
}

class InMemoryRequestQueueStore : RequestQueueStore {
    private var state = OutboxState()

    @Synchronized
    override fun load(): OutboxState = state

    @Synchronized
    override fun save(state: OutboxState) {
        this.state = state
    }
}

/** The queue in a JSON file, replaced atomically (temp file, then move). */
class FileRequestQueueStore(private val file: File) : RequestQueueStore {
    override fun load(): OutboxState {
        if (!file.exists()) return OutboxState()
        return HubJson.decodeFromString(OutboxState.serializer(), file.readText(Charsets.UTF_8))
    }

    override fun save(state: OutboxState) {
        file.absoluteFile.parentFile?.mkdirs()
        val temp = File(file.absolutePath + ".tmp")
        try {
            temp.writeText(HubJson.encodeToString(OutboxState.serializer(), state), Charsets.UTF_8)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            temp.delete()
            throw e
        }
    }
}
