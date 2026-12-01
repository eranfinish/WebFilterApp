package com.webfilter.agent.policy

import android.os.UserManager

/** A feature we wanted to use but the running Android version does not provide. Recorded, never assumed (minSdk 28). */
data class MissingCapability(val name: String, val requiredSdk: Int, val actualSdk: Int) {
    override fun toString() = "$name needs API $requiredSdk (device has $actualSdk)"
}

/** Outcome of one policy pass. [failed] holds platform refusals (name to exception text), [missing] version gaps. */
data class PolicyReport(
    val applied: List<String>,
    val failed: Map<String, String>,
    val missing: List<MissingCapability>,
) {
    fun toLines(): List<String> =
        applied.map { "applied: $it" } + failed.map { "failed: ${it.key}: ${it.value}" } + missing.map { "missing: $it" }
}

/**
 * Device-wide strict Private DNS. The dedicated `setGlobalPrivateDnsModeSpecifiedHost` API is blocked when the device
 * has an unaffiliated user (spikes A0.22 and A0.24), so the two global settings are written directly. That worked on
 * API 31 and 37. On API 28 the allowlist of `setGlobalSetting` is unverified, so a refusal is recorded, not assumed.
 */
object PrivateDns {
    const val HOST = "family.cloudflare-dns.com"
    const val MODE_KEY = "private_dns_mode"
    const val SPECIFIER_KEY = "private_dns_specifier"
    const val MODE_HOSTNAME = "hostname"

    /**
     * The plain-DNS (port 53) addresses of the same family resolver as [HOST] (Cloudflare Families, malware and adult blocking):
     * the one place they are written. The tunnel sends EVERY UDP datagram to port 53 here, whatever address the app asked,
     * so an app cannot reach an unfiltered resolver (or the network's own) over plain DNS. IPv4 first: they are tried in this
     * order, and the tunnel's own IPv4 path is the one that exists on every network.
     */
    val FAMILY_RESOLVERS: List<String> = listOf("1.1.1.3", "1.0.0.3", "2606:4700:4700::1113", "2606:4700:4700::1003")

    fun settings(): List<Pair<String, String>> = listOf(MODE_KEY to MODE_HOSTNAME, SPECIFIER_KEY to HOST)
}

enum class Role { DEVICE_OWNER, CHILD_PROFILE_OWNER }

/** One restriction and the first API level that knows it. Below that level the constant is a silent no-op. */
data class RestrictionSpec(val key: String, val minSdk: Int = 28)

data class RestrictionPlan(val apply: List<String>, val missing: List<MissingCapability>)

/**
 * Which user restrictions each role sets (ANDROID-PLAN section 3, "bypass protection").
 *
 * Device owner (user 0): the device-wide ones. Those the platform treats as global then reach every user, including a
 * Family Link user we do not manage. A profile owner of a secondary user may not set primary-user-only restrictions
 * (factory reset, add user) nor device-owner-only ones (Private DNS), so for the child the effective restriction can
 * come from the device owner. The child list repeats them anyway, tolerates the refusal, and the device tests assert
 * the effective result (UserManager.hasUserRestriction inside the child).
 *
 * DISALLOW_DEBUGGING_FEATURES is a build option: OFF in debug builds (it would lock out adb), ON in release.
 */
object DeviceRestrictions {
    private val deviceOwnerSet = listOf(
        RestrictionSpec(UserManager.DISALLOW_FACTORY_RESET),
        RestrictionSpec(UserManager.DISALLOW_SAFE_BOOT),
        RestrictionSpec(UserManager.DISALLOW_ADD_USER),
        RestrictionSpec(UserManager.DISALLOW_REMOVE_USER),
        RestrictionSpec(UserManager.DISALLOW_CONFIG_DATE_TIME),
        RestrictionSpec(UserManager.DISALLOW_CONFIG_PRIVATE_DNS, minSdk = 29),
        RestrictionSpec(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY, minSdk = 29),
    )

    private val childSet = listOf(
        RestrictionSpec(UserManager.DISALLOW_FACTORY_RESET),
        RestrictionSpec(UserManager.DISALLOW_ADD_USER),
        RestrictionSpec(UserManager.DISALLOW_REMOVE_USER),
        RestrictionSpec(UserManager.DISALLOW_UNINSTALL_APPS),
        RestrictionSpec(UserManager.DISALLOW_APPS_CONTROL),
        RestrictionSpec(UserManager.DISALLOW_CONFIG_PRIVATE_DNS, minSdk = 29),
        RestrictionSpec(UserManager.DISALLOW_CONFIG_DATE_TIME),
        RestrictionSpec(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES),
        RestrictionSpec(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY, minSdk = 29),
        RestrictionSpec(UserManager.DISALLOW_CONFIG_VPN),
    )

    private val debuggingSpec = RestrictionSpec(UserManager.DISALLOW_DEBUGGING_FEATURES)

    fun specs(role: Role, enforceDebugging: Boolean): List<RestrictionSpec> {
        val base = if (role == Role.DEVICE_OWNER) deviceOwnerSet else childSet
        return if (enforceDebugging) base + debuggingSpec else base
    }

    fun plan(role: Role, sdkInt: Int, enforceDebugging: Boolean): RestrictionPlan {
        val (ok, gated) = specs(role, enforceDebugging).partition { sdkInt >= it.minSdk }
        return RestrictionPlan(
            apply = ok.map { it.key },
            missing = gated.map { MissingCapability("user restriction ${it.key}", it.minSdk, sdkInt) },
        )
    }
}

/** Validation of the name a parent types for a new child user. */
object ChildName {
    const val MAX_LENGTH = 40

    sealed interface Result {
        data class Valid(val name: String) : Result
        data object Empty : Result
        data object TooLong : Result
        data object BadCharacters : Result
    }

    fun validate(raw: String): Result {
        val name = raw.trim().replace(Regex("\\s+"), " ")
        return when {
            name.isEmpty() -> Result.Empty
            name.length > MAX_LENGTH -> Result.TooLong
            name.any { it.isISOControl() } -> Result.BadCharacters
            else -> Result.Valid(name)
        }
    }
}
