package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RootUiHierarchyParserTest {
    private val xml = """<hierarchy rotation="0"><node text="" content-desc="" resource-id="app:id/root" class="Root" bounds="[0,0][400,800]"><node text="First" content-desc="first item" resource-id="app:id/first" class="TextView" bounds="[0,0][400,80]" /><node text="Target &amp; details" content-desc="Target description" resource-id="app:id/target" class="Button" bounds="[0,80][400,160]" clickable="true" /></node></hierarchy>"""

    @Test
    fun findsNodesInCompactSingleLineXmlAndMatchesViewIds() {
        val byText = RootUiHierarchyParser.findNode(xml, "Target & details")
        val byDescription = RootUiHierarchyParser.findNode(xml, "Target description")
        val byViewId = RootUiHierarchyParser.findNode(xml, "app:id/target")
        assertNotNull(byText)
        assertNotNull(byDescription)
        assertNotNull(byViewId)
        assertTrue(byViewId!!.contains("viewId=app:id/target"))
        assertTrue(byText!!.contains("text=Target & details"))
    }

    @Test
    fun missingSelectorReturnsNullInsteadOfWholeTree() {
        assertNull(RootUiHierarchyParser.findNode(xml, "not present"))
    }

    @Test
    fun treeSummaryIsBounded() {
        val summary = RootUiHierarchyParser.summarize(xml, 48)
        assertTrue(summary.length < 150)
        assertTrue(summary.contains("uiautomator hierarchy summary"))
    }
}
