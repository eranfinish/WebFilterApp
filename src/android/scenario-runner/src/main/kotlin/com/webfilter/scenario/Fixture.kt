package com.webfilter.scenario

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
import com.webfilter.core.model.YouTubeChannel
import com.webfilter.core.model.YouTubeMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

// ---- small JSON accessors (the scenario files are not DTOs) ----

internal fun JsonElement?.obj(): JsonObject = this!!.jsonObject
internal fun JsonElement?.arr(): JsonArray = this?.jsonArray ?: JsonArray(emptyList())
internal fun JsonElement?.str(key: String): String = (this!!.jsonObject[key] ?: error("missing '$key' in $this")).jsonPrimitive.content
internal fun JsonElement?.optStr(key: String): String? = (this as? JsonObject)?.get(key)?.let { if (it is JsonPrimitive && it.isString) it.content else null }
internal fun JsonElement?.optInt(key: String): Int? = (this as? JsonObject)?.get(key)?.jsonPrimitive?.intOrNull
internal fun JsonElement?.optBool(key: String): Boolean? = (this as? JsonObject)?.get(key)?.jsonPrimitive?.booleanOrNull
internal fun JsonElement?.has(key: String): Boolean = (this as? JsonObject)?.containsKey(key) == true
internal fun JsonElement?.child(key: String): JsonElement? = (this as? JsonObject)?.get(key)

/** Builds a [FamilyConfig] from a fixture plus a scenario's setup patch (tests/simulation/README.md section 3). */
object FixtureLoader {
    fun load(fixture: JsonObject, setup: JsonObject?): FamilyConfig {
        val zone = ZoneId.of(fixture.str("timezone"))
        val config = FamilyConfig(
            timeZone = zone,
            members = fixture.child("members").arr().map { parseMember(it) }.toMutableList(),
            devices = fixture.child("devices").arr().map { parseDevice(it) }.toMutableList(),
            memberCategories = fixture.child("memberCategories").arr().map { parseMemberCategory(it) }.toMutableList(),
            rules = fixture.child("rules").arr().map { parseRule(it, zone) }.toMutableList(),
            schedules = fixture.child("schedules").arr().map { parseSchedule(it) }.toMutableList(),
            dailyLimits = fixture.child("dailyLimits").arr().map { parseLimit(it) }.toMutableList(),
            youTubeChannels = fixture.child("youtubeChannels").arr().map { parseChannel(it) }.toMutableList(),
            supportedBrowsers = fixture.child("supportedBrowsers").arr().map { it.jsonPrimitive.content }.toMutableList(),
            appRules = fixture.child("appRules").arr().map { parseAppRule(it) }.toMutableList(),
            baseline = parseBaseline(setup?.get("baseline")),
        )
        for ((name, domains) in fixture.child("categories").obj()) config.categories[name] = domains.arr().map { it.jsonPrimitive.content }
        if (setup != null) applySetup(config, setup)
        return config
    }

    private fun applySetup(config: FamilyConfig, setup: JsonObject) {
        for (patch in setup.child("members").arr()) {
            val index = config.members.indexOfFirst { it.id == patch.str("id") }
            config.members[index] = patchMember(config.members[index], patch.obj())
        }
        val scheduled = setup.child("schedules").arr().map { parseSchedule(it) }
        for (memberId in scheduled.map { it.memberId }.distinct()) config.schedules.removeAll { it.memberId == memberId }
        config.schedules.addAll(scheduled)

        for (limit in setup.child("dailyLimits").arr().map { parseLimit(it) }) {
            // Replace this member's limit on exactly these days, keeping the fixture's other days.
            val affected = config.dailyLimits.filter { it.memberId == limit.memberId && it.days.any { d -> d in limit.days } }
            for (old in affected) {
                config.dailyLimits.remove(old)
                val rest = old.days - limit.days
                if (rest.isNotEmpty()) config.dailyLimits.add(old.copy(days = rest))
            }
            config.dailyLimits.add(limit)
        }
        for ((name, domains) in setup.child("categories") as? JsonObject ?: JsonObject(emptyMap())) config.categories[name] = domains.arr().map { it.jsonPrimitive.content }
        config.rules.addAll(setup.child("rules").arr().map { parseRule(it, config.timeZone) })
        config.memberCategories.addAll(setup.child("memberCategories").arr().map { parseMemberCategory(it) })
        config.youTubeChannels.addAll(setup.child("youtubeChannels").arr().map { parseChannel(it) })
        config.appRules.addAll(setup.child("appRules").arr().map { parseAppRule(it) })
    }

    fun patchMember(member: FamilyMember, patch: JsonObject): FamilyMember = member.copy(
        displayName = patch.optStr("displayName") ?: member.displayName,
        role = patch.optStr("role")?.let { parseRole(it) } ?: member.role,
        age = patch.optInt("age") ?: member.age,
        filterMode = patch.optStr("filterMode")?.let { parseFilterMode(it) } ?: member.filterMode,
        youTubeMode = patch.optStr("youtubeMode")?.let { parseYouTubeMode(it) } ?: member.youTubeMode,
        blockImageSearch = patch.optBool("blockImageSearch") ?: member.blockImageSearch,
        jumpGuard = patch.optBool("jumpGuard") ?: member.jumpGuard,
        blockYouTubeShorts = patch.optBool("blockYouTubeShorts") ?: member.blockYouTubeShorts,
        logSearches = patch.optBool("logSearches") ?: member.logSearches,
        blockAds = patch.optBool("blockAds") ?: member.blockAds,
        youTubeChannelSearch = patch.optBool("youTubeChannelSearch") ?: member.youTubeChannelSearch,
    )

    private fun parseMember(n: JsonElement) = patchMember(
        FamilyMember(n.str("id"), n.optStr("displayName") ?: n.str("id"), parseRole(n.str("role")), n.optInt("age"),
            parseFilterMode(n.str("filterMode")), parseYouTubeMode(n.str("youtubeMode"))), n.obj())

    private fun parseDevice(n: JsonElement) = Device(n.str("id"), n.str("os"), n.str("role"), n.child("accounts").arr().map { a ->
        DeviceAccount(a.str("accountId"), a.str("name"), a.optStr("member"), a.child("isAdmin")!!.jsonPrimitive.boolean, a.optBool("guest") ?: false)
    })

    fun parseRule(n: JsonElement, zone: ZoneId) = Rule(n.str("id"), n.optStr("member"), n.str("pattern"), parsePatternType(n.str("type")),
        parseAction(n.str("action")), n.optBool("alwaysAllowed") ?: false, n.optStr("expiresAt")?.let { LocalTimes.toInstant(LocalDateTime.parse(it), zone) })

    private fun parseMemberCategory(n: JsonElement) = MemberCategory(n.str("member"), n.str("category"), parseAction(n.str("action")))

    /** The setup's baseline switches (PROTECTION-SPEC section 13); a missing section or switch is on. */
    private fun parseBaseline(n: JsonElement?): BaselineProtection =
        if (n == null) BaselineProtection.Default
        else BaselineProtection(n.optBool("blockAdult") ?: true, n.optBool("jumpGuard") ?: true, n.optBool("blockAds") ?: true, n.optBool("safeSearch") ?: true)

    private fun parseSchedule(n: JsonElement) = Schedule(n.str("member"), days(n), minutes(n.str("start")), minutes(n.str("end")))

    private fun parseLimit(n: JsonElement) = DailyLimit(n.str("member"), days(n), n.child("minutes")!!.jsonPrimitive.int)

    private fun parseChannel(n: JsonElement) = YouTubeChannel(n.str("channelId"), n.optStr("handle"), n.optStr("title"), n.optStr("member"), parseAction(n.str("action")))

    private fun parseAppRule(n: JsonElement) = AppRule(n.str("id"), n.optStr("member"),
        when (n.str("match")) { "path" -> AppMatchType.Path; "package" -> AppMatchType.Package; else -> AppMatchType.Publisher },
        n.str("value"), parseAction(n.str("action")), n.optBool("alwaysAllowed") ?: false)

    private fun days(n: JsonElement) = n.child("days").arr().map { it.jsonPrimitive.int }.toSet()

    private fun minutes(hhmm: String) = if (hhmm == "24:00") 1440 else hhmm.substring(0, 2).toInt() * 60 + hhmm.substring(3, 5).toInt()

    fun parseRole(s: String) = when (s) { "child" -> Role.Child; "teen" -> Role.Teen; else -> Role.Adult }
    fun parseFilterMode(s: String) = when (s) { "blocklist" -> FilterMode.Blocklist; "allowlist" -> FilterMode.Allowlist; else -> FilterMode.Unrestricted }
    fun parseYouTubeMode(s: String) = when (s) { "off" -> YouTubeMode.Off; "restricted" -> YouTubeMode.Restricted; "allowlist" -> YouTubeMode.Allowlist; else -> YouTubeMode.Unrestricted }
    fun parsePatternType(s: String) = when (s) { "domain" -> PatternType.Domain; "wildcard" -> PatternType.Wildcard; "prefix" -> PatternType.Prefix; else -> PatternType.Regex }
    fun parseAction(s: String) = if (s == "allow") RuleAction.Allow else RuleAction.Block
}

/** Scenario times are local wall-clock in the family time zone. */
object LocalTimes {
    /**
     * A local time as an instant, the way .NET's `TimeZoneInfo.GetUtcOffset` reads an unspecified time: a repeated time
     * (clocks going back) and a skipped one (going forward) both take the zone's standard offset.
     */
    fun toInstant(local: LocalDateTime, zone: ZoneId): Instant {
        val rules = zone.rules
        val offsets = rules.getValidOffsets(local)
        val offset = if (offsets.size == 1) offsets[0] else rules.getStandardOffset(local.toInstant(java.time.ZoneOffset.UTC))
        return local.toInstant(offset)
    }

    /** "HH:MM[:SS]" on the current local date, or "YYYY-MM-DDTHH:MM[:SS]". */
    fun parse(value: String, now: Instant, zone: ZoneId): Instant {
        if (value.contains('T')) return toInstant(LocalDateTime.parse(value), zone)
        val date: LocalDate = now.atZone(zone).toLocalDate()
        return toInstant(LocalDateTime.of(date, LocalTime.parse(value)), zone)
    }

    fun hhmm(instant: Instant, zone: ZoneId): String = instant.atZone(zone).let { "%02d:%02d".format(it.hour, it.minute) }

    fun full(instant: Instant, zone: ZoneId): String = instant.atZone(zone).let { "%04d-%02d-%02dT%02d:%02d".format(it.year, it.monthValue, it.dayOfMonth, it.hour, it.minute) }
}
