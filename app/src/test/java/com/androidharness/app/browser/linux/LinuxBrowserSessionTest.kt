package com.androidharness.app.browser.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxBrowserSessionTest {
    @Test fun `fetch argv pins the lightpanda fetch command`() {
        assertEquals(
            listOf("/root/lightpanda", "fetch", "--dump", "markdown", "https://example.com"),
            lightpandaFetchArgv("markdown", "https://example.com"),
        )
        assertEquals(
            listOf("/root/lightpanda", "fetch", "--dump", "html", "https://example.com"),
            lightpandaFetchArgv("html", "https://example.com"),
        )
    }

    @Test fun `png dump argv redirects to the guest file`() {
        assertEquals(
            listOf(
                "/bin/sh", "-c",
                "/root/lightpanda fetch --dump png 'https://example.com' > '/root/lightpanda-page.png'",
            ),
            lightpandaDumpPngArgv("https://example.com", "/root/lightpanda-page.png"),
        )
    }

    @Test fun `png dump argv quotes a url with a single quote`() {
        val argv = lightpandaDumpPngArgv("https://example.com/a'b", "/root/lightpanda-page.png")
        assertEquals("/bin/sh", argv[0])
        assertEquals("-c", argv[1])
        assertTrue(argv[2].contains("'https://example.com/a'\\''b'"))
    }
}
