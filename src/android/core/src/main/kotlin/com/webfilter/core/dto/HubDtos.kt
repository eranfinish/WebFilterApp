@file:OptIn(ExperimentalSerializationApi::class)

package com.webfilter.core.dto

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNames

// The hub <-> agent JSON contracts (src/WebFilter.Contracts/Hub). Names follow what System.Text.Json writes with its camelCase
// policy; the alternates in @JsonNames are what the simulation fixtures use (C# reads names case-insensitively).
// Instants stay ISO-8601 strings here so a document round-trips as written; the mappers parse them.

/** The wire settings of the hub's contracts: unknown keys ignored, nulls omitted, defaults written. */
val HubJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
    coerceInputValues = false
}

@Serializable
data class FamilyBundle(
    val version: Int = 0,
    @SerialName("timeZone") @JsonNames("timezone") val timeZone: String,
    val members: List<MemberDto> = emptyList(),
    val devices: List<DeviceDto> = emptyList(),
    val categories: Map<String, List<String>> = emptyMap(),
    val memberCategories: List<MemberCategoryDto> = emptyList(),
    val rules: List<RuleDto> = emptyList(),
    val schedules: List<ScheduleDto> = emptyList(),
    val dailyLimits: List<DailyLimitDto> = emptyList(),
    @SerialName("youTubeChannels") @JsonNames("youtubeChannels") val youTubeChannels: List<YouTubeChannelDto> = emptyList(),
    val supportedBrowsers: List<String> = emptyList(),
    val appRules: List<AppRuleDto> = emptyList(),
    val windowsFeatures: WindowsFeaturesDto? = null,
    val baseline: BaselineDto? = null,
)

/** role: child | teen | adult. filterMode: unrestricted | blocklist | allowlist. youTubeMode: off | restricted | allowlist | unrestricted. */
@Serializable
data class MemberDto(
    val id: String,
    val displayName: String,
    val role: String,
    val age: Int? = null,
    val filterMode: String,
    @SerialName("youTubeMode") @JsonNames("youtubeMode") val youTubeMode: String,
    val blockImageSearch: Boolean = false,
    val jumpGuard: Boolean = false,
    val blockYouTubeShorts: Boolean = false,
    val logSearches: Boolean = false,
    val blockAds: Boolean = false,
    @SerialName("youTubeChannelSearch") val youTubeChannelSearch: Boolean = false,
)

@Serializable
data class WindowsFeaturesDto(val notificationsAndSync: Boolean = true, val oneDrive: Boolean = true, val webSearchInStart: Boolean = false)

@Serializable
data class BaselineDto(val blockAdult: Boolean = true, val jumpGuard: Boolean = true, val blockAds: Boolean = true, val safeSearch: Boolean = true)

@Serializable
data class DeviceDto(val id: String, val os: String, val role: String, val accounts: List<AccountDto> = emptyList())

/** [member] is null until a parent links the account. [guest] is not written when false. */
@Serializable
data class AccountDto(
    val accountId: String,
    val name: String,
    val member: String? = null,
    val isAdmin: Boolean,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val guest: Boolean = false,
)

@Serializable
data class MemberCategoryDto(val member: String, val category: String, val action: String)

/** type: domain | wildcard | prefix | regex. action: allow | block. */
@Serializable
data class RuleDto(
    val id: String,
    val member: String? = null,
    val pattern: String,
    val type: String,
    val action: String,
    val alwaysAllowed: Boolean = false,
    val expiresAt: String? = null,
)

/** days: 0 = Sunday ... 6 = Saturday. start/end: "HH:MM", "24:00" allowed. */
@Serializable
data class ScheduleDto(val member: String, val days: List<Int>, val start: String, val end: String)

@Serializable
data class DailyLimitDto(val member: String, val days: List<Int>, val minutes: Int)

@Serializable
data class YouTubeChannelDto(val channelId: String, val handle: String? = null, val title: String? = null, val member: String? = null, val action: String)

/** match: path | package | publisher. */
@Serializable
data class AppRuleDto(
    val id: String,
    val member: String? = null,
    val match: String,
    val value: String,
    val action: String,
    val alwaysAllowed: Boolean = false,
    val expiresAt: String? = null,
)

// ---- sync (HubApi.cs) ----

@Serializable
data class SnapshotDto(
    val version: Int,
    val settings: FamilyBundle,
    val runtime: Map<String, RuntimeDto> = emptyMap(),
    val usage: List<UsageDto> = emptyList(),
    val decisions: List<DecisionDto>? = null,
)

@Serializable
data class RuntimeDto(val pausedUntil: String? = null, val homeworkUntil: String? = null, val grants: List<GrantDto> = emptyList())

/** localDate: "yyyy-MM-dd" in the family time zone. */
@Serializable
data class GrantDto(val localDate: String, val extraMinutes: Int, val tempWindowStart: Int? = null, val tempWindowEnd: Int? = null)

/** minutes: whole minutes since the Unix epoch (UTC), sorted. */
@Serializable
data class UsageDto(val member: String, val device: String, val minutes: List<Long> = emptyList())

/** kind: url | youtube | app | time. status: approved | denied. */
@Serializable
data class DecisionDto(
    val id: String,
    val member: String,
    val device: String,
    val kind: String,
    val targetKey: String,
    val status: String,
    val decidedAt: String,
    val until: String? = null,
)

@Serializable
data class EventDto(
    val type: String,
    val at: String,
    val memberId: String? = null,
    val deviceId: String? = null,
    val reason: String? = null,
    val url: String? = null,
    val app: String? = null,
    val remainingMinutes: Int? = null,
    val detail: String? = null,
    val admin: String? = null,
)

@Serializable
data class RequestDto(
    val id: String,
    val memberId: String,
    val deviceId: String,
    val kind: String,
    val target: String,
    val targetKey: String,
    val minutes: Int? = null,
    val message: String? = null,
    val createdAt: String,
    val status: String,
    val decidedAt: String? = null,
    val title: String? = null,
    val handle: String? = null,
    val searchQuery: String? = null,
)

@Serializable
data class UploadEventDto(val eventId: String, val event: EventDto)

@Serializable
data class UploadDto(
    val deviceId: String,
    val usage: List<UsageDto> = emptyList(),
    val events: List<UploadEventDto> = emptyList(),
    val queuedRequests: List<RequestDto> = emptyList(),
    val accounts: List<AccountDto>? = null,
)

@Serializable
data class UploadResult(val settingsVersion: Int)

@Serializable
data class CreateRequestDto(val request: RequestDto)

/** result: created | merged | rate_limited | cooldown. */
@Serializable
data class CreateRequestResult(val result: String, val requestId: String? = null)

@Serializable
data class ChangeEvent(val version: Int)
