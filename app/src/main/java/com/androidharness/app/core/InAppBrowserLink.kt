package com.androidharness.app.core

import java.net.URI

/**
 * Where a tapped link opens. The app carries its own Chromium WebView
 * ([com.androidharness.app.ui.chat.components.WebPreviewSheet]), the same
 * engine the agent's `browser_navigate` drives, so a web link can open
 * there and the reader never leaves for an external browser. Only links
 * that preview cannot render — mailto:, tel:, intent:, file:, an
 * unparseable address, a port no WebView accepts — still go through the
 * system intent.
 */
object InAppBrowserLink {

    /** Schemes the in-app Chromium preview can load. */
    private val RENDERABLE_SCHEMES = setOf("http", "https")

    /**
     * True when [url] is an absolute http(s) address with a real host, so
     * the in-app preview can load and render it. Pure: no Android types,
     * so the routing rule is unit-tested without a WebView.
     */
    fun canRender(url: String): Boolean {
        val trimmed = url.trim()
        val scheme = trimmed.substringBefore(':', missingDelimiterValue = "").lowercase()
        if (scheme !in RENDERABLE_SCHEMES) return false
        val parsed = runCatching { URI(trimmed) }.getOrNull()
        if (parsed != null) {
            if (parsed.host.isNullOrBlank()) return false
            return parsed.port == -1 || parsed.port in 1..65535
        }
        // java.net.URI is strict; a WebView is not. Keep a plainly formed
        // http(s) address in-app rather than dropping the reader into
        // another app over an unescaped character.
        val authority = trimmed.substringAfter("://", "")
            .substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isBlank() || authority.any { it.isWhitespace() }) return false
        return authority.substringBeforeLast(':', authority).isNotBlank()
    }
}
