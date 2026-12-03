package com.androidharness.app.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserAddressTest {
    @Test
    fun `a bare host becomes https`() {
        assertEquals("https://example.com/docs", browserAddressUrl("example.com/docs"))
    }

    @Test
    fun `typed addresses keep the scheme they carry`() {
        assertEquals("http://example.com", browserAddressUrl("http://example.com"))
        assertEquals("file:///sdcard/page.html", browserAddressUrl("file:///sdcard/page.html"))
    }

    @Test
    fun `host and port without a scheme is not mistaken for one`() {
        assertEquals("https://localhost:3000/app", browserAddressUrl(" localhost:3000/app "))
    }

    @Test
    fun `internal pages are loaded as written`() {
        assertEquals("about:blank", browserAddressUrl("about:blank"))
        assertEquals("about:blank", browserAddressUrl("   "))
    }

    @Test
    fun `a data url is not turned into a search`() {
        assertEquals("data:text/html,hello", browserAddressUrl("data:text/html,hello"))
    }
}
