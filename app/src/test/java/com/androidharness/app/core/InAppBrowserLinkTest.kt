package com.androidharness.app.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Link routing: a tapped web link opens in the app's own Chromium
 * preview, and only a link the preview cannot render still leaves the app.
 */
class InAppBrowserLinkTest {

    @Test
    fun `web links render in the in-app preview`() {
        listOf(
            "https://example.com",
            "https://example.com/page?x=1#top",
            "http://localhost:5173/app",
            "http://127.0.0.1:8080/index.html",
            "HTTPS://Example.COM",
            "  https://example.com  ",
        ).forEach { assertTrue(it, InAppBrowserLink.canRender(it)) }
    }

    @Test
    fun `links the preview cannot render still leave the app`() {
        listOf(
            "",
            "   ",
            "javascript:alert(1)",
            "mailto:me@example.com",
            "tel:+123",
            "intent://scan/#Intent;scheme=zxing;end",
            "file:///etc/hosts",
            "http://",
            "https://",
            "https:///nohost",
            "http://localhost:99999",
            "not a url",
            "example.com",
        ).forEach { assertFalse(it, InAppBrowserLink.canRender(it)) }
    }
}
