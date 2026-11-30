package com.webfilter.agent.share

import com.webfilter.core.engine.RequestKind
import com.webfilter.core.engine.TargetKeys
import com.webfilter.core.urls.UrlNormalizer
import com.webfilter.hubclient.RequestDraft
import com.webfilter.hubclient.RequestOutcome
import java.time.LocalDate

/** Pulls the page address out of what Chrome puts in a share intent (`EXTRA_TEXT`: often "title url", sometimes just the url). */
object SharedUrl {
    private val URL = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
    const val MAX_LENGTH = 2048

    /** The first http(s) address in [text], or null. Trailing punctuation that is not part of an address is dropped. */
    fun extract(text: CharSequence?): String? {
        val match = URL.find(text ?: return null) ?: return null
        val url = match.value.trimEnd('.', ',', ';', ')', ']', '!', '?')
        return url.takeIf { it.length in "http://x".length..MAX_LENGTH }
    }
}

sealed interface DraftResult {
    class Ready(val draft: RequestDraft) : DraftResult
    data object NotAWebAddress : DraftResult
}

/**
 * Builds the access request of a site. The member and the kind come from the platform and the settings, only the address from
 * the caller; the target key is computed here with the engine's own rule (host without "www."), so a request from a child and one
 * from a Windows PC for the same site merge at the hub.
 */
class SiteRequestFactory(private val urls: UrlNormalizer) {
    private val keys = TargetKeys(urls)

    fun create(memberId: String, url: String, today: LocalDate): DraftResult {
        if (url.length > SharedUrl.MAX_LENGTH || !urls.isWebUrl(url) || urls.tryNormalize(url) == null) return DraftResult.NotAWebAddress
        return DraftResult.Ready(RequestDraft(memberId, "url", url, keys.of(RequestKind.Url, url, today)))
    }
}

/** What the share screen tells the child. The Hebrew texts are string resources, chosen by [kind]. */
enum class ShareOutcome {
    Sent, Merged, RateLimited, Cooldown, Queued,

    /** The text had no web address. */
    NoAddress,

    /** This device is not paired with the parents' computer (or the hub revoked it). */
    NotPaired,

    /** A parent has not linked this Android user to a family member yet. */
    NotLinked,

    /** The call to user 0 was refused or failed. */
    Failed,

    /** Shown in the parents' user, which has no use for requests. */
    NotChild;

    companion object {
        fun of(outcome: RequestOutcome): ShareOutcome = when (outcome) {
            RequestOutcome.Created -> Sent
            RequestOutcome.Merged -> Merged
            RequestOutcome.RateLimited -> RateLimited
            RequestOutcome.Cooldown -> Cooldown
            RequestOutcome.Queued -> Queued
        }
    }
}
