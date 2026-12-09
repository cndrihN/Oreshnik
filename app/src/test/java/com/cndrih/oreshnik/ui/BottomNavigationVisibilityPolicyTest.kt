package com.cndrih.oreshnik.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BottomNavigationVisibilityPolicyTest {
    @Test
    fun allFourPrimarySectionsKeepBottomNavigationVisible() {
        val primaryTabs = listOf(10, 20, 30, 40)

        primaryTabs.forEach { tab ->
            assertTrue(
                "$tab should be a primary bottom-navigation destination",
                BottomNavigationVisibilityPolicy.isPrimaryTab(tab, 10, 20, 30, 40)
            )
        }
    }

    @Test
    fun standaloneAndHiddenScreensDoNotUseBottomNavigation() {
        val standaloneTabs = listOf(-1, 0, 50, 60)

        standaloneTabs.forEach { tab ->
            assertFalse(
                "$tab should not display the primary bottom-navigation dock",
                BottomNavigationVisibilityPolicy.isPrimaryTab(tab, 10, 20, 30, 40)
            )
        }
    }
}
