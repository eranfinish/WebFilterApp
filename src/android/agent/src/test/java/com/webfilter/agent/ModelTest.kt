package com.webfilter.agent

import android.os.UserManager
import com.webfilter.agent.model.AccountId
import com.webfilter.agent.model.AccountModel
import com.webfilter.agent.model.InMemoryAccountReporter
import com.webfilter.agent.model.UserClassifier
import com.webfilter.agent.model.UserFacts
import com.webfilter.agent.model.UserKind
import com.webfilter.agent.policy.ChildName
import com.webfilter.agent.policy.DeviceRestrictions
import com.webfilter.agent.policy.PrivateDns
import com.webfilter.agent.policy.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelTest {
    private fun facts(
        id: Int, serial: Long, system: Boolean = false, aff: Boolean = false, name: String? = null,
        running: Boolean = true,
    ) = UserFacts(id, serial, system, aff, name, running)

    @Test fun accountIdUsesSerialNotUserId() {
        assertEquals("android-user:17", AccountId.forSerial(17).value)
        assertFailsWith<IllegalArgumentException> { AccountId.forSerial(-1) }
    }

    @Test fun classification() {
        assertEquals(UserKind.PARENT, UserClassifier.classify(facts(0, 0, system = true)))
        assertEquals(UserKind.OUR_CHILD, UserClassifier.classify(facts(10, 12, aff = true, name = "a")))
        assertEquals(UserKind.OUR_CHILD_PENDING, UserClassifier.classify(facts(10, 12, name = "a")))
        // Stopped: affiliation cannot be seen, the child is still ours.
        assertEquals(UserKind.OUR_CHILD, UserClassifier.classify(facts(10, 12, name = "a", running = false)))
        assertEquals(UserKind.UNMANAGED, UserClassifier.classify(facts(11, 13, running = false)))
        assertEquals(UserKind.UNMANAGED, UserClassifier.classify(facts(11, 13)))
        // Affiliated but unknown name (registry lost): still ours.
        assertEquals(UserKind.OUR_CHILD, UserClassifier.classify(facts(12, 14, aff = true)))
    }

    @Test fun entriesAreParentFirstThenBySerial() {
        val e = UserClassifier.entries(listOf(facts(11, 20), facts(10, 12), facts(0, 0, system = true)))
        assertEquals(listOf(0L, 12L, 20L), e.map { it.serial })
    }

    @Test fun reportsMarkOnlyParentAsAdminAndHaveNoMemberLink() {
        val entries = UserClassifier.entries(
            listOf(facts(0, 0, system = true), facts(10, 5, aff = true, name = "x"), facts(11, 6)),
        )
        val reports = AccountModel.reports(entries)
        assertEquals(listOf(true, false, false), reports.map { it.isAdmin })
        assertTrue(reports.all { it.memberLink == null })
        assertEquals("android-user:0", reports[0].accountId.value)
        val r = InMemoryAccountReporter()
        r.report(reports)
        assertEquals(3, r.last.size)
    }

    @Test fun privateDnsPairs() {
        assertEquals(
            listOf("private_dns_mode" to "hostname", "private_dns_specifier" to "family.cloudflare-dns.com"),
            PrivateDns.settings(),
        )
    }

    @Test fun debuggingRestrictionIsOptionalAndOffByDefaultInDebug() {
        for (role in Role.entries) {
            val off = DeviceRestrictions.plan(role, 31, enforceDebugging = false).apply
            val on = DeviceRestrictions.plan(role, 31, enforceDebugging = true).apply
            assertFalse(UserManager.DISALLOW_DEBUGGING_FEATURES in off)
            assertTrue(UserManager.DISALLOW_DEBUGGING_FEATURES in on)
        }
        // The gradle build type sets the flag: off in debug (adb stays usable), on in release.
        assertEquals(!BuildConfig.DEBUG, BuildConfig.ENFORCE_DEBUGGING_RESTRICTION)
    }

    @Test fun childPlanHasEveryRestrictionFromThePlan() {
        val keys = DeviceRestrictions.plan(Role.CHILD_PROFILE_OWNER, 31, false).apply.toSet()
        listOf(
            UserManager.DISALLOW_FACTORY_RESET, UserManager.DISALLOW_ADD_USER, UserManager.DISALLOW_REMOVE_USER,
            UserManager.DISALLOW_UNINSTALL_APPS, UserManager.DISALLOW_APPS_CONTROL,
            UserManager.DISALLOW_CONFIG_PRIVATE_DNS, UserManager.DISALLOW_CONFIG_DATE_TIME,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY,
            UserManager.DISALLOW_CONFIG_VPN,
        ).forEach { assertTrue(it in keys, it) }
    }

    @Test fun api28GatesApi29RestrictionsAndRecordsThemAsMissing() {
        val p = DeviceRestrictions.plan(Role.CHILD_PROFILE_OWNER, 28, false)
        assertFalse(UserManager.DISALLOW_CONFIG_PRIVATE_DNS in p.apply)
        assertFalse(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY in p.apply)
        assertEquals(2, p.missing.size)
        assertTrue(p.missing.all { it.requiredSdk == 29 && it.actualSdk == 28 })
        val ok = DeviceRestrictions.plan(Role.CHILD_PROFILE_OWNER, 29, false)
        assertTrue(ok.missing.isEmpty())
        val dev28 = DeviceRestrictions.plan(Role.DEVICE_OWNER, 28, false)
        assertEquals(2, dev28.missing.size)
    }

    @Test fun deviceOwnerPlanCoversDeviceLevelItems() {
        val keys = DeviceRestrictions.plan(Role.DEVICE_OWNER, 31, false).apply
        assertTrue(UserManager.DISALLOW_FACTORY_RESET in keys)
        assertTrue(UserManager.DISALLOW_SAFE_BOOT in keys)
        assertTrue(UserManager.DISALLOW_ADD_USER in keys)
        assertTrue(UserManager.DISALLOW_CONFIG_PRIVATE_DNS in keys)
    }

    @Test fun childNameValidation() {
        assertEquals(ChildName.Result.Valid("דנה כהן"), ChildName.validate("  דנה   כהן "))
        assertIs<ChildName.Result.Empty>(ChildName.validate("   "))
        assertIs<ChildName.Result.TooLong>(ChildName.validate("א".repeat(41)))
        assertIs<ChildName.Result.BadCharacters>(ChildName.validate("a\u0007b"))
        assertNull((ChildName.validate("ok") as? ChildName.Result.Empty))
    }
}
