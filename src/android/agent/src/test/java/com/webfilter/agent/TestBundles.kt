package com.webfilter.agent

import com.webfilter.core.dto.AccountDto
import com.webfilter.core.dto.DeviceDto
import com.webfilter.core.dto.FamilyBundle
import com.webfilter.core.dto.GrantDto
import com.webfilter.core.dto.MemberCategoryDto
import com.webfilter.core.dto.MemberDto
import com.webfilter.core.dto.RuleDto
import com.webfilter.core.dto.RuntimeDto
import com.webfilter.core.dto.SnapshotDto
import com.webfilter.core.dto.UsageDto
import com.webfilter.core.testing.Icu4jIdnMapper
import com.webfilter.core.urls.UrlNormalizer

/** Bundles and snapshots the JVM tests share. Device `tablet` has three Android users: noa (10), yoav (11), and an unlinked 12. */
object TestBundles {
    const val DEVICE = "tablet"
    const val NOA = "android-user:10"
    const val YOAV = "android-user:11"
    const val STRANGER = "android-user:12"

    val idn = Icu4jIdnMapper()
    fun urls() = UrlNormalizer(idn)

    fun member(id: String, mode: String, role: String = "child") =
        MemberDto(id, id, role, null, mode, "off")

    fun rule(id: String, member: String?, pattern: String, action: String, type: String = "domain", always: Boolean = false, expiresAt: String? = null) =
        RuleDto(id, member, pattern, type, action, always, expiresAt)

    fun bundle(
        version: Int = 5,
        members: List<MemberDto> = listOf(member("noa", "blocklist"), member("yoav", "allowlist", "teen")),
        accounts: List<AccountDto> = listOf(
            AccountDto("android-user:0", "parents", null, true),
            AccountDto(NOA, "noa", "noa", false),
            AccountDto(YOAV, "yoav", "yoav", false),
            AccountDto(STRANGER, "x", null, false),
        ),
        rules: List<RuleDto> = emptyList(),
        categories: Map<String, List<String>> = emptyMap(),
        memberCategories: List<MemberCategoryDto> = emptyList(),
    ) = FamilyBundle(
        version = version, timeZone = "Asia/Jerusalem", members = members,
        devices = listOf(
            DeviceDto("pc-kids", "windows", "agent", listOf(AccountDto("S-1-5-21-1", "winkid", "noa", false))),
            DeviceDto(DEVICE, "android", "agent", accounts),
        ),
        categories = categories, memberCategories = memberCategories, rules = rules,
    )

    fun snapshot(
        bundle: FamilyBundle = bundle(),
        runtime: Map<String, RuntimeDto> = emptyMap(),
        usage: List<UsageDto> = emptyList(),
    ) = SnapshotDto(bundle.version, bundle, runtime, usage, null)

    fun grant() = GrantDto("2026-11-30", 10)
}
