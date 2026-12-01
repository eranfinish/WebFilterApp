package com.webfilter.agent

import android.content.Context
import android.os.Build
import android.os.Process
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.test.platform.app.InstrumentationRegistry
import com.webfilter.agent.admin.AFFILIATION_ID
import com.webfilter.agent.admin.AgentPrefs
import com.webfilter.agent.admin.ChildUserManager
import com.webfilter.agent.admin.CreateResult
import com.webfilter.agent.admin.PolicyApplier
import com.webfilter.agent.admin.UserDirectory
import com.webfilter.agent.admin.adminComponent
import com.webfilter.agent.admin.dpm
import com.webfilter.agent.model.UserKind
import com.webfilter.agent.policy.DeviceRestrictions
import com.webfilter.agent.policy.PrivateDns
import com.webfilter.agent.policy.Role
import com.webfilter.agent.ui.AgentApp
import com.webfilter.agent.ui.ParentUiState
import com.webfilter.agent.ui.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Child name; `-e childName X` on `am instrument` overrides it, so a fresh child can be created on a reused AVD. */
val CHILD_NAME: String get() = InstrumentationRegistry.getArguments().getString("childName") ?: "wf-a3-test-child"

private fun ctx(): Context = InstrumentationRegistry.getInstrumentation().targetContext

fun shell(cmd: String): String {
    val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
    return android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().readText()
}

/** Runs in user 0, where the device owner lives. */
class ParentUserTest {
    private val c = ctx()
    private val d = dpm(c)

    @Test fun appIsDeviceOwnerAndPolicyApplies() {
        assertTrue(d.isDeviceOwnerApp(c.packageName))
        val r = PolicyApplier.applyForCurrentUser(c)!!
        Log.i("WFTest", r.toLines().joinToString("\n"))
        assertTrue("failed: ${r.failed}", r.failed.isEmpty())
        assertTrue(r.missing.isEmpty())
    }

    @Test fun privateDnsIsStrictAndRestrictionsAreEffectiveInUser0() {
        val um = c.getSystemService(UserManager::class.java)
        PolicyApplier.applyForCurrentUser(c)
        assertEquals("hostname", Settings.Global.getString(c.contentResolver, PrivateDns.MODE_KEY))
        assertEquals(PrivateDns.HOST, Settings.Global.getString(c.contentResolver, PrivateDns.SPECIFIER_KEY))
        DeviceRestrictions.plan(Role.DEVICE_OWNER, Build.VERSION.SDK_INT, BuildConfig.ENFORCE_DEBUGGING_RESTRICTION)
            .apply.forEach { assertTrue(it, um.hasUserRestriction(it)) }
        assertFalse(BuildConfig.ENFORCE_DEBUGGING_RESTRICTION)
        assertFalse(um.hasUserRestriction(UserManager.DISALLOW_DEBUGGING_FEATURES))
    }

    @Test fun createChildIsAffiliatedAndRestricted() {
        val mgr = ChildUserManager(c)
        val dir = UserDirectory(c)
        var entry = dir.list().firstOrNull { it.displayName == CHILD_NAME }
        if (entry == null) {
            val r = mgr.create(CHILD_NAME)
            assertTrue(r.toString(), r is CreateResult.Created)
        }
        mgr.start(entry?.userId ?: dir.list().first { it.displayName == CHILD_NAME }.userId)
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline) {
            entry = dir.list().firstOrNull { it.displayName == CHILD_NAME }
            if (entry?.kind == UserKind.OUR_CHILD) break
            Thread.sleep(1000)
        }
        Log.i("WFTest", "users: ${dir.list()}")
        assertNotNull(entry)
        assertEquals(UserKind.OUR_CHILD, entry!!.kind)
        assertTrue(entry.accountId.value.startsWith("android-user:"))
        val user0 = dir.list().first()
        assertEquals(UserKind.PARENT, user0.kind)
        assertEquals("android-user:0", user0.accountId.value)
    }

    @Test fun affiliationIdIsSetOnDeviceOwner() {
        PolicyApplier.applyForCurrentUser(c)
        assertTrue(d.getAffiliationIds(adminComponent(c)).contains(AFFILIATION_ID))
    }
}

class ParentScreenUiTest {
    @get:Rule val rule = createComposeRule()

    @Composable
    private fun RtlProbe(onDir: (LayoutDirection) -> Unit) {
        val dir = LocalLayoutDirection.current
        SideEffect { onDir(dir) }
    }

    @Test fun hebrewRtlParentScreen() {
        var seen: LayoutDirection? = null
        rule.setContent {
            AgentApp(ParentUiState(Screen.PARENT), {}, {}, {}, {})
            // Read the direction the UI is composed with by composing a probe under the same provider.
            com.webfilter.agent.ui.HebrewRtl { RtlProbe { seen = it } }
        }
        rule.onNodeWithText("ניהול המכשיר").assertIsDisplayed()
        rule.onNodeWithText("יצירת משתמש").assertIsDisplayed()
        assertEquals(LayoutDirection.Rtl, seen)
    }
}

class ParentScreenActionsTest {
    @get:Rule val rule = createComposeRule()

    @Test fun buttonsCallBackWithTheRightArguments() {
        val entries = com.webfilter.agent.model.UserClassifier.entries(
            listOf(
                com.webfilter.agent.model.UserFacts(0, 0, true, false, null, true),
                com.webfilter.agent.model.UserFacts(10, 7, false, true, "דנה", true),
            ),
        )
        val created = mutableListOf<String>(); val started = mutableListOf<Int>(); val switched = mutableListOf<Int>()
        rule.setContent {
            AgentApp(ParentUiState(Screen.PARENT, entries), { created += it }, { started += it }, { switched += it }, {})
        }
        rule.onNodeWithText("שם הילד").performTextInput("נועם")
        rule.onNodeWithText("יצירת משתמש", useUnmergedTree = true).performClick()
        // the hub card added in A4 pushes the user rows below the fold of the lazy list
        rule.onNode(androidx.compose.ui.test.hasScrollAction()).performScrollToNode(androidx.compose.ui.test.hasText("הפעלה"))
        rule.onNodeWithText("הפעלה").performClick()
        rule.onNode(androidx.compose.ui.test.hasScrollAction()).performScrollToNode(androidx.compose.ui.test.hasText("מעבר למשתמש"))
        rule.onNodeWithText("מעבר למשתמש").performClick()
        rule.onNodeWithText("דנה").assertIsDisplayed()
        assertEquals(listOf("נועם"), created)
        assertEquals(listOf(10), started)
        assertEquals(listOf(10), switched)
    }
}

/** Runs INSIDE the child user (`am instrument --user N`). Skipped in user 0. */
class ChildUserTest {
    private val c = ctx()
    private val d = dpm(c)
    private val um = c.getSystemService(UserManager::class.java)
    private val inChild get() = Process.myUid() / 100000 != 0

    private fun childRestrictions() =
        DeviceRestrictions.plan(Role.CHILD_PROFILE_OWNER, Build.VERSION.SDK_INT, BuildConfig.ENFORCE_DEBUGGING_RESTRICTION)

    @Test fun ownershipAndAffiliation() {
        assumeTrue(inChild)
        assertTrue(d.isProfileOwnerApp(c.packageName))
        assertFalse(d.isDeviceOwnerApp(c.packageName))
        assertTrue("affiliated", d.isAffiliatedUser())
    }

    @Test fun everyPlannedRestrictionIsEffectiveInTheChild() {
        assumeTrue(inChild)
        val own = d.getUserRestrictions(adminComponent(c))
        childRestrictions().apply.forEach { key ->
            Log.i("WFTest", "restriction $key effective=${um.hasUserRestriction(key)} setByChildPO=${own.getBoolean(key)}")
            assertTrue("not effective: $key", um.hasUserRestriction(key))
        }
        // The three the task names, spelled out.
        assertTrue(um.hasUserRestriction(UserManager.DISALLOW_FACTORY_RESET))
        assertTrue(um.hasUserRestriction(UserManager.DISALLOW_ADD_USER))
        assertTrue(um.hasUserRestriction(UserManager.DISALLOW_UNINSTALL_APPS))
    }

    @Test fun uninstallOfOurAppFails() {
        assumeTrue(inChild)
        val user = Process.myUid() / 100000
        assertTrue(d.isUninstallBlocked(adminComponent(c), c.packageName))
        val chromeHere = shell("pm list packages --user $user ${PolicyApplier.CHROME}").contains(PolicyApplier.CHROME)
        Log.i("WFTest", "chrome installed in child: $chromeHere")
        if (chromeHere) assertTrue("Chrome uninstall must be blocked", d.isUninstallBlocked(adminComponent(c), PolicyApplier.CHROME))
        // 1. With every restriction in place.
        val out1 = shell("pm uninstall --user $user ${c.packageName}")
        Log.i("WFTest", "uninstall (restrictions on): $out1")
        assertTrue(out1, out1.contains("Failure"))
        // 2. With the two restrictions lifted, setUninstallBlocked alone must still stop it.
        val admin = adminComponent(c)
        try {
            d.clearUserRestriction(admin, UserManager.DISALLOW_UNINSTALL_APPS)
            d.clearUserRestriction(admin, UserManager.DISALLOW_APPS_CONTROL)
            val out2 = shell("pm uninstall --user $user ${c.packageName}")
            Log.i("WFTest", "uninstall (only setUninstallBlocked): $out2")
            assertTrue(out2, out2.contains("Failure"))
        } finally {
            PolicyApplier.applyForCurrentUser(c)
        }
        assertTrue(um.hasUserRestriction(UserManager.DISALLOW_UNINSTALL_APPS))
    }

}

/** Settings UI inside the child user: "Add user" is disabled and there is no factory-reset entry. */
class ChildSettingsUiTest {
    private val c = ctx()
    private val device = androidx.test.uiautomator.UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val inChild get() = Process.myUid() / 100000 != 0

    private fun openSettingsSystem() {
        device.wakeUp()
        device.executeShellCommand("input keyevent 82")
        // Dismiss the (PIN-less) keyguard of the freshly switched-to user.
        device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5, device.displayWidth / 2, device.displayHeight / 5, 20)
        device.pressHome()
        val i = android.content.Intent(Settings.ACTION_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        c.startActivity(i)
        device.wait(androidx.test.uiautomator.Until.hasObject(androidx.test.uiautomator.By.pkg("com.android.settings")), 15000)
        val scroll = androidx.test.uiautomator.UiScrollable(androidx.test.uiautomator.UiSelector().scrollable(true))
        assertTrue("settings did not open", device.hasObject(androidx.test.uiautomator.By.pkg("com.android.settings")))
        assertTrue(scroll.scrollTextIntoView("System"))
        device.findObject(androidx.test.uiautomator.By.text("System")).click()
        device.wait(androidx.test.uiautomator.Until.hasObject(androidx.test.uiautomator.By.text("Reset options")), 10000)
    }

    @Test fun addUserIsDisabledAndNoFactoryResetEntry() {
        assumeTrue(inChild)
        openSettingsSystem()
        // Reset options: the page loads, offers app-preferences reset, and has no factory reset.
        device.findObject(androidx.test.uiautomator.By.text("Reset options")).click()
        assertTrue(device.wait(androidx.test.uiautomator.Until.hasObject(androidx.test.uiautomator.By.textContains("Reset app preferences")), 10000))
        assertFalse(device.hasObject(androidx.test.uiautomator.By.textContains("Erase all data")))
        device.pressBack()
        // Multiple users: "Add user" exists but is disabled.
        assertTrue(device.wait(androidx.test.uiautomator.Until.hasObject(androidx.test.uiautomator.By.text("Multiple users")), 10000))
        device.findObject(androidx.test.uiautomator.By.text("Multiple users")).click()
        assertTrue(device.wait(androidx.test.uiautomator.Until.hasObject(androidx.test.uiautomator.By.text("Add user")), 10000))
        val add = device.findObject(androidx.test.uiautomator.By.text("Add user"))
        assertFalse("Add user must be disabled", add.isEnabled)
        add.click()
        val blocked = device.wait(androidx.test.uiautomator.Until.hasObject(androidx.test.uiautomator.By.textContains("IT admin")), 5000)
        Log.i("WFTest", "blocked dialog shown=$blocked")
        assertTrue("blocked-by-admin dialog", blocked)
    }
}
