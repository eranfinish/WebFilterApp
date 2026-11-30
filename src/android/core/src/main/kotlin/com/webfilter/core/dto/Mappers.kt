package com.webfilter.core.dto

import com.webfilter.core.decisions.ReasonCode
import com.webfilter.core.engine.AccessRequest
import com.webfilter.core.engine.AgentUpload
import com.webfilter.core.engine.EventType
import com.webfilter.core.engine.FamilyEvent
import com.webfilter.core.engine.HubSnapshot
import com.webfilter.core.engine.MemberRuntime
import com.webfilter.core.engine.RequestDecision
import com.webfilter.core.engine.RequestKind
import com.webfilter.core.engine.RequestNames
import com.webfilter.core.engine.RequestStatus
import com.webfilter.core.model.AppMatchType
import com.webfilter.core.model.AppRule
import com.webfilter.core.model.BaselineProtection
import com.webfilter.core.model.DailyLimit
import com.webfilter.core.model.Device
import com.webfilter.core.model.DeviceAccount
import com.webfilter.core.model.FamilyConfig
import com.webfilter.core.model.FamilyMember
import com.webfilter.core.model.FilterMode
import com.webfilter.core.model.MemberCategory
import com.webfilter.core.model.PatternType
import com.webfilter.core.model.Role
import com.webfilter.core.model.Rule
import com.webfilter.core.model.RuleAction
import com.webfilter.core.model.Schedule
import com.webfilter.core.model.WindowsFeatures
import com.webfilter.core.model.YouTubeChannel
import com.webfilter.core.model.YouTubeMode
import com.webfilter.core.time.TimeGrant
import com.webfilter.core.time.UsageLedger
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

/** Settings bundle to engine config and back (the C# `BundleMapper`). Time zones are IANA ids only. */
object BundleMapper {
    fun toConfig(bundle: FamilyBundle): FamilyConfig {
        val config = FamilyConfig(
            timeZone = ZoneId.of(bundle.timeZone),
            members = bundle.members.map {
                FamilyMember(it.id, it.displayName, parse<Role>(it.role), it.age, parse<FilterMode>(it.filterMode), parse<YouTubeMode>(it.youTubeMode),
                    it.blockImageSearch, it.jumpGuard, it.blockYouTubeShorts, it.logSearches, it.blockAds, it.youTubeChannelSearch)
            }.toMutableList(),
            devices = bundle.devices.map { d ->
                Device(d.id, d.os, d.role, d.accounts.map { DeviceAccount(it.accountId, it.name, it.member, it.isAdmin, it.guest && it.member == null) })
            }.toMutableList(),
            memberCategories = bundle.memberCategories.map { MemberCategory(it.member, it.category, parse<RuleAction>(it.action)) }.toMutableList(),
            rules = bundle.rules.map { Rule(it.id, it.member, it.pattern, parse<PatternType>(it.type), parse<RuleAction>(it.action), it.alwaysAllowed, instant(it.expiresAt)) }.toMutableList(),
            schedules = bundle.schedules.map { Schedule(it.member, it.days.toSet(), minutes(it.start), minutes(it.end)) }.toMutableList(),
            dailyLimits = bundle.dailyLimits.map { DailyLimit(it.member, it.days.toSet(), it.minutes) }.toMutableList(),
            youTubeChannels = bundle.youTubeChannels.map { YouTubeChannel(it.channelId, it.handle, it.title, it.member, parse<RuleAction>(it.action)) }.toMutableList(),
            supportedBrowsers = bundle.supportedBrowsers.toMutableList(),
            appRules = bundle.appRules.map { AppRule(it.id, it.member, parse<AppMatchType>(it.match), it.value, parse<RuleAction>(it.action), it.alwaysAllowed, instant(it.expiresAt)) }.toMutableList(),
            windowsFeatures = bundle.windowsFeatures?.let { WindowsFeatures(it.notificationsAndSync, it.oneDrive, it.webSearchInStart) } ?: WindowsFeatures.Default,
            baseline = bundle.baseline?.let { BaselineProtection(it.blockAdult, it.jumpGuard, it.blockAds, it.safeSearch) } ?: BaselineProtection.Default,
        )
        for ((name, domains) in bundle.categories) config.categories[name] = domains
        return config
    }

    fun toBundle(config: FamilyConfig, version: Int): FamilyBundle = FamilyBundle(
        version = version,
        timeZone = config.timeZone.id,
        members = config.members.map {
            MemberDto(it.id, it.displayName, lower(it.role), it.age, lower(it.filterMode), lower(it.youTubeMode),
                it.blockImageSearch, it.jumpGuard, it.blockYouTubeShorts, it.logSearches, it.blockAds, it.youTubeChannelSearch)
        },
        devices = config.devices.map { d -> DeviceDto(d.id, d.os, d.role, d.accounts.map { AccountDto(it.accountId, it.name, it.memberId, it.isAdmin, it.guest) }) },
        categories = config.categories.toMap(),
        memberCategories = config.memberCategories.map { MemberCategoryDto(it.memberId, it.category, lower(it.action)) },
        rules = config.rules.map { RuleDto(it.id, it.memberId, it.pattern, lower(it.type), lower(it.action), it.alwaysAllowed, it.expiresAt?.toString()) },
        schedules = config.schedules.map { ScheduleDto(it.memberId, it.days.sorted(), hhmm(it.startMinute), hhmm(it.endMinute)) },
        dailyLimits = config.dailyLimits.map { DailyLimitDto(it.memberId, it.days.sorted(), it.minutes) },
        youTubeChannels = config.youTubeChannels.map { YouTubeChannelDto(it.channelId, it.handle, it.title, it.memberId, lower(it.action)) },
        supportedBrowsers = config.supportedBrowsers.toList(),
        appRules = config.appRules.map { AppRuleDto(it.id, it.memberId, lower(it.match), it.value, lower(it.action), it.alwaysAllowed, it.expiresAt?.toString()) },
        windowsFeatures = WindowsFeaturesDto(config.windowsFeatures.notificationsAndSync, config.windowsFeatures.oneDrive, config.windowsFeatures.webSearchInStart),
        baseline = BaselineDto(config.baseline.blockAdult, config.baseline.jumpGuard, config.baseline.blockAds, config.baseline.safeSearch),
    )

    internal fun instant(text: String?): Instant? = text?.let { OffsetDateTime.parse(it).toInstant() }

    private inline fun <reified T : Enum<T>> parse(value: String): T =
        enumValues<T>().firstOrNull { it.name.equals(value, ignoreCase = true) } ?: throw IllegalArgumentException("Unknown ${T::class.simpleName} '$value'")

    private fun lower(e: Enum<*>) = e.name.lowercase()

    private fun hhmm(minutes: Int) = "%02d:%02d".format(minutes / 60, minutes % 60)

    private fun minutes(hhmm: String) = hhmm.substring(0, 2).toInt() * 60 + hhmm.substring(3, 5).toInt()
}

/** Engine snapshots and uploads to and from the hub API's DTOs (the C# `SyncMapper`). */
object SyncMapper {
    /** A snapshot as an agent applies it. A decision this version cannot read (a newer hub's kind or status) is left out. */
    fun fromDto(dto: SnapshotDto): HubSnapshot = HubSnapshot(
        dto.version,
        BundleMapper.toConfig(dto.settings),
        dto.runtime.mapValues { (_, r) ->
            MemberRuntime(BundleMapper.instant(r.pausedUntil), BundleMapper.instant(r.homeworkUntil),
                r.grants.map { TimeGrant(LocalDate.parse(it.localDate), it.extraMinutes, it.tempWindowStart, it.tempWindowEnd) }.toMutableList())
        },
        ledger(dto.usage),
        dto.decisions?.mapNotNull { decision(it) },
    )

    fun toDto(upload: AgentUpload, now: Instant): UploadDto = UploadDto(
        upload.deviceId,
        usage(upload.usage, now),
        upload.events.map { UploadEventDto(eventId(it), toDto(it)) },
        upload.queuedRequests.map { toDto(it) },
    )

    fun toDto(r: AccessRequest) = RequestDto(r.id, r.memberId, r.deviceId, r.kind.name.lowercase(), r.target, r.targetKey, r.minutes, r.message,
        r.createdAt.toString(), r.status.name.lowercase(), r.decidedAt?.toString(), r.title, r.handle, r.searchQuery)

    /** A request as received from a hub (the device id is the caller's). YouTube names are cleaned again. */
    fun fromDto(r: RequestDto, deviceId: String): AccessRequest {
        val kind = RequestKind.entries.first { it.name.equals(r.kind, ignoreCase = true) }
        val youtube = kind == RequestKind.YouTube
        return AccessRequest(r.id, r.memberId, deviceId, kind, r.target, r.targetKey, r.minutes, r.message, BundleMapper.instant(r.createdAt)!!,
            title = if (youtube) RequestNames.title(r.title) else null,
            handle = if (youtube) RequestNames.handle(r.handle) else null,
            searchQuery = if (youtube) RequestNames.searchQuery(r.searchQuery) else null)
    }

    fun toDto(e: FamilyEvent) = EventDto(eventWire(e.type), e.at.toString(), e.memberId, e.deviceId,
        if (e.reason == ReasonCode.None) null else e.reason.wire, e.url, e.app, e.remainingMinutes, e.detail)

    fun fromDto(e: EventDto, deviceId: String) = FamilyEvent(parseEvent(e.type), BundleMapper.instant(e.at)!!, e.memberId, deviceId,
        ReasonCode.parseOrNone(e.reason), e.url, e.app, e.remainingMinutes, e.detail)

    /** A stable id of an agent event, so a retried upload does not duplicate it. (Same idea as the C# id, not the same bytes.) */
    fun eventId(e: FamilyEvent): String {
        val text = "${e.type}|${e.at.epochSecond}.${e.at.nano}|${e.memberId}|${e.deviceId}|${e.reason}|${e.url}|${e.app}|${e.remainingMinutes}|${e.detail}"
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02X".format(it) }.substring(0, 32)
    }

    fun eventWire(type: EventType): String = when (type) {
        EventType.TimeWarning -> "time_warning"; EventType.TimeExpired -> "time_expired"; EventType.Blocked -> "blocked"
        EventType.AppBlocked -> "app_blocked"; EventType.AdminChange -> "admin_change"; EventType.AccessRequest -> "access_request"
        EventType.Tamper -> "tamper"; EventType.Search -> "search"; EventType.Override -> "override"; EventType.Service -> "service"
    }

    /** An event type from its wire name; a name this version does not know is a service event. */
    fun parseEvent(wire: String): EventType = EventType.entries.firstOrNull { eventWire(it) == wire } ?: EventType.Service

    private fun decision(d: DecisionDto): RequestDecision? {
        val kind = when (d.kind) { "url" -> RequestKind.Url; "youtube" -> RequestKind.YouTube; "app" -> RequestKind.App; "time" -> RequestKind.Time; else -> return null }
        val status = when (d.status) { "approved" -> RequestStatus.Approved; "denied" -> RequestStatus.Denied; else -> return null }
        return RequestDecision(d.id, d.member, d.device, kind, d.targetKey, status, BundleMapper.instant(d.decidedAt)!!, BundleMapper.instant(d.until))
    }

    /** Only recent usage travels: enough for today in any time zone plus a margin. */
    private const val USAGE_WINDOW_HOURS = 50L

    private fun usage(ledger: UsageLedger, now: Instant): List<UsageDto> {
        val cutoff = UsageLedger.floorMinutes(now.minusSeconds(USAGE_WINDOW_HOURS * 3600))
        return ledger.entries().filter { it.third >= cutoff }.groupBy { it.first to it.second }
            .map { (key, list) -> UsageDto(key.first, key.second, list.map { it.third }.sorted()) }
    }

    private fun ledger(usage: List<UsageDto>): UsageLedger {
        val ledger = UsageLedger()
        for (u in usage) for (m in u.minutes) ledger.markMinute(u.member, u.device, m)
        return ledger
    }
}
