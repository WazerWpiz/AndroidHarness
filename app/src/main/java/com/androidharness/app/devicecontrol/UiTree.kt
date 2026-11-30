package com.androidharness.app.devicecontrol

import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * One element of a `uiautomator dump` tree. Bounds come from the dump
 * verbatim (`[x1,y1][x2,y2]`); the tap point is the centre, computed
 * inside the app — the model never sees a coordinate.
 */
data class UiBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    override fun toString(): String = "[$left,$top][$right,$bottom]"

    companion object {
        private val PATTERN = Regex("""\[(\d+),(\d+)]\[(\d+),(\d+)]""")

        fun parse(raw: String): UiBounds? {
            val match = PATTERN.find(raw.trim()) ?: return null
            val (x1, y1, x2, y2) = match.destructured
            return UiBounds(x1.toInt(), y1.toInt(), x2.toInt(), y2.toInt())
        }
    }
}

data class UiNode(
    val text: String,
    val resourceId: String,
    val className: String,
    val contentDesc: String,
    val bounds: UiBounds,
    val clickable: Boolean,
) {
    /** What the model sees for this node: text first, then content-desc, then the id tail. */
    val label: String get() = when {
        text.isNotBlank() -> text
        contentDesc.isNotBlank() -> contentDesc
        resourceId.isNotBlank() -> resourceId.substringAfterLast('/')
        else -> className.substringAfterLast('.')
    }

    /** The short id the model may tap by (`com.example:id/settings` → `settings`). */
    val idTail: String get() = resourceId.substringAfterLast('/').takeIf { it.isNotBlank() } ?: ""

    /** True when the model's [query] names this node exactly — by text, content-desc, full id or id tail. */
    fun matches(query: String): Boolean =
        query.isNotBlank() && (query == text || query == contentDesc || query == resourceId || query == idTail)
}

/**
 * Parses a `uiautomator dump` XML tree. Only clickable nodes come
 * back — the rest is not actionable, and dropping it is what keeps
 * each turn small. Uses javax.xml (plain JDK), so it runs in unit
 * tests without Android.
 */
object UiTreeParser {
    /** Parses the dump; returns clickable nodes only, in document order. Empty on malformed XML. */
    fun parse(xml: String): List<UiNode> {
        val start = xml.indexOf("<hierarchy")
        if (start < 0) return emptyList()
        return runCatching {
            val factory = DocumentBuilderFactory.newInstance()
            runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            factory.isNamespaceAware = false
            val doc = factory.newDocumentBuilder().parse(xml.substring(start).byteInputStream(Charsets.UTF_8))
            val nodes = doc.getElementsByTagName("node")
            val out = ArrayList<UiNode>(nodes.length)
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                if (el.getAttribute("clickable") != "true") continue
                val bounds = UiBounds.parse(el.getAttribute("bounds")) ?: continue
                out += UiNode(
                    text = el.getAttribute("text"),
                    resourceId = el.getAttribute("resource-id"),
                    className = el.getAttribute("class"),
                    contentDesc = el.getAttribute("content-desc"),
                    bounds = bounds,
                    clickable = true,
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    /**
     * One line per node (`1. Settings | id=settings | [100,200][300,240]`),
     * capped at [maxChars] so a turn stays small. Cut nodes are counted,
     * never silently dropped.
     */
    fun compact(nodes: List<UiNode>, maxChars: Int = 8000): String {
        if (nodes.isEmpty()) return "[No clickable elements on screen.]"
        val lines = nodes.mapIndexed { index, node ->
            buildString {
                append(index + 1).append(". ").append(node.label)
                if (node.idTail.isNotBlank()) append(" | id=").append(node.idTail)
                append(" | ").append(node.bounds)
            }
        }
        val full = lines.joinToString("\n")
        if (full.length <= maxChars) return full
        val cut = full.substring(0, maxChars).substringBeforeLast("\n", "")
        val shown = cut.lines().size
        return cut + "\n[… ${lines.size - shown} more elements]"
    }
}
