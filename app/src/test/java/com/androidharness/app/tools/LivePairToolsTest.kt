package com.androidharness.app.tools

import com.androidharness.app.agent.LivePairBuffer
import com.androidharness.app.agent.LivePairBufferRegistry
import com.androidharness.app.workspace.FileFs
import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The four file-edit tools route through the open editor buffer when the file is on screen. */
class LivePairToolsTest {
    @get:Rule val temp = TemporaryFolder()

    /** In-memory stand-in for EditorBuffer: text + a fake disk with version checks. */
    private class FakeBuffer(var text: String) : LivePairBuffer {
        var disk = text
        var diskVersionValue = "v1"

        override fun currentText(): String? = text
        override fun replaceRange(oldStart: Int, oldEnd: Int, newStart: Int, newEnd: Int, newText: String): Boolean {
            text = text.substring(0, oldStart) + newText.substring(newStart, newEnd) + text.substring(oldEnd)
            return true
        }

        override fun encode(text: String): ByteArray? = text.toByteArray(Charsets.UTF_8)
        override fun diskVersion(): String? = diskVersionValue
        override fun writeDisk(workspace: WorkspaceFs, path: String, expectedVersion: String, bytes: ByteArray): String? {
            if (expectedVersion != diskVersionValue) return null
            disk = bytes.toString(Charsets.UTF_8)
            diskVersionValue = "v2"
            return diskVersionValue
        }

        override fun markSaved(version: String, text: String) {}
    }

    private fun registry() = LivePairBufferRegistry(Dispatchers.Unconfined)
    private fun ctx(sessionId: String? = "s1") = ToolContext(FileFs(temp.root), sessionId = sessionId)
    private fun file(path: String) = temp.root.resolve(path)

    @Test fun `write_file lands in the open buffer and flushes to disk`() = runBlocking {
        file("a.kt").writeText("one\ntwo\n")
        val reg = registry()
        val buffer = FakeBuffer("one\ntwo\n")
        reg.register("s1", "a.kt", buffer)
        val result = WriteFileTool(reg).execute(
            buildJsonObject { put("path", JsonPrimitive("a.kt")); put("content", JsonPrimitive("one\ntwo\nthree\n")) }, ctx())
        assertTrue(result.ok)
        assertEquals("one\ntwo\nthree\n", buffer.text)
        assertEquals("one\ntwo\nthree\n", buffer.disk)
    }

    @Test fun `write_file without an open buffer writes disk as before`() = runBlocking {
        file("a.kt").writeText("one\n")
        val result = WriteFileTool(registry()).execute(
            buildJsonObject { put("path", JsonPrimitive("a.kt")); put("content", JsonPrimitive("new\n")) }, ctx())
        assertTrue(result.ok)
        assertEquals("new\n", file("a.kt").readText())
    }

    @Test fun `edit_file matches the buffer text, not stale disk`() = runBlocking {
        file("a.kt").writeText("one\nold\nthree\n")
        val reg = registry()
        // The user typed an unsaved line; the agent's old_string still matches the buffer.
        val buffer = FakeBuffer("user note\none\nold\nthree\n")
        reg.register("s1", "a.kt", buffer)
        val result = EditFileTool(reg).execute(
            buildJsonObject {
                put("path", JsonPrimitive("a.kt"))
                put("old_string", JsonPrimitive("old"))
                put("new_string", JsonPrimitive("new"))
            }, ctx())
        assertTrue(result.ok)
        assertEquals("user note\none\nnew\nthree\n", buffer.text)
        assertEquals("user note\none\nnew\nthree\n", buffer.disk)
        // The real disk file was not written past the buffer: the fake owns the flush in this test.
        assertEquals("one\nold\nthree\n", file("a.kt").readText())
    }

    @Test fun `edit_file without an open buffer writes disk as before`() = runBlocking {
        file("a.kt").writeText("one\nold\nthree\n")
        val result = EditFileTool(registry()).execute(
            buildJsonObject {
                put("path", JsonPrimitive("a.kt"))
                put("old_string", JsonPrimitive("old"))
                put("new_string", JsonPrimitive("new"))
            }, ctx())
        assertTrue(result.ok)
        assertEquals("one\nnew\nthree\n", file("a.kt").readText())
    }

    @Test fun `multi_edit applies every edit to the buffer`() = runBlocking {
        file("a.kt").writeText("one\ntwo\nthree\n")
        val reg = registry()
        val buffer = FakeBuffer("one\ntwo\nthree\n")
        reg.register("s1", "a.kt", buffer)
        val result = MultiEditTool(reg).execute(
            buildJsonObject {
                put("path", JsonPrimitive("a.kt"))
                put("edits", buildJsonArray {
                    add(buildJsonObject { put("old_string", JsonPrimitive("one")); put("new_string", JsonPrimitive("uno")) })
                    add(buildJsonObject { put("old_string", JsonPrimitive("three")); put("new_string", JsonPrimitive("tres")) })
                })
            }, ctx())
        assertTrue(result.ok)
        assertEquals("uno\ntwo\ntres\n", buffer.text)
        assertEquals("uno\ntwo\ntres\n", buffer.disk)
    }

    @Test fun `apply_patch lands the hunk in the buffer`() = runBlocking {
        file("a.kt").writeText("one\ntwo\nthree\n")
        val reg = registry()
        val buffer = FakeBuffer("one\ntwo\nthree\n")
        reg.register("s1", "a.kt", buffer)
        val patch = "--- a/a.kt\n+++ b/a.kt\n@@ -1,3 +1,3 @@\n one\n-two\n+2\n three\n"
        val result = ApplyPatchTool(reg).execute(
            buildJsonObject { put("patch", JsonPrimitive(patch)) }, ctx())
        assertTrue(result.ok)
        assertEquals("one\n2\nthree\n", buffer.text)
        assertEquals("one\n2\nthree\n", buffer.disk)
    }

    @Test fun `apply_patch dry run touches neither buffer nor disk`() = runBlocking {
        file("a.kt").writeText("one\ntwo\nthree\n")
        val reg = registry()
        val buffer = FakeBuffer("one\ntwo\nthree\n")
        reg.register("s1", "a.kt", buffer)
        val patch = "--- a/a.kt\n+++ b/a.kt\n@@ -1,3 +1,3 @@\n one\n-two\n+2\n three\n"
        val result = ApplyPatchTool(reg).execute(
            buildJsonObject { put("patch", JsonPrimitive(patch)); put("dry_run", JsonPrimitive(true)) }, ctx())
        assertTrue(result.ok)
        assertEquals("one\ntwo\nthree\n", buffer.text)
        assertEquals("one\ntwo\nthree\n", buffer.disk)
        assertEquals("one\ntwo\nthree\n", file("a.kt").readText())
    }
}
