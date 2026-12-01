package com.webfilter.agent.link

import com.webfilter.hubclient.CredentialStore
import com.webfilter.hubclient.HubCredentials
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Base64

/**
 * The pairing's public data (certificates, addresses, ids) in a file of user 0's private storage. No secret is here: the private
 * key is in AndroidKeyStore. Replaced atomically.
 */
class FileCredentialStore(private val file: File) : CredentialStore {
    @Serializable
    private class Stored(val hubId: String, val hubAddresses: List<String>, val deviceId: String, val hubCaDer: String, val clientCertificateDer: String)

    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    override fun load(): HubCredentials? {
        val text = DurableFile.read(file) ?: return null
        val s = json.decodeFromString(Stored.serializer(), text)
        val dec = Base64.getDecoder()
        return HubCredentials(s.hubId, s.hubAddresses, s.deviceId, dec.decode(s.hubCaDer), dec.decode(s.clientCertificateDer))
    }

    @Synchronized
    override fun save(credentials: HubCredentials) {
        val enc = Base64.getEncoder()
        val s = Stored(credentials.hubId, credentials.hubAddresses, credentials.deviceId, enc.encodeToString(credentials.hubCaDer), enc.encodeToString(credentials.clientCertificateDer))
        DurableFile.write(file, json.encodeToString(Stored.serializer(), s))
    }

    @Synchronized
    override fun clear() {
        file.delete()
    }
}

/**
 * What the app remembers about its link that the credentials do not hold. [revoked] survives a restart: a revocation clears the
 * credentials, so without it the screen could only say "not paired".
 */
@Serializable
data class LinkMeta(
    val deviceId: String,
    val hubName: String? = null,
    val revoked: Boolean = false,
    val lastSnapshotAtMillis: Long? = null,
    val lastSnapshotVersion: Int? = null,
)

class LinkMetaStore(private val file: File, private val newDeviceId: () -> String = { "android-" + java.util.UUID.randomUUID().toString() }) {
    private val json = Json { ignoreUnknownKeys = true }

    /** The stored meta; the first call makes the device id (ANDROID-PLAN section 4: created on first run, kept for good). */
    @Synchronized
    fun load(): LinkMeta {
        DurableFile.read(file)?.let { return json.decodeFromString(LinkMeta.serializer(), it) }
        return LinkMeta(newDeviceId()).also { save(it) }
    }

    @Synchronized
    fun save(meta: LinkMeta) = DurableFile.write(file, json.encodeToString(LinkMeta.serializer(), meta))

    @Synchronized
    fun update(change: (LinkMeta) -> LinkMeta): LinkMeta = change(load()).also { save(it) }
}

/** The hub's last snapshot, raw, so the parents' user enforces and serves its policy after a restart with the hub away (rule 3). */
class SnapshotStore(private val file: File) {
    @Synchronized
    fun save(json: String) = DurableFile.write(file, json)

    @Synchronized
    fun load(): String? = DurableFile.read(file)

    @Synchronized
    fun clear() {
        file.delete()
    }
}
