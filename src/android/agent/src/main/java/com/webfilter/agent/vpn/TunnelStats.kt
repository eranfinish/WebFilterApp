package com.webfilter.agent.vpn

import android.content.Context
import java.io.File

/**
 * Diagnostics shared between the tunnel process (`:vpn`) and the rest of the app: the forwarder's counters, written to
 * `files/vpn-stats.txt` twice a second while the tunnel runs. Counters only: no hosts, no addresses, no URLs, no accounts.
 */
object TunnelStats {
    const val FILE_NAME = "vpn-stats.txt"
    private const val STALE_MS = 3_000L

    fun file(ctx: Context) = File(ctx.filesDir, FILE_NAME)

    fun read(ctx: Context): Map<String, Long> = parse(file(ctx).takeIf { it.isFile }?.readText() ?: "")

    fun parse(text: String): Map<String, Long> =
        text.lines().mapNotNull { l ->
            val i = l.indexOf('=')
            if (i <= 0) null else l.substring(0, i) to (l.substring(i + 1).trim().toLongOrNull() ?: return@mapNotNull null)
        }.toMap()

    fun render(m: Map<String, Long>): String = m.entries.joinToString("\n") { "${it.key}=${it.value}" } + "\n"

    /** True when the tunnel process says it is up and its heartbeat is fresh. */
    fun isUp(stats: Map<String, Long>, nowMs: Long = System.currentTimeMillis()): Boolean =
        stats["up"] == 1L && nowMs - (stats["heartbeat_ms"] ?: 0L) < STALE_MS

    /** Writes the counters twice a second until [stop]. Daemon thread of the tunnel process. */
    class Writer(private val file: File, private val counters: Counters) : Thread("wf-stats") {
        @Volatile private var running = true

        init { isDaemon = true }

        override fun run() {
            while (running) {
                flush()
                try { sleep(500) } catch (e: InterruptedException) { break }
            }
        }

        fun flush() {
            try {
                counters.set("heartbeat_ms", System.currentTimeMillis())
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(render(counters.snapshot()))
                if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
            } catch (e: Exception) {
                // diagnostics must never take the tunnel down
            }
        }

        fun halt() {
            running = false
            interrupt()
        }
    }
}
