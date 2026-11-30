package com.webfilter.core.decisions

enum class Decision { Allow, Block, Redirect, NotApplicable }

/** The closed list of reason codes shared by code, schema, plan and scenarios (CLAUDE.md rule 8). */
enum class ReasonCode(val wire: String) {
    None(""),
    AllowedUnrestricted("allowed_unrestricted"),
    AllowedPaused("allowed_paused"),
    AllowedAlways("allowed_always"),
    AllowedRule("allowed_rule"),
    AllowedCategory("allowed_category"),
    AllowedDefault("allowed_default"),
    AllowedHomework("allowed_homework"),
    AllowedYouTubeChannel("allowed_youtube_channel"),
    AllowedBrowser("allowed_browser"),
    BlockedRule("blocked_rule"),
    BlockedCategory("blocked_category"),
    BlockedNotInAllowlist("blocked_not_in_allowlist"),
    BlockedTimeWindow("blocked_time_window"),
    BlockedDailyLimit("blocked_daily_limit"),
    BlockedHomework("blocked_homework"),
    BlockedIpLiteral("blocked_ip_literal"),
    BlockedYouTubeChannel("blocked_youtube_channel"),
    BlockedYouTubeUnknown("blocked_youtube_unknown"),
    BlockedYouTubeOff("blocked_youtube_off"),
    BlockedServiceUnavailable("blocked_service_unavailable"),
    BlockedAppNetwork("blocked_app_network"),
    RedirectYouTubeHome("redirect_youtube_home"),
    BlockedImageSearch("blocked_image_search"),
    BlockedJump("blocked_jump"),
    BlockedYouTubeShorts("blocked_youtube_shorts"),
    BlockedBaselineAdult("blocked_baseline_adult"),
    RedirectYouTubeChannelSearch("redirect_youtube_channel_search"),
    ;

    companion object {
        private val byWire = entries.associateBy { it.wire }

        fun parse(wire: String): ReasonCode = byWire[wire] ?: throw IllegalArgumentException("Unknown reason code '$wire'")

        /** A reason this version does not know (a newer agent) reads as [None]. */
        fun parseOrNone(wire: String?): ReasonCode = if (wire == null) None else byWire[wire] ?: None
    }
}

data class DecisionResult(val decision: Decision, val reason: ReasonCode, val ruleId: String? = null) {
    val isAllowed: Boolean get() = decision == Decision.Allow

    override fun toString(): String = if (ruleId == null) "$decision/${reason.wire}" else "$decision/${reason.wire}/$ruleId"

    companion object {
        fun allow(reason: ReasonCode, ruleId: String? = null) = DecisionResult(Decision.Allow, reason, ruleId)
        fun block(reason: ReasonCode, ruleId: String? = null) = DecisionResult(Decision.Block, reason, ruleId)
        fun redirect(reason: ReasonCode) = DecisionResult(Decision.Redirect, reason)
        val NotApplicable = DecisionResult(Decision.NotApplicable, ReasonCode.None)
    }
}
