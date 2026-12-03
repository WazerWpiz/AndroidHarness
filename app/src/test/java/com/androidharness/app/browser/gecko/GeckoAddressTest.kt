package com.androidharness.app.browser.gecko

import org.junit.Assert.assertEquals
import org.junit.Test

class GeckoAddressTest {
    @Test
    fun `a bare host becomes https`() {
        assertEquals("https://example.com/docs", geckoAddressUrl("example.com/docs"))
    }

    @Test
    fun `typed addresses keep the scheme they carry`() {
        assertEquals("http://example.com", geckoAddressUrl("http://example.com"))
        assertEquals("file:///sdcard/page.html", geckoAddressUrl("file:///sdcard/page.html"))
    }

    @Test
    fun `host and port without a scheme is not mistaken for one`() {
        assertEquals("https://localhost:3000/app", geckoAddressUrl(" localhost:3000/app "))
    }

    @Test
    fun `internal pages are loaded as written`() {
        assertEquals("about:blank", geckoAddressUrl("about:blank"))
        assertEquals("about:blank", geckoAddressUrl("   "))
    }

    @Test
    fun `a data url is not turned into a search`() {
        assertEquals("data:text/html,hello", geckoAddressUrl("data:text/html,hello"))
    }
}
