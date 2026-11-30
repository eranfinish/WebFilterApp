package com.webfilter.core.model

import java.time.Instant
import java.time.ZoneId

enum class Role { Child, Teen, Adult }

enum class FilterMode { Unrestricted, Blocklist, Allowlist }

enum class YouTubeMode { Off, Restricted, Allowlist, Unrestricted }

enum class RuleAction { Allow, Block }

enum class PatternType { Domain, Wildcard, Prefix, Regex }

enum class AppMatchType { Path, Package, Publisher }

/** A family member. The protection flags apply to restricted members only. */
data class FamilyMember(
    val id: String,
    val displayName: String,
    val role: Role,
    val age: Int?,
    val filterMode: FilterMode,
    val youTubeMode: YouTubeMode,
    val blockImageSearch: Boolean = false,
    val jumpGuard: Boolean = false,
    val blockYouTubeShorts: Boolean = false,
    val logSearches: Boolean = false,
    val blockAds: Boolean = false,
    val youTubeChannelSearch: Boolean = false,
) {
    val isRestricted: Boolean get() = filterMode != FilterMode.Unrestricted
}

data class WindowsFeatures(val notificationsAndSync: Boolean = true, val oneDrive: Boolean = true, val webSearchInStart: Boolean = false) {
    companion object { val Default = WindowsFeatures() }
}

/** The family's baseline protection for the parents' own browsing (PROTECTION-SPEC section 13). */
data class BaselineProtection(
    val blockAdult: Boolean = true,
    val jumpGuard: Boolean = true,
    val blockAds: Boolean = true,
    val safeSearch: Boolean = true,
) {
    companion object {
        val Default = BaselineProtection()
        const val ADULT_CATEGORY = "adult"

        /** An administrator account linked to nobody, or an account linked to an unrestricted member. */
        fun appliesTo(config: FamilyConfig, account: DeviceAccount): Boolean {
            if (account.memberId == null) return account.isAdmin
            return config.members.firstOrNull { it.id == account.memberId }?.let { !it.isRestricted } == true
        }
    }
}

/** A device account (a Windows account or an Android user). [memberId] is null until a parent links it. */
data class DeviceAccount(val accountId: String, val name: String, val memberId: String?, val isAdmin: Boolean, val guest: Boolean = false)

data class Device(val id: String, val os: String, val role: String, val accounts: List<DeviceAccount>)

/** A URL rule. [memberId] null = global. [expiresAt] is exclusive. */
data class Rule(
    val id: String,
    val memberId: String?,
    val pattern: String,
    val type: PatternType,
    val action: RuleAction,
    val alwaysAllowed: Boolean = false,
    val expiresAt: Instant? = null,
) {
    fun isActiveAt(now: Instant): Boolean = expiresAt == null || now < expiresAt
}

data class MemberCategory(val memberId: String, val category: String, val action: RuleAction)

/** A window [startMinute, endMinute) in local minutes of day on the given days (0 = Sunday). */
data class Schedule(val memberId: String, val days: Set<Int>, val startMinute: Int, val endMinute: Int)

data class DailyLimit(val memberId: String, val days: Set<Int>, val minutes: Int)

data class YouTubeChannel(val channelId: String, val handle: String?, val title: String?, val memberId: String?, val action: RuleAction)

data class AppRule(
    val id: String,
    val memberId: String?,
    val match: AppMatchType,
    val value: String,
    val action: RuleAction,
    val alwaysAllowed: Boolean = false,
    val expiresAt: Instant? = null,
) {
    fun isActiveAt(now: Instant): Boolean = expiresAt == null || now < expiresAt
}

/** The family's settings. Mutable lists: a snapshot gets its own copy ([copy]). */
class FamilyConfig(
    val timeZone: ZoneId,
    val members: MutableList<FamilyMember> = mutableListOf(),
    val devices: MutableList<Device> = mutableListOf(),
    /** Category name (case-insensitive) to domains. */
    val categories: MutableMap<String, List<String>> = java.util.TreeMap(String.CASE_INSENSITIVE_ORDER),
    val memberCategories: MutableList<MemberCategory> = mutableListOf(),
    val rules: MutableList<Rule> = mutableListOf(),
    val schedules: MutableList<Schedule> = mutableListOf(),
    val dailyLimits: MutableList<DailyLimit> = mutableListOf(),
    val youTubeChannels: MutableList<YouTubeChannel> = mutableListOf(),
    val supportedBrowsers: MutableList<String> = mutableListOf(),
    val appRules: MutableList<AppRule> = mutableListOf(),
    val windowsFeatures: WindowsFeatures = WindowsFeatures.Default,
    val baseline: BaselineProtection = BaselineProtection.Default,
) {
    /** Caches derived from the lists (compiled category sets); a copy starts empty. Not part of the settings. */
    val derived: java.util.concurrent.ConcurrentHashMap<String, Any> = java.util.concurrent.ConcurrentHashMap()

    fun member(id: String): FamilyMember = members.firstOrNull { it.id == id } ?: throw NoSuchElementException("Unknown member '$id'")

    fun device(id: String): Device = devices.firstOrNull { it.id == id } ?: throw NoSuchElementException("Unknown device '$id'")

    fun copy(): FamilyConfig = FamilyConfig(
        timeZone, members.toMutableList(), devices.toMutableList(),
        java.util.TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER).also { it.putAll(categories) },
        memberCategories.toMutableList(), rules.toMutableList(), schedules.toMutableList(), dailyLimits.toMutableList(),
        youTubeChannels.toMutableList(), supportedBrowsers.toMutableList(), appRules.toMutableList(), windowsFeatures, baseline,
    )

    companion object { const val EDUCATIONAL_CATEGORY = "educational" }
}
