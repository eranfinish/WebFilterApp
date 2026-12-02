package com.webfilter.agent.share

import com.webfilter.agent.link.DurableFile
import java.io.File
import java.time.Clock
import java.time.Duration

/**
 * The pages this child asked the parents for and that are still closed to them, on the child's own storage. Chrome does not
 * reload its block page when the policy changes, so when an approval arrives the child is told by a notification that opens
 * the page ([ApprovalNotifier]); this list is how the child knows which pages it asked for. One line per page:
 * `<epoch ms>\t<url>` (a shared URL never holds a tab or a line break: [SharedUrl] extracts it). A page waits [MAX_AGE] at
 * most (a request the parents never answer is not tracked forever), and the list keeps the newest [MAX_ITEMS].
 */
class PendingShares(private val file: File, private val clock: Clock = Clock.systemUTC()) {
    data class Item(val url: String, val askedAtMs: Long)

    fun add(url: String) = synchronized(LOCK) {
        val now = clock.millis()
        val items = load(now).filter { it.url != url } + Item(url, now)
        save(items.takeLast(MAX_ITEMS))
    }

    /** Removes and returns, oldest first, the pages [isAllowed] now opens; drops the ones that waited too long. */
    fun takeAllowed(isAllowed: (String) -> Boolean): List<String> = synchronized(LOCK) {
        if (!file.exists()) return@synchronized emptyList()
        val items = load(clock.millis())
        val (open, still) = items.partition { runCatching { isAllowed(it.url) }.getOrDefault(false) }
        // Written only when something changed (a page opened or one expired): this runs after every policy apply and tick.
        if (still.size != stored) save(still)
        open.map { it.url }
    }

    fun all(): List<Item> = synchronized(LOCK) { load(clock.millis()) }

    /** How many lines the last [load] read from the file (expired and unreadable ones included). */
    private var stored = 0

    private fun load(now: Long): List<Item> {
        val text = try { DurableFile.read(file) } catch (e: Exception) { null }
        stored = text?.lineSequence()?.count { it.isNotEmpty() } ?: 0
        if (text == null) return emptyList()
        return text.lineSequence().mapNotNull { line ->
            val tab = line.indexOf('\t')
            if (tab <= 0) null else line.substring(0, tab).toLongOrNull()?.let { Item(line.substring(tab + 1), it) }
        }.filter { it.url.isNotEmpty() && now - it.askedAtMs in 0..MAX_AGE.toMillis() }.toList()
    }

    private fun save(items: List<Item>) {
        DurableFile.write(file, items.joinToString("") { "${it.askedAtMs}\t${it.url}\n" })
    }

    companion object {
        const val FILE_NAME = "pending-shares.txt"
        const val MAX_ITEMS = 20
        val MAX_AGE: Duration = Duration.ofHours(24)
        /** One lock for the process: the share screen adds and the child's worker takes, on the same file. */
        private val LOCK = Any()
    }
}
