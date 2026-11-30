package com.androidharness.app.devicecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P16 — [UiTreeParser]: a uiautomator dump yields clickable elements
 * only (text, id, bounds), with the tap point at the bounds centre,
 * and the compact form stays small enough for one turn.
 */
class UiTreeParserTest {

    companion object {
        const val DUMP_A = """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.example" content-desc="" checkable="false" checked="false" clickable="false" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,0][1080,2400]">
    <node index="0" text="Settings" resource-id="com.example:id/title" class="android.widget.TextView" package="com.example" content-desc="" checkable="false" checked="false" clickable="true" enabled="true" focusable="true" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[100,200][300,240]" />
    <node index="1" text="" resource-id="com.example:id/icon" class="android.widget.ImageView" package="com.example" content-desc="Back" checkable="false" checked="false" clickable="true" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,0][96,96]" />
    <node index="2" text="Hidden" resource-id="com.example:id/hidden" class="android.widget.TextView" package="com.example" content-desc="" checkable="false" checked="false" clickable="false" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,500][200,540]" />
  </node>
</hierarchy>
"""
        const val DUMP_B = """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.example" content-desc="" checkable="false" checked="false" clickable="false" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,0][1080,2400]">
    <node index="0" text="Home" resource-id="com.example:id/home" class="android.widget.Button" package="com.example" content-desc="" checkable="false" checked="false" clickable="true" enabled="true" focusable="true" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[400,1000][680,1080]" />
  </node>
</hierarchy>
"""
    }

    @Test
    fun `only clickable nodes are returned`() {
        val nodes = UiTreeParser.parse(DUMP_A)
        assertEquals(2, nodes.size)
        assertEquals(listOf("Settings", "Back"), nodes.map { it.label })
    }

    @Test
    fun `text id bounds and class are read`() {
        val node = UiTreeParser.parse(DUMP_A).first()
        assertEquals("Settings", node.text)
        assertEquals("com.example:id/title", node.resourceId)
        assertEquals("title", node.idTail)
        assertEquals("android.widget.TextView", node.className)
        assertEquals(UiBounds(100, 200, 300, 240), node.bounds)
        assertTrue(node.clickable)
    }

    @Test
    fun `tap point is the bounds centre`() {
        val node = UiTreeParser.parse(DUMP_A).first()
        assertEquals(200, node.bounds.centerX)
        assertEquals(220, node.bounds.centerY)
    }

    @Test
    fun `content-desc is the label when text is empty`() {
        val node = UiTreeParser.parse(DUMP_A)[1]
        assertEquals("", node.text)
        assertEquals("Back", node.label)
        assertTrue(node.matches("Back"))
    }

    @Test
    fun `matching accepts text full id and id tail`() {
        val node = UiTreeParser.parse(DUMP_A).first()
        assertTrue(node.matches("Settings"))
        assertTrue(node.matches("com.example:id/title"))
        assertTrue(node.matches("title"))
        assertTrue(!node.matches("Setting"))
        assertTrue(!node.matches("other"))
    }

    @Test
    fun `malformed xml yields no nodes instead of throwing`() {
        assertTrue(UiTreeParser.parse("not xml at all").isEmpty())
        assertTrue(UiTreeParser.parse("").isEmpty())
    }

    @Test
    fun `compact form lists one line per node and truncates with a count`() {
        val nodes = UiTreeParser.parse(DUMP_A)
        val compact = UiTreeParser.compact(nodes)
        assertTrue(compact.contains("1. Settings | id=title | [100,200][300,240]"))
        assertTrue(compact.contains("2. Back | id=icon | [0,0][96,96]"))
        val short = UiTreeParser.compact(nodes, maxChars = 20)
        assertTrue(short.contains("more element"))
    }

    @Test
    fun `empty tree compacts to a placeholder`() {
        assertEquals("[No clickable elements on screen.]", UiTreeParser.compact(emptyList()))
    }
}
