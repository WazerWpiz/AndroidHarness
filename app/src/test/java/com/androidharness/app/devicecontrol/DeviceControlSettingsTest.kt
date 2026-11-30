package com.androidharness.app.devicecontrol

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P16 — [DeviceControlSettingsStore]: the toggle defaults to off, a
 * saved setting round-trips, and a corrupt file falls back to the
 * defaults instead of blocking the app.
 */
class DeviceControlSettingsTest {

    private val root: File = Files.createTempDirectory("device-control").toFile()
    private val store = DeviceControlSettingsStore.at(root)

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun `default is off`() {
        assertFalse(DeviceControlSettings.DEFAULT.enabled)
        assertFalse(store.load().enabled)
    }

    @Test
    fun `save and load round-trip`() {
        store.save(DeviceControlSettings(enabled = true))
        assertTrue(DeviceControlSettingsStore.at(root).load().enabled)
        store.save(DeviceControlSettings(enabled = false))
        assertFalse(DeviceControlSettingsStore.at(root).load().enabled)
    }

    @Test
    fun `corrupt file falls back to defaults`() {
        File(root, "settings.json").apply { parentFile.mkdirs(); writeText("{not json") }
        assertFalse(store.load().enabled)
    }
}
