package com.androidharness.app.devicecontrol

import com.androidharness.app.tools.ToolContext
import com.androidharness.app.workspace.FileFs
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P16 — the four tools: hidden while the toggle is off, visible while
 * it is on, and wired through the host with the right names and
 * read-only flags. (The SSH-workspace guard mirrors
 * DeviceOwnerShellTool and is covered by construction: isAvailable
 * requires a non-SSH workspace.)
 */
class DeviceControlToolsTest {

    private val root: File = Files.createTempDirectory("device-control-tools").toFile()
    private val ctx = ToolContext(FileFs(File(".")))

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun host(enabled: Boolean): DeviceControlHost {
        val host = DeviceControlHost(root, FakeDeviceShell())
        host.updateSettings(DeviceControlSettings(enabled = enabled))
        return host
    }

    @Test
    fun `toggle off hides all four tools`() {
        val tools = host(enabled = false).tools()
        assertEquals(listOf("screen_read", "screen_tap", "screen_type", "screen_wait"), tools.map { it.name })
        assertTrue(tools.none { it.isAvailable(ctx) })
    }

    @Test
    fun `toggle on shows all four tools`() {
        val tools = host(enabled = true).tools()
        assertTrue(tools.all { it.isAvailable(ctx) })
        assertEquals(setOf("screen_read", "screen_wait"), tools.filter { it.isReadOnly }.map { it.name }.toSet())
        assertEquals(setOf("screen_tap", "screen_type"), tools.filter { !it.isReadOnly }.map { it.name }.toSet())
    }

    @Test
    fun `screen_read executes through the host runner`() = runBlocking {
        val tools = host(enabled = true).tools()
        val read = tools.first { it.name == "screen_read" }
        val result = read.execute(buildJsonObject { }, ctx)
        assertTrue(result.ok)
        assertTrue(result.output.contains("Settings"))
    }

    @Test
    fun `screen_tap with no target fails cleanly`() = runBlocking {
        val tools = host(enabled = true).tools()
        val tap = tools.first { it.name == "screen_tap" }
        val result = tap.execute(buildJsonObject { put("text", "Nope") }, ctx)
        assertFalse(result.ok)
        assertTrue(result.output.contains("ELEMENT_NOT_FOUND"))
    }

    @Test
    fun `disabled tools refuse execution`() = runBlocking {
        val tools = host(enabled = false).tools()
        val read = tools.first { it.name == "screen_read" }
        val failed = runCatching { read.execute(buildJsonObject { }, ctx) }
        assertTrue(failed.isFailure)
    }
}
