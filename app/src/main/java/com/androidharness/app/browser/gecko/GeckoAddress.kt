package com.androidharness.app.browser.gecko

/**
 * Turns whatever the address bar received into a URL Gecko can load.
 *
 * Typing "example.com" is the common case, so a missing scheme means https
 * rather than a search: this screen is a browser, not a search box. Kept free of
 * Android types so a plain JVM test can cover it.
 */
internal fun geckoAddressUrl(input: String): String {
    val trimmed = input.trim()
    if (trimmed.isEmpty()) return "about:blank"
    val hasScheme = trimmed.contains("://") || trimmed.startsWith("about:", true) ||
        trimmed.startsWith("data:", true) || trimmed.startsWith("file:", true)
    return if (hasScheme) trimmed else "https://$trimmed"
}
