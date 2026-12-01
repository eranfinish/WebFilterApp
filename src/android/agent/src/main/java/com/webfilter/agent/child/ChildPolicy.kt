package com.webfilter.agent.child

import com.webfilter.core.dto.AccountDto
import com.webfilter.core.dto.BaselineDto
import com.webfilter.core.dto.DeviceDto
import com.webfilter.core.dto.FamilyBundle
import com.webfilter.core.dto.HubJson
import com.webfilter.core.dto.SnapshotDto
import com.webfilter.core.model.BaselineProtection
import com.webfilter.core.model.FamilyConfig
import kotlinx.serialization.Serializable

/**
 * What user 0 hands to one child's user: the part of the hub's snapshot that concerns that child's account on this device.
 * [snapshot] is a complete, valid snapshot document (so :core reads it with its normal mappers) that holds only this member's
 * data, the global rules, and the one device account. [memberId] is null while a parent has not linked the account: the child
 * then enforces the unlinked-account policy (fail closed, rule 4).
 */
@Serializable
data class ChildPolicy(
    val accountId: String,
    val deviceId: String,
    val memberId: String?,
    val snapshot: SnapshotDto,
) {
    val version: Int get() = snapshot.version

    fun toJson(): String = HubJson.encodeToString(serializer(), this)

    /**
     * The policy without its version numbers: two policies with the same key mean the same to the child, so a hub change that
     * is none of its business (a request created, another member edited) is not pushed (each push is a cross-user bind).
     */
    fun contentKey(): String = copy(snapshot = snapshot.copy(version = 0, settings = snapshot.settings.copy(version = 0))).toJson()

    companion object {
        fun fromJson(text: String): ChildPolicy = HubJson.decodeFromString(serializer(), text)
    }
}

/**
 * Snapshot to per-child policy. Pure: no Android, no network. The child gets nothing about its siblings: their members, rules,
 * schedules and usage stay in user 0.
 */
object ChildPolicyBuilder {
    /**
     * The policy of [accountId] on [deviceId] from the hub's [full] snapshot. The account may be missing from the bundle (the
     * parent has not seen it yet, or this is the first sync): the result is then the unlinked policy, never an exception.
     */
    fun build(full: SnapshotDto, deviceId: String, accountId: String): ChildPolicy {
        val bundle = full.settings
        val device = bundle.devices.firstOrNull { it.id == deviceId }
        val account = device?.accounts?.firstOrNull { it.accountId == accountId }
        val memberId = account?.member?.takeIf { id -> bundle.members.any { it.id == id } }
        val ownAccount = account?.copy(member = memberId) ?: AccountDto(accountId, accountId, null, false)

        val memberCategories = bundle.memberCategories.filter { it.member == memberId }
        val neededCategories = (memberCategories.map { it.category } + BaselineProtection.ADULT_CATEGORY + FamilyConfig.EDUCATIONAL_CATEGORY).map { it.lowercase() }.toSet()
        val slice = FamilyBundle(
            version = bundle.version,
            timeZone = bundle.timeZone,
            members = bundle.members.filter { it.id == memberId },
            devices = listOf(DeviceDto(deviceId, device?.os ?: "android", device?.role ?: "", listOf(ownAccount))),
            categories = bundle.categories.filterKeys { it.lowercase() in neededCategories },
            memberCategories = memberCategories,
            rules = bundle.rules.filter { it.member == null || it.member == memberId },
            schedules = bundle.schedules.filter { it.member == memberId },
            dailyLimits = bundle.dailyLimits.filter { it.member == memberId },
            youTubeChannels = bundle.youTubeChannels.filter { it.member == null || it.member == memberId },
            supportedBrowsers = bundle.supportedBrowsers,
            appRules = bundle.appRules.filter { it.member == null || it.member == memberId },
            windowsFeatures = bundle.windowsFeatures,
            baseline = bundle.baseline ?: BaselineDto(),
        )
        val snapshot = SnapshotDto(
            version = full.version,
            settings = slice,
            runtime = if (memberId == null) emptyMap() else full.runtime.filterKeys { it == memberId },
            usage = if (memberId == null) emptyList() else full.usage.filter { it.member == memberId },
            decisions = null,
        )
        return ChildPolicy(accountId, deviceId, memberId, snapshot)
    }
}
