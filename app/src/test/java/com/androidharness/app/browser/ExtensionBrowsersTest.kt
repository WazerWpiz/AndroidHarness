package com.androidharness.app.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExtensionBrowsersTest {
    private fun installed(vararg ids: String) = ids.map { id ->
        val browser = ExtensionBrowsers.catalog.first { it.id == id }
        InstalledExtensionBrowser(browser, browser.packages.first(), browser.name)
    }

    @Test fun `nothing installed picks nothing`() {
        assertNull(chooseBrowser(emptyList(), null))
        assertNull(chooseBrowser(emptyList(), "firefox"))
    }

    @Test fun `an unsaved choice falls back to the first installed browser`() {
        assertEquals("firefox", chooseBrowser(installed("firefox", "brave"), null)?.browser?.id)
        assertEquals("edge", chooseBrowser(installed("edge", "lemur"), "")?.browser?.id)
    }

    @Test fun `the saved browser wins while it is still installed`() {
        assertEquals("brave", chooseBrowser(installed("firefox", "brave"), "brave")?.browser?.id)
    }

    @Test fun `a saved browser that was uninstalled falls back instead of opening nothing`() {
        assertEquals("lemur", chooseBrowser(installed("lemur"), "firefox")?.browser?.id)
    }

    @Test fun `every catalog entry keeps its id unique and lists at least one package`() {
        val ids = ExtensionBrowsers.catalog.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        ExtensionBrowsers.catalog.forEach { browser ->
            assertEquals("duplicate package for ${browser.id}", browser.packages.size, browser.packages.toSet().size)
            org.junit.Assert.assertTrue(browser.packages.isNotEmpty())
        }
    }

    @Test fun `external open targets the preferred installed browser`() {
        val target = externalOpenTarget(chooseBrowser(installed("firefox", "lemur"), "lemur"))
        org.junit.Assert.assertTrue(target is ExternalOpenTarget.ExtensionBrowser)
        assertEquals(
            "com.lemurbrowser.exts",
            (target as ExternalOpenTarget.ExtensionBrowser).browser.packageName,
        )
    }

    @Test fun `external open falls back to system default when nothing is installed`() {
        assertEquals(ExternalOpenTarget.SystemDefault, externalOpenTarget(null))
    }
}
