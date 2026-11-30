package com.webfilter.core.engine

import com.webfilter.core.decisions.DecisionResult
import com.webfilter.core.decisions.ReasonCode
import com.webfilter.core.model.AppMatchType
import com.webfilter.core.model.AppRule
import com.webfilter.core.model.BaselineProtection
import com.webfilter.core.model.DeviceAccount
import com.webfilter.core.model.EffectiveUrlPolicy
import com.webfilter.core.model.FamilyConfig
import com.webfilter.core.model.FilterMode
import com.webfilter.core.model.Rule
import com.webfilter.core.model.RuleAction
import com.webfilter.core.model.YouTubeChannel
import com.webfilter.core.model.YouTubeMode
import com.webfilter.core.text.Net
import com.webfilter.core.time.MemberTimeRules
import com.webfilter.core.time.TimeCalculator
import com.webfilter.core.time.TimeQuery
import com.webfilter.core.time.TimeState
import com.webfilter.core.time.TimeStatus
import com.webfilter.core.time.UsageLedger
import com.webfilter.core.urls.NormalizedUrl
import com.webfilter.core.urls.PatternMatcher
import com.webfilter.core.urls.RuleEvaluator
import com.webfilter.core.urls.UrlNormalizer
import com.webfilter.core.youtube.YouTubeSite
import com.webfilter.core.youtube.YouTubeUrl
import com.webfilter.core.youtube.YouTubeUrlKind
import com.webfilter.core.youtube.YouTubeUrlParser
import java.time.Instant

/** What the content script reports from a YouTube page. */
data class YouTubePage(val url: String, val channelId: String? = null, val handle: String? = null)

/** What an app is known by: a Windows path, an Android (or Store) package name, or a publisher. */
data class AppIdentity(val path: String? = null, val pkg: String? = null, val publisher: String? = null)

/** What the native host may read when the service is down: restricted or not, and always-allowed rules. */
data class ProfileCacheEntry(val restricted: Boolean, val alwaysAllowed: List<Rule>)

/** Everything a decision needs: the settings bundle, parent-set runtime state, usage, and device-local pauses. */
class PolicyView(
    val config: FamilyConfig,
    val runtime: Map<String, MemberRuntime>,
    val usage: UsageLedger,
    val localPauses: Map<String, Instant>,
    private val policies: PolicyCache? = null,
) {
    fun urlPolicy(memberId: String, now: Instant): EffectiveUrlPolicy =
        if (policies != null && policies.config === config) policies.get(memberId, now) else EffectiveUrlPolicy.forMember(config, memberId, now)

    /** The parents' baseline policy of an unrestricted member, or of administrators linked to nobody (null). */
    fun baselinePolicy(memberId: String?, now: Instant): EffectiveUrlPolicy =
        if (policies != null && policies.config === config) policies.getBaseline(memberId, now) else EffectiveUrlPolicy.forBaseline(config, memberId, now)

    fun runtimeOf(memberId: String): MemberRuntime = runtime[memberId] ?: Empty

    fun isPaused(memberId: String, now: Instant): Boolean =
        runtimeOf(memberId).isPaused(now) || localPauses[memberId]?.let { now < it } == true

    private companion object { val Empty = MemberRuntime() }
}

/** The decision order of MVP-PLAN section 6 for URLs, YouTube pages and apps. Port of the C# `Decider`. */
class Decider(val urls: UrlNormalizer = UrlNormalizer()) {
    private val matcher = PatternMatcher(urls)
    private val evaluator = RuleEvaluator(matcher, urls)
    private val youtubeParser = YouTubeUrlParser(urls)

    val youTube: YouTubeUrlParser get() = youtubeParser
    val targetKeys = TargetKeys(urls)

    fun time(view: PolicyView, memberId: String, now: Instant): TimeStatus {
        val member = view.config.member(memberId)
        if (!member.isRestricted) return TimeStatus(TimeState.Unlimited, 0, null, null, null, true)
        val zone = view.config.timeZone
        val today = TimeCalculator.localDate(now, zone)
        val used = view.usage.creditedMinutes(memberId, today, zone, now)
        val grants = view.runtimeOf(memberId).grants.filter { it.localDate == today }
        return TimeCalculator.evaluate(TimeQuery(MemberTimeRules.forMember(view.config, memberId), zone, now, used, grants))
    }

    /** Whether a browsing (or screen-on) heartbeat at [now] counts towards the member's time. */
    fun countsTowardsTime(view: PolicyView, memberId: String, now: Instant): Boolean {
        val member = view.config.member(memberId)
        if (!member.isRestricted || view.isPaused(memberId, now) || view.runtimeOf(memberId).isInHomework(now)) return false
        return time(view, memberId, now).browsingAllowed
    }

    /**
     * Android screen time: as [countsTowardsTime], except that a heartbeat in an always-allowed app is not counted
     * (ANDROID-PLAN section 4). Not in the C# engine.
     */
    fun countsScreenTime(view: PolicyView, memberId: String, app: AppIdentity?, now: Instant): Boolean {
        if (app != null && alwaysAllowedAppRule(view, memberId, app, now) != null) return false
        return countsTowardsTime(view, memberId, now)
    }

    fun url(view: PolicyView, memberId: String, rawUrl: String, now: Instant): DecisionResult {
        if (!urls.isWebUrl(rawUrl)) return DecisionResult.NotApplicable
        val member = view.config.member(memberId)
        if (!member.isRestricted) return baseline(view, memberId, rawUrl, now)
        if (view.isPaused(memberId, now)) return DecisionResult.allow(ReasonCode.AllowedPaused)
        val url = urls.tryNormalize(rawUrl) ?: return DecisionResult.block(ReasonCode.BlockedRule)

        val policy = view.urlPolicy(memberId, now)
        // Built-in blocks hold in every state the member is filtered in, and beat always-allowed and educational sites.
        evaluator.builtinBlock(policy, url)?.let { return it }
        if (view.runtimeOf(memberId).isInHomework(now)) return homework(view, policy, url)

        timeBlock(view, memberId, now)?.let { reason ->
            val always = evaluator.matchingAlwaysAllowed(policy, url)
            return if (always != null) DecisionResult.allow(ReasonCode.AllowedAlways, always.id) else DecisionResult.block(reason)
        }

        if (youtubeParser.isYouTubeHost(url.host))
            return if (member.youTubeMode == YouTubeMode.Off && !youtubeParser.isSignInHost(url.host)) DecisionResult.block(ReasonCode.BlockedYouTubeOff)
            else DecisionResult.allow(ReasonCode.AllowedDefault)

        return evaluator.evaluate(policy, url)
    }

    /**
     * The parents' own browsing (PROTECTION-SPEC section 13): an unrestricted member's account, or an administrator
     * account linked to nobody ([memberId] null).
     */
    fun baseline(view: PolicyView, memberId: String?, rawUrl: String, now: Instant): DecisionResult {
        if (!urls.isWebUrl(rawUrl)) return DecisionResult.NotApplicable
        val url = urls.tryNormalize(rawUrl)
        if (!view.config.baseline.blockAdult || url == null || !evaluator.isInCategory(view.config, BaselineProtection.ADULT_CATEGORY, url))
            return DecisionResult.allow(ReasonCode.AllowedUnrestricted)
        val result = evaluator.evaluate(view.baselinePolicy(memberId, now), url)
        return if (result.reason == ReasonCode.AllowedDefault) DecisionResult.allow(ReasonCode.AllowedUnrestricted) else result
    }

    /** A non-admin account not yet linked to a family member: only always-allowed global sites, and Google sign-in's cookie host. */
    fun unlinkedUrl(view: PolicyView, rawUrl: String, now: Instant): DecisionResult {
        if (!urls.isWebUrl(rawUrl)) return DecisionResult.NotApplicable
        val url = urls.tryNormalize(rawUrl) ?: return DecisionResult.block(ReasonCode.BlockedNotInAllowlist)
        if (youtubeParser.isSignInHost(url.host)) return DecisionResult.allow(ReasonCode.AllowedDefault)
        val always = view.config.rules.filter { it.memberId == null && it.alwaysAllowed && it.isActiveAt(now) }
        val policy = EffectiveUrlPolicy("", FilterMode.Allowlist, YouTubeMode.Off, emptyList(), always, emptyList())
        return evaluator.evaluate(policy, url)
    }

    fun youTube(view: PolicyView, memberId: String, page: YouTubePage, now: Instant): DecisionResult {
        val member = view.config.member(memberId)
        if (!member.isRestricted) return DecisionResult.allow(ReasonCode.AllowedUnrestricted)
        if (view.isPaused(memberId, now)) return DecisionResult.allow(ReasonCode.AllowedPaused)
        if (view.runtimeOf(memberId).isInHomework(now)) return DecisionResult.block(ReasonCode.BlockedHomework)
        timeBlock(view, memberId, now)?.let { return DecisionResult.block(it) }

        when (member.youTubeMode) {
            YouTubeMode.Off -> return DecisionResult.block(ReasonCode.BlockedYouTubeOff)
            YouTubeMode.Unrestricted -> return DecisionResult.allow(ReasonCode.AllowedDefault)
            else -> {}
        }

        val parsed = youtubeParser.parse(page.url)
        val channelId = resolveChannel(view.config, memberId, page, parsed)
        val record = if (channelId == null) null else channelRecord(view.config, memberId, channelId)

        if (member.youTubeMode == YouTubeMode.Restricted)
            return if (record?.action == RuleAction.Block) DecisionResult.block(ReasonCode.BlockedYouTubeChannel) else DecisionResult.allow(ReasonCode.AllowedDefault)

        // Allowlist mode. A member who may search for channels sees results restricted to channels on youtube.com.
        if (parsed.kind == YouTubeUrlKind.Search && member.youTubeChannelSearch && parsed.searchQuery != null)
            return if (parsed.channelsOnly && parsed.site == YouTubeSite.Www) DecisionResult.allow(ReasonCode.AllowedDefault)
            else DecisionResult.redirect(ReasonCode.RedirectYouTubeChannelSearch)
        if (parsed.kind == YouTubeUrlKind.Home || parsed.kind == YouTubeUrlKind.Search) return DecisionResult.redirect(ReasonCode.RedirectYouTubeHome)
        if (parsed.kind == YouTubeUrlKind.Other || parsed.kind == YouTubeUrlKind.Playlist || parsed.kind == YouTubeUrlKind.NotYouTube)
            return DecisionResult.allow(ReasonCode.AllowedDefault)
        if (channelId == null) return DecisionResult.block(ReasonCode.BlockedYouTubeUnknown)
        return if (record?.action == RuleAction.Allow) DecisionResult.allow(ReasonCode.AllowedYouTubeChannel) else DecisionResult.block(ReasonCode.BlockedYouTubeChannel)
    }

    fun app(view: PolicyView, memberId: String, app: AppIdentity, now: Instant): DecisionResult {
        val member = view.config.member(memberId)
        if (!member.isRestricted) return DecisionResult.allow(ReasonCode.AllowedUnrestricted)
        if (view.isPaused(memberId, now)) return DecisionResult.allow(ReasonCode.AllowedPaused)
        if (app.path != null && view.config.supportedBrowsers.any { it.equals(app.path, ignoreCase = true) })
            return DecisionResult.allow(ReasonCode.AllowedBrowser)

        val rules = view.config.appRules.filter { (it.memberId == null || it.memberId == memberId) && it.isActiveAt(now) && matches(it, app) }
        rules.firstOrNull { it.alwaysAllowed && it.action == RuleAction.Allow }?.let { return DecisionResult.allow(ReasonCode.AllowedAlways, it.id) }
        timeBlock(view, memberId, now)?.let { return DecisionResult.block(it) }

        // Member rules first, block wins a tie, then global rules.
        for (scope in listOf(rules.filter { it.memberId == memberId }, rules.filter { it.memberId == null })) {
            scope.firstOrNull { it.action == RuleAction.Block }?.let { return DecisionResult.block(ReasonCode.BlockedAppNetwork, it.id) }
            scope.firstOrNull { it.action == RuleAction.Allow }?.let { return DecisionResult.allow(ReasonCode.AllowedRule, it.id) }
        }
        return DecisionResult.block(ReasonCode.BlockedAppNetwork)
    }

    /** The native host's own answer while the service is unreachable (README section 9). */
    fun failClosed(account: DeviceAccount, cache: ProfileCacheEntry?, rawUrl: String): DecisionResult {
        if (!urls.isWebUrl(rawUrl)) return DecisionResult.NotApplicable
        if (account.isAdmin) return DecisionResult.allow(ReasonCode.AllowedUnrestricted)
        if (cache == null) return DecisionResult.block(ReasonCode.BlockedServiceUnavailable)
        if (!cache.restricted) return DecisionResult.allow(ReasonCode.AllowedUnrestricted)
        urls.tryNormalize(rawUrl)?.let { url ->
            val policy = EffectiveUrlPolicy("", FilterMode.Allowlist, YouTubeMode.Off, emptyList(), cache.alwaysAllowed, emptyList())
            evaluator.matchingAlwaysAllowed(policy, url)?.let { return DecisionResult.allow(ReasonCode.AllowedAlways, it.id) }
        }
        return DecisionResult.block(ReasonCode.BlockedServiceUnavailable)
    }

    fun profileFor(config: FamilyConfig, account: DeviceAccount, now: Instant): ProfileCacheEntry {
        val globalAlways = config.rules.filter { it.memberId == null && it.alwaysAllowed && it.isActiveAt(now) }
        if (account.memberId == null) return ProfileCacheEntry(true, globalAlways)
        val member = config.member(account.memberId)
        val memberAlways = config.rules.filter { it.memberId == member.id && it.alwaysAllowed && it.isActiveAt(now) }
        return ProfileCacheEntry(member.isRestricted, globalAlways + memberAlways)
    }

    private fun alwaysAllowedAppRule(view: PolicyView, memberId: String, app: AppIdentity, now: Instant): AppRule? =
        view.config.appRules.firstOrNull {
            (it.memberId == null || it.memberId == memberId) && it.isActiveAt(now) && matches(it, app) && it.alwaysAllowed && it.action == RuleAction.Allow
        }

    private fun timeBlock(view: PolicyView, memberId: String, now: Instant): ReasonCode? = when (time(view, memberId, now).state) {
        TimeState.OutsideWindow -> ReasonCode.BlockedTimeWindow
        TimeState.Expired -> ReasonCode.BlockedDailyLimit
        else -> null
    }

    private fun homework(view: PolicyView, policy: EffectiveUrlPolicy, url: NormalizedUrl): DecisionResult {
        // YouTube pages are blocked during homework, so the YouTube hosts are too; Google sign-in's cookie host never is.
        if (youtubeParser.isYouTubeHost(url.host))
            return if (youtubeParser.isSignInHost(url.host)) DecisionResult.allow(ReasonCode.AllowedDefault) else DecisionResult.block(ReasonCode.BlockedHomework)
        evaluator.matchingAlwaysAllowed(policy, url)?.let { return DecisionResult.allow(ReasonCode.AllowedAlways, it.id) }
        return if (evaluator.isInCategory(view.config, FamilyConfig.EDUCATIONAL_CATEGORY, url)) DecisionResult.allow(ReasonCode.AllowedHomework)
        else DecisionResult.block(ReasonCode.BlockedHomework)
    }

    private fun resolveChannel(config: FamilyConfig, memberId: String, page: YouTubePage, parsed: YouTubeUrl): String? {
        page.channelId?.let { return it }
        parsed.channelId?.let { return it }
        val handle = (page.handle ?: parsed.handle)?.let { Net.lowerInvariant(it) } ?: return null
        return config.youTubeChannels.filter { it.memberId == null || it.memberId == memberId }
            .firstOrNull { it.handle.equals(handle, ignoreCase = true) }?.channelId
    }

    private fun channelRecord(config: FamilyConfig, memberId: String, channelId: String): YouTubeChannel? =
        config.youTubeChannels.firstOrNull { it.memberId == memberId && it.channelId == channelId }
            ?: config.youTubeChannels.firstOrNull { it.memberId == null && it.channelId == channelId }

    private fun matches(rule: AppRule, app: AppIdentity): Boolean = when (rule.match) {
        AppMatchType.Path -> app.path != null && rule.value.equals(app.path, ignoreCase = true)
        AppMatchType.Package -> app.pkg != null && rule.value.equals(app.pkg, ignoreCase = true)
        AppMatchType.Publisher -> app.publisher != null && rule.value.equals(app.publisher, ignoreCase = true)
    }
}
