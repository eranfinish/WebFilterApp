package com.webfilter.core.model

import com.webfilter.core.decisions.ReasonCode
import java.time.Instant

/** A block the product adds to a member's URL policy by itself, with its own reason code; it wins over every rule. */
data class BuiltinBlock(val rule: Rule, val reason: ReasonCode)

/** The built-in blocks of PROTECTION-SPEC section 4 (image search) and 11 (Google's AI Mode), as ordinary rule patterns. */
object BuiltinRules {
    const val IMAGE_SEARCH_ID_PREFIX = "builtin-image-search-"
    const val AI_MODE_ID_PREFIX = "builtin-ai-mode-"

    /** The starter-list category of AI chatbots. */
    const val AI_CHAT_CATEGORY = "ai-chat"

    // After the host: an optional trailing dot and an optional port.
    private const val HOST_END = "\\.?(?::[0-9]*)?"

    // A country-code or generic top-level domain, with an optional second level: google.com, google.de, google.co.il.
    private const val ANY_TLD = "[a-z]{2,3}(?:\\.[a-z]{2})?"

    // One query parameter, in any position, never inside another parameter's value or in the fragment.
    private fun param(parameter: String) = "\\?(?:[^#]*&)?" + parameter + "(?:[&#].*)?"

    private fun builtin(id: String, type: PatternType, pattern: String, reason: ReasonCode) =
        BuiltinBlock(Rule(id, null, pattern, type, RuleAction.Block), reason)

    val imageSearch: List<BuiltinBlock> = listOf(
        builtin(IMAGE_SEARCH_ID_PREFIX + "google", PatternType.Regex,
            "^https?://(?:www\\.)?google\\.$ANY_TLD$HOST_END/(?:search${param("(?:udm=2|tbm=isch)")}|imghp(?:[/?#].*)?)$", ReasonCode.BlockedImageSearch),
        builtin(IMAGE_SEARCH_ID_PREFIX + "google-images", PatternType.Regex, "^https?://images\\.google\\.$ANY_TLD$HOST_END/", ReasonCode.BlockedImageSearch),
        builtin(IMAGE_SEARCH_ID_PREFIX + "google-lens", PatternType.Domain, "lens.google.com", ReasonCode.BlockedImageSearch),
        builtin(IMAGE_SEARCH_ID_PREFIX + "bing", PatternType.Prefix, "bing.com/images", ReasonCode.BlockedImageSearch),
        builtin(IMAGE_SEARCH_ID_PREFIX + "duckduckgo", PatternType.Regex,
            "^https?://(?:[a-z0-9-]+\\.)*duckduckgo\\.com$HOST_END/[^?#]*${param("iax?=images")}$", ReasonCode.BlockedImageSearch),
        builtin(IMAGE_SEARCH_ID_PREFIX + "yandex", PatternType.Regex, "^https?://(?:www\\.)?yandex\\.$ANY_TLD$HOST_END/images(?:[/?#].*)?$", ReasonCode.BlockedImageSearch),
    )

    val aiMode: List<BuiltinBlock> = listOf(
        builtin(AI_MODE_ID_PREFIX + "google", PatternType.Regex, "^https?://(?:www\\.)?google\\.$ANY_TLD$HOST_END/search${param("udm=50")}$", ReasonCode.BlockedRule),
    )

    /** The built-in blocks of one member; none for an unrestricted member. */
    fun forMember(config: FamilyConfig, member: FamilyMember): List<BuiltinBlock> {
        if (!member.isRestricted) return emptyList()
        val images = member.blockImageSearch
        val ai = blocksCategory(config, member, AI_CHAT_CATEGORY)
        return if (images && ai) imageSearch + aiMode else if (images) imageSearch else if (ai) aiMode else emptyList()
    }

    /** Whether a restricted member's categories block [category]: blocked for the member, or allowlist mode without a parent's allow. */
    fun blocksCategory(config: FamilyConfig, member: FamilyMember, category: String): Boolean {
        if (!member.isRestricted) return false
        val choices = config.memberCategories.filter { it.memberId == member.id && it.category.equals(category, ignoreCase = true) }.map { it.action }
        return choices.contains(RuleAction.Block) || (choices.isEmpty() && member.filterMode == FilterMode.Allowlist)
    }

    fun isBuiltinBlock(ruleId: String?): Boolean =
        ruleId != null && (ruleId.startsWith(IMAGE_SEARCH_ID_PREFIX) || ruleId.startsWith(AI_MODE_ID_PREFIX))
}

/** A category domain as it applies to one member. */
data class CategoryDomain(val domain: String, val action: RuleAction, val category: String)

/**
 * Everything the URL rule evaluator needs for one member at one instant. Treat as an immutable snapshot: the evaluator
 * compiles it once ([compiled]); build a new one when rules change.
 */
class EffectiveUrlPolicy(
    val memberId: String,
    val mode: FilterMode,
    val youTube: YouTubeMode,
    val memberRules: List<Rule>,
    val globalRules: List<Rule>,
    val categoryDomains: List<CategoryDomain>,
    val builtinBlocks: List<BuiltinBlock> = emptyList(),
    /** The parents' baseline policy (no IP-literal block; category blocks report blocked_baseline_adult). */
    val baseline: Boolean = false,
) {
    /** Set by the rule evaluator; opaque here. */
    @Volatile
    var compiled: Any? = null

    companion object {
        fun forMember(config: FamilyConfig, memberId: String, now: Instant): EffectiveUrlPolicy {
            val member = config.member(memberId)
            val memberRules = config.rules.filter { it.memberId == memberId && it.isActiveAt(now) }
            val globalRules = config.rules.filter { it.memberId == null && it.isActiveAt(now) }
            val categoryDomains = config.memberCategories
                .filter { it.memberId == memberId && config.categories.containsKey(it.category) }
                .flatMap { mc -> config.categories.getValue(mc.category).map { CategoryDomain(it, mc.action, mc.category) } }
            return EffectiveUrlPolicy(memberId, member.filterMode, member.youTubeMode, memberRules, globalRules, categoryDomains,
                BuiltinRules.forMember(config, member))
        }

        /** The parents' baseline: the family's adult category blocked, and every active allow rule of the parents above it. */
        fun forBaseline(config: FamilyConfig, memberId: String?, now: Instant): EffectiveUrlPolicy {
            val allows = config.rules.filter { (it.memberId == null || it.memberId == memberId) && it.action == RuleAction.Allow && it.isActiveAt(now) }
            val adult = config.categories[BaselineProtection.ADULT_CATEGORY]?.map { CategoryDomain(it, RuleAction.Block, BaselineProtection.ADULT_CATEGORY) } ?: emptyList()
            return EffectiveUrlPolicy(memberId ?: "", FilterMode.Blocklist, YouTubeMode.Unrestricted, allows, emptyList(), adult, baseline = true)
        }

        /** The earliest expiry of an active member or global rule after [now], or null if none expires. */
        fun nextExpiry(config: FamilyConfig, memberId: String?, now: Instant): Instant? =
            config.rules.filter { (it.memberId == null || it.memberId == memberId) && it.expiresAt != null && it.expiresAt > now }.minOfOrNull { it.expiresAt!! }
    }
}
