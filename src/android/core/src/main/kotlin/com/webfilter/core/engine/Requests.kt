package com.webfilter.core.engine

import com.webfilter.core.text.Net
import com.webfilter.core.urls.UrlNormalizer
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

enum class RequestKind { Url, YouTube, App, Time }

enum class RequestStatus { Pending, Approved, Denied }

enum class RequestResult { Created, Merged, RateLimited, Cooldown, Queued, Unavailable }

enum class ApproveScope { Host, Page }

enum class DurationKind { Minutes, Today, Always }

/** How long an approval lasts. [minutes] applies to [DurationKind.Minutes] only. */
data class ApprovalDuration(val kind: DurationKind, val minutes: Int = 0) {
    companion object {
        fun forMinutes(minutes: Int) = ApprovalDuration(DurationKind.Minutes, minutes)
        val Today = ApprovalDuration(DurationKind.Today)
        val Always = ApprovalDuration(DurationKind.Always)
    }
}

class AccessRequest(
    val id: String,
    val memberId: String,
    val deviceId: String,
    val kind: RequestKind,
    /** url: the full URL, youtube: channel id, app: path or package, time: empty. */
    val target: String,
    /** What merging and cooldown compare: host without "www.", channel id, lowercase app path or package, "time:{date}". */
    val targetKey: String,
    val minutes: Int?,
    val message: String?,
    val createdAt: Instant,
    var status: RequestStatus = RequestStatus.Pending,
    var decidedAt: Instant? = null,
    var createdRuleId: String? = null,
    var title: String? = null,
    var handle: String? = null,
    var searchQuery: String? = null,
) {
    fun copy(): AccessRequest = AccessRequest(id, memberId, deviceId, kind, target, targetKey, minutes, message, createdAt, status, decidedAt, createdRuleId, title, handle, searchQuery)
}

/** A request as the child submits it, before the hub assigns an id. */
data class AccessRequestDraft(
    val memberId: String,
    val deviceId: String,
    val kind: RequestKind,
    val target: String,
    val targetKey: String,
    val minutes: Int?,
    val message: String?,
    val createdAt: Instant,
    val title: String? = null,
    val handle: String? = null,
    val searchQuery: String? = null,
) {
    fun toRequest(id: String) = AccessRequest(id, memberId, deviceId, kind, target, targetKey, minutes, message, createdAt, title = title, handle = handle, searchQuery = searchQuery)
}

/** A parent's decision on a request, as the member's devices hear of it (carried in the hub's snapshots). */
data class RequestDecision(
    val requestId: String,
    val memberId: String,
    val deviceId: String,
    val kind: RequestKind,
    val targetKey: String,
    val status: RequestStatus,
    val decidedAt: Instant,
    val until: Instant?,
)

object AccessRequestRules {
    const val MAX_NEW_PER_WINDOW = 5
    val RateWindow: Duration = Duration.ofMinutes(60)
    val Cooldown: Duration = Duration.ofMinutes(60)
    val DecisionWindow: Duration = Duration.ofHours(48)
    const val MAX_DECISIONS_SENT = 100
}

/** The target key of a request: what merging and cooldown compare. */
class TargetKeys(private val urls: UrlNormalizer) {
    fun of(kind: RequestKind, target: String, localDate: LocalDate): String = when (kind) {
        RequestKind.Url -> urls.tryNormalize(target)?.let { stripWww(it.host) } ?: Net.lowerInvariant(target)
        RequestKind.YouTube -> target
        RequestKind.App -> Net.lowerInvariant(target)
        RequestKind.Time -> "time:$localDate"
    }

    private fun stripWww(host: String) = if (host.startsWith("www.")) host.substring(4) else host
}

/**
 * The names a YouTube request carries (PROTECTION-SPEC section 15): shown to the parents only, cleaned on the way in:
 * trimmed, no control or direction characters, bounded length, a handle as "@name" in lower case.
 */
object RequestNames {
    const val MAX_TITLE = 100
    const val MAX_HANDLE = 101
    const val MAX_SEARCH_QUERY = 200

    fun title(value: String?): String? = clean(value, MAX_TITLE)

    fun searchQuery(value: String?): String? = clean(value, MAX_SEARCH_QUERY)

    fun handle(value: String?): String? {
        var text = value?.let { Net.trim(it) }
        if (text.isNullOrEmpty()) return null
        if (text[0] != '@') text = "@$text"
        if (text.length < 2 || text.length > MAX_HANDLE) return null
        for (c in text.substring(1)) {
            if (!Character.isLetterOrDigit(c) && c != '.' && c != '_' && c != '-' && c != '·') return null
        }
        return Net.lowerInvariant(text)
    }

    private fun clean(value: String?, max: Int): String? {
        if (value == null) return null
        val sb = StringBuilder()
        for (c in value) {
            if (Character.getType(c) == Character.FORMAT.toInt() && c != '‌' && c != '‍') continue
            sb.append(if (Character.getType(c) == Character.CONTROL.toInt() || Net.isWhiteSpace(c)) ' ' else c)
        }
        val text = sb.toString().split(' ').filter { it.isNotEmpty() }.joinToString(" ")
        if (text.isEmpty()) return null
        return if (text.length <= max) text else text.substring(0, max).trimEnd { Net.isWhiteSpace(it) }
    }
}
