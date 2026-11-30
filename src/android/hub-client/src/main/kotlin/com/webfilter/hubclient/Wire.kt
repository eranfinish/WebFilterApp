package com.webfilter.hubclient

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

// Hub <-> agent wire DTOs. They mirror src/WebFilter.Contracts/Hub/HubApi.cs and the records it uses (camelCase, nulls
// omitted, instants as ISO-8601 strings). The C# records are positional, so a list the agent leaves out arrives as null and the
// hub fails with a 500: every list is always written (encodeDefaults). Dates stay strings: this module never does date maths on
// them, and the hub parses them itself.
//
// Deliberately NOT here: the family bundle. It travels as a raw JsonElement; :core owns its model.

/** The JSON settings every call uses. */
val HubJson: Json = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = true
}

/** The only value the hub's `Os` field takes for this agent. */
const val OS_ANDROID = "android"

/** `AccountId` of an Android user (`UserManager.getSerialNumberForUser`), opaque to the hub. */
fun androidAccountId(userSerial: Long): String = "android-user:$userSerial"

@Serializable
data class PairRequest(val deviceId: String, val deviceName: String, val os: String, val csrBase64: String, val proof: String)

@Serializable
data class PairResponse(val hubId: String, val clientCertificateBase64: String, val hubCaCertificateBase64: String, val proof: String)

@Serializable
data class SnapshotDto(
    val version: Int,
    /** The family bundle, raw. */
    val settings: JsonElement,
    val runtime: Map<String, RuntimeDto> = emptyMap(),
    val usage: List<UsageDto> = emptyList(),
    val decisions: List<DecisionDto>? = null,
)

@Serializable
data class RuntimeDto(val pausedUntil: String? = null, val homeworkUntil: String? = null, val grants: List<GrantDto> = emptyList())

@Serializable
data class GrantDto(val localDate: String, val extraMinutes: Int, val tempWindowStart: Int? = null, val tempWindowEnd: Int? = null)

/** [minutes]: whole minutes since the Unix epoch (UTC), sorted. */
@Serializable
data class UsageDto(val member: String, val device: String, val minutes: List<Long>)

@Serializable
data class DecisionDto(
    val id: String, val member: String, val device: String, val kind: String, val targetKey: String, val status: String,
    val decidedAt: String, val until: String? = null,
)

@Serializable
data class UploadDto(
    val deviceId: String,
    val usage: List<UsageDto> = emptyList(),
    val events: List<UploadEventDto> = emptyList(),
    val queuedRequests: List<RequestDto> = emptyList(),
    val accounts: List<AccountDto>? = null,
    /** What this device enforces (the closed list of `DeviceCapabilities.cs`); omitted when null, which the hub reads as "not reported". */
    val capabilities: List<String>? = null,
)

/** [eventId] is unique per device; the hub ignores ids it already stored. */
@Serializable
data class UploadEventDto(val eventId: String, val event: EventDto)

@Serializable
data class EventDto(
    val type: String, val at: String, val memberId: String? = null, val deviceId: String? = null, val reason: String? = null,
    val url: String? = null, val app: String? = null, val remainingMinutes: Int? = null, val detail: String? = null, val admin: String? = null,
)

/** An account seen on the device. [member] is null until a parent links it; [guest] is written only when true (as the C# record does). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class AccountDto(
    val accountId: String, val name: String, val member: String? = null, val isAdmin: Boolean,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val guest: Boolean = false,
)

@Serializable
data class UploadResult(val settingsVersion: Int)

@Serializable
data class RequestDto(
    val id: String, val memberId: String, val deviceId: String, val kind: String, val target: String, val targetKey: String,
    val minutes: Int? = null, val message: String? = null, val createdAt: String, val status: String, val decidedAt: String? = null,
    val title: String? = null, val handle: String? = null, val searchQuery: String? = null,
)

@Serializable
data class CreateRequestDto(val request: RequestDto)

/** [result]: created | merged | rate_limited | cooldown. */
@Serializable
data class CreateRequestResult(val result: String, val requestId: String? = null)

@Serializable
data class ChangeEvent(val version: Int)

@Serializable
data class UnregisterRequest(val reason: String) {
    companion object {
        const val UNINSTALL = "uninstall"
    }
}

/** HubApi.cs paths. */
internal object HubPaths {
    const val PAIR = "/v1/pair"
    const val SNAPSHOT = "/v1/snapshot"
    const val UPLOAD = "/v1/upload"
    const val REQUESTS = "/v1/requests"
    const val CHANGES = "/v1/changes"
    const val UNREGISTER = "/v1/unregister"
    const val DEFAULT_PORT = 47800
}
