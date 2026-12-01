package com.webfilter.agent.vpn

import android.content.Context

/**
 * The parent's veto over hostnames, as the tunnel sees it (ANDROID-PLAN 2026-11-29: a site opens only if the family DNS
 * filter AND our rules allow it; our rules only add blocks).
 *
 * The real rules live in `:core` (`com.webfilter.core.veto.HostVeto`). That type is not referenced here: the app wires it
 * in with a small adapter registered through [VetoRegistry]:
 *
 * ```
 * VetoRegistry.install { ctx -> object : com.webfilter.agent.vpn.HostVeto {
 *     private val core = CoreHostVeto(...)            // com.webfilter.core.veto.HostVeto
 *     override fun blocks(host: String) = core.decide(host)
 *     override fun reload() = core.reload()
 * } }
 * ```
 * Call `VetoRegistry.install` from `Application.onCreate`: it runs in every process of the app, including `:vpn`,
 * where the tunnel lives.
 */
interface HostVeto {
    /**
     * True when a connection to [host] must be reset. [host] is already normalized: lower case, no trailing dot, no
     * port, no brackets. Called on the forwarder thread, so it must be fast and must not block on I/O.
     * Nameless connections never reach it: the tunnel blocks them itself (`noName = BLOCK`, spike A0.27).
     */
    fun blocks(host: String): Boolean

    /** Re-reads the rules. Called when the parent's rules change; the tunnel keeps running (stopSelf does not cycle it). */
    fun reload()
}

/** Blocks every name. Used when no veto has been installed: unknown rules must not mean an open tunnel. */
object FailClosedVeto : HostVeto {
    override fun blocks(host: String) = true
    override fun reload() = Unit
}

/** Blocks a name or any subdomain of a listed name. In-memory; used by tests and by [DebugFileVeto]. */
class SuffixListVeto(domains: Collection<String>) : HostVeto {
    @Volatile private var set: Set<String> = normalize(domains)

    fun replace(domains: Collection<String>) {
        set = normalize(domains)
    }

    override fun blocks(host: String): Boolean {
        val s = set
        var h = host
        while (true) {
            if (h in s) return true
            val dot = h.indexOf('.')
            if (dot < 0) return false
            h = h.substring(dot + 1)
        }
    }

    override fun reload() = Unit

    private fun normalize(d: Collection<String>) = d.map { it.trim().lowercase().trimEnd('.') }.filter { it.isNotEmpty() }.toSet()
}

/**
 * Debug builds only: blocked domains from `files/wf-veto.txt` (one per line). Device tests write the file and ask the
 * tunnel to [reload]. Absent file = block everything (fail closed), like [FailClosedVeto].
 */
class DebugFileVeto(private val file: java.io.File) : HostVeto {
    private val inner = SuffixListVeto(emptyList())
    @Volatile private var loaded = false

    init { reload() }

    override fun blocks(host: String) = if (!loaded) true else inner.blocks(host)

    override fun reload() {
        if (file.isFile) {
            inner.replace(file.readLines())
            loaded = true
        } else {
            loaded = false
        }
    }

    companion object {
        const val FILE_NAME = "wf-veto.txt"
    }
}

/** The adapter point between the app and the tunnel. */
object VetoRegistry {
    @Volatile private var factory: ((Context) -> HostVeto)? = null

    fun install(f: (Context) -> HostVeto) {
        factory = f
    }

    internal fun create(ctx: Context, debugBuild: Boolean): HostVeto {
        factory?.let { return it(ctx) }
        return if (debugBuild) DebugFileVeto(java.io.File(ctx.filesDir, DebugFileVeto.FILE_NAME)) else FailClosedVeto
    }

    internal fun uninstallForTests() {
        factory = null
    }
}
