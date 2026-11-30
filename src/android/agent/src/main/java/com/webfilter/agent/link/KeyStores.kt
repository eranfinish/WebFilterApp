package com.webfilter.agent.link

import com.webfilter.hubclient.DeviceKeyStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyPair
import java.security.Provider

/** Writes a file so that a crash leaves the old or the new content, never a mix: temp file, fsync, atomic move. */
object DurableFile {
    fun write(file: File, text: String) {
        file.absoluteFile.parentFile?.mkdirs()
        val temp = File(file.absolutePath + ".tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            temp.delete()
            throw e
        }
    }

    fun read(file: File): String? = if (file.exists()) file.readText(Charsets.UTF_8) else null
}

/** Where P-256 keys live: AndroidKeyStore in production. An alias is written once and never renamed (the keystore cannot rename). */
interface KeyBackend {
    fun generate(alias: String): KeyPair

    /** The key under [alias], or null when it is definitely absent. Throws when the store cannot be read now. */
    fun load(alias: String): KeyPair?

    fun delete(alias: String)

    fun aliases(): List<String>

    val provider: Provider? get() = null
}

@Serializable
internal data class KeySlots(val active: String? = null, val pending: String? = null)

/**
 * [DeviceKeyStore] over a [KeyBackend] and a small file that names the active and the pending alias. A new key always gets a
 * fresh alias; "commit" is one atomic write of that file, so a crash between pairing steps leaves either the old pairing's key
 * or the new one active, never neither. Aliases the file does not name (a crash after generating, before writing) are deleted
 * the next time a key is made.
 */
class SlotKeyStore(
    private val backend: KeyBackend,
    private val slotsFile: File,
    private val prefix: String = PREFIX,
    private val newAlias: () -> String = { prefix + java.util.UUID.randomUUID().toString().replace("-", "") },
) : DeviceKeyStore {
    private val json = Json { ignoreUnknownKeys = true }

    // Null on purpose: the JCA picks the provider that supports the key (AndroidKeyStore handles its own keys).
    override val signatureProvider: Provider? get() = backend.provider

    private fun slots(): KeySlots = DurableFile.read(slotsFile)?.let { json.decodeFromString(KeySlots.serializer(), it) } ?: KeySlots()

    private fun save(s: KeySlots) = DurableFile.write(slotsFile, json.encodeToString(KeySlots.serializer(), s))

    @Synchronized
    override fun createPendingKey(): KeyPair {
        val current = slots()
        val keep = setOfNotNull(current.active)
        backend.aliases().filter { it !in keep && it.startsWith(prefix) }.forEach { backend.delete(it) }
        val alias = newAlias()
        val pair = backend.generate(alias)
        save(current.copy(pending = alias))
        return pair
    }

    @Synchronized
    override fun commitPending() {
        val current = slots()
        val pending = current.pending ?: throw IllegalStateException("No pending key")
        save(KeySlots(active = pending, pending = null))
        current.active?.let { runCatching { backend.delete(it) } }
    }

    @Synchronized
    override fun discardPending() {
        val current = slots()
        current.pending?.let { runCatching { backend.delete(it) } }
        if (current.pending != null) save(current.copy(pending = null))
    }

    @Synchronized
    override fun activeKey(): KeyPair? {
        val alias = slots().active ?: return null
        return backend.load(alias)
    }

    @Synchronized
    override fun deleteAll() {
        val current = slots()
        listOfNotNull(current.active, current.pending).forEach { runCatching { backend.delete(it) } }
        backend.aliases().filter { it.startsWith(prefix) }.forEach { runCatching { backend.delete(it) } }
        save(KeySlots())
    }

    companion object {
        const val PREFIX = "wf-hub-"
    }
}
