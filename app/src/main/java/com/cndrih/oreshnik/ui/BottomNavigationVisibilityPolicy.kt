package com.cndrih.oreshnik.ui

/**
 * Identifies the four primary destinations that share the floating bottom navigation dock.
 * Full-screen viewers and drawer-only destinations deliberately remain outside this set.
 */
internal object BottomNavigationVisibilityPolicy {
    fun isPrimaryTab(
        tabId: Int,
        chatTab: Int,
        projectsTab: Int,
        codeTab: Int,
        artifactsTab: Int
    ): Boolean =
        tabId == chatTab ||
            tabId == projectsTab ||
            tabId == codeTab ||
            tabId == artifactsTab
}
