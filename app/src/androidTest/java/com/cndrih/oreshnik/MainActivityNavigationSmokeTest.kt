package com.cndrih.oreshnik

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.GravityCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.os.SystemClock
import android.app.Instrumentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device-level smoke coverage for the real MainActivity shell and its main destinations.
 *
 * These checks intentionally avoid provider credentials, external folders, permission grants,
 * package installation and destructive workspace actions. They verify navigation and rendering
 * only, using the same destination entry points wired to the drawer and bottom navigation.
 */
@RunWith(AndroidJUnit4::class)
class MainActivityNavigationSmokeTest {

    @Test
    fun mainSectionsRenderDrawerClosesAndBackRestoresPreviousScreen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var ready = false
            val deadline = SystemClock.elapsedRealtime() + 45_000L
            while (!ready && SystemClock.elapsedRealtime() < deadline) {
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    ready = runCatching {
                        activity.chatScreenActive &&
                            activity.topBar.isLaidOut &&
                            activity.topBar.width > 0 &&
                            activity.appDrawer.isLaidOut &&
                            activity.appDrawer.width > 0 &&
                            activity.appDrawer.height > 0 &&
                            activity.appDrawer.childCount >= 2 &&
                            activity.appDrawer.getChildAt(1).isLaidOut &&
                            activity.appDrawer.getChildAt(1).width > 0
                    }.getOrDefault(false)
                }
                if (!ready) SystemClock.sleep(250L)
            }
            assertTrue(
                "MainActivity did not finish building the chat shell within 45 seconds.",
                ready
            )

            // Open the drawer and dispatch Back through the real Activity callback.
            // DrawerLayout closes with its normal animation, so poll outside onActivity until
            // the close settles instead of asserting its transitional state on the same frame.
            scenario.onActivity { activity ->
                activity.appDrawer.openDrawer(GravityCompat.START, false)
                assertTrue("The navigation drawer did not open.", activity.appDrawer.isDrawerOpen(GravityCompat.START))
                activity.onBackPressedDispatcher.onBackPressed()
            }
            var drawerClosed = false
            val drawerCloseDeadline = SystemClock.elapsedRealtime() + 3_000L
            while (!drawerClosed && SystemClock.elapsedRealtime() < drawerCloseDeadline) {
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    drawerClosed = !activity.appDrawer.isDrawerOpen(GravityCompat.START)
                }
                if (!drawerClosed) SystemClock.sleep(50L)
            }
            assertTrue("Back did not finish closing the navigation drawer.", drawerClosed)
            scenario.onActivity { activity ->
                assertTrue("Closing the drawer unexpectedly left Chat.", activity.chatScreenActive)
            }

            scenario.onActivity { activity ->
                // Exercise actual drawer-row click listeners, not just the destination methods.
                activity.appDrawer.openDrawer(GravityCompat.START, false)
                val agentsRow = activity.drawerRows[R.id.nav_agents]
                assertNotNull("Agents drawer row is missing.", agentsRow)
                assertTrue("Agents drawer row did not accept a click.", agentsRow!!.performClick())
                assertEquals("Agents", activity.topBar.title.toString())
                assertTextVisible(activity, "Choose an agent, manage its skills and review recent work.")
            }

            var agentsDrawerClosed = false
            val agentsCloseDeadline = SystemClock.elapsedRealtime() + 3_000L
            while (!agentsDrawerClosed && SystemClock.elapsedRealtime() < agentsCloseDeadline) {
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    agentsDrawerClosed = !activity.appDrawer.isDrawerOpen(GravityCompat.START)
                }
                if (!agentsDrawerClosed) SystemClock.sleep(50L)
            }
            assertTrue("Selecting Agents did not finish closing the drawer.", agentsDrawerClosed)

            scenario.onActivity { activity ->
                activity.appDrawer.openDrawer(GravityCompat.START, false)
                val sessionsRow = activity.drawerRows[R.id.nav_sessions]
                assertNotNull("Sessions drawer row is missing.", sessionsRow)
                sessionsRow!!.performClick()
                assertEquals("Sessions", activity.topBar.title.toString())
                assertTextVisible(activity, "Your conversations are saved separately on this device.")
            }
            waitForDrawerClosed(scenario, instrumentation, "Selecting Sessions")

            scenario.onActivity { activity ->
                activity.appDrawer.openDrawer(GravityCompat.START, false)
                val skillsRow = activity.drawerRows[R.id.nav_skills]
                assertNotNull("Skills & memory drawer row is missing.", skillsRow)
                skillsRow!!.performClick()
                assertEquals("Skills", activity.topBar.title.toString())
                assertTextVisible(activity, "Manage reusable skills for your active agent.")
            }
            waitForDrawerClosed(scenario, instrumentation, "Selecting Skills")

            scenario.onActivity { activity ->
                activity.navigateTo(R.id.nav_tools)
                assertEquals("Tools", activity.topBar.title.toString())
                assertTextVisible(activity, "Only enabled tools can run.")
            }

            scenario.onActivity { activity ->
                activity.appDrawer.openDrawer(GravityCompat.START, false)
                val settingsRow = activity.drawerRows[R.id.nav_settings]
                assertNotNull("Settings drawer row is missing.", settingsRow)
                settingsRow!!.performClick()
                assertEquals("Settings", activity.topBar.title.toString())
                assertTextVisible(activity, "Appearance, provider and device preferences.")
                assertTextVisible(activity, "Ubuntu Linux runtime")
                assertTextVisible(activity, "There is no separate Android SDK Manager screen")
            }
            waitForDrawerClosed(scenario, instrumentation, "Selecting Settings")

            scenario.onActivity { activity ->
                activity.onBackPressedDispatcher.onBackPressed()
                assertEquals("Back from Settings did not restore Tools.", "Tools", activity.topBar.title.toString())
                assertTextVisible(activity, "Tools & connections")
            }

            scenario.onActivity { activity ->
                activity.navigateTo(R.id.nav_projects)
                assertTextVisible(activity, "Keep chats, files and instructions together.")
                activity.navigateTo(R.id.nav_code)
                assertEquals("Code", activity.topBar.title.toString())
                assertTextVisible(activity, "Browse and edit files in Oreshnik's private workspace")
                activity.navigateTo(R.id.nav_artifacts)
                assertEquals("Artifacts", activity.topBar.title.toString())
                assertTextVisible(activity, "Search artifacts")
                activity.navigateTo(R.id.nav_chat)
                assertTrue("Returning to Chat did not reactivate the chat surface.", activity.chatScreenActive)
                assertTrue("The Chat composer was not restored.", activity.composerHost.visibility == View.VISIBLE)
            }
        }
    }

    private fun waitForDrawerClosed(
        scenario: ActivityScenario<MainActivity>,
        instrumentation: Instrumentation,
        label: String
    ) {
        var closed = false
        val deadline = SystemClock.elapsedRealtime() + 3_000L
        while (!closed && SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                closed = !activity.appDrawer.isDrawerOpen(GravityCompat.START)
            }
            if (!closed) SystemClock.sleep(50L)
        }
        assertTrue("$label did not finish closing the navigation drawer.", closed)
    }

    private fun assertTextVisible(activity: MainActivity, expected: String) {
        assertTrue(
            "Expected visible UI text was not found: $expected",
            containsText(activity.window.decorView, expected)
        )
    }

    private fun containsText(view: View, expected: String): Boolean {
        if (view is TextView) {
            val visibleText = view.text?.toString().orEmpty()
            val visibleHint = view.hint?.toString().orEmpty()
            if (visibleText.contains(expected, ignoreCase = true) ||
                visibleHint.contains(expected, ignoreCase = true)
            ) {
                return true
            }
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                if (containsText(view.getChildAt(index), expected)) return true
            }
        }
        return false
    }
}
