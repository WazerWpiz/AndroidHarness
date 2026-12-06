package com.androidharness.app.agent

import com.androidharness.app.workspace.FileFs
import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LiveEditApplierTest {
    @get:Rule val temp = TemporaryFolder()

    /** In-memory stand-in for EditorBuffer: text + a fake disk with version checks. */
    private class FakeBuffer(var text: String) : LivePairBuffer {
        var disk = text
        var diskVersionValue = "v1"
        var failWrite = false
        var failReplace = false
        var savedMark: Pair<String, String>? = null

        override fun currentText(): String? = text
        override fun replaceRange(oldStart: Int, oldEnd: Int, newStart: Int, newEnd: Int, newText: String): Boolean {
            if (failReplace) return false
            text = text.substring(0, oldStart) + newText.substring(newStart, newEnd) + text.substring(oldEnd)
            return true
        }

        override fun encode(text: String): ByteArray? = text.toByteArray(Charsets.UTF_8)
        override fun diskVersion(): String? = diskVersionValue
        override fun writeDisk(workspace: WorkspaceFs, path: String, expectedVersion: String, bytes: ByteArray): String? {
            if (failWrite || expectedVersion != diskVersionValue) return null
            disk = bytes.toString(Charsets.UTF_8)
            diskVersionValue = "v2"
            return diskVersionValue
        }

        override fun markSaved(version: String, text: String) {
            savedMark = version to text
        }
    }

    private fun registry() = LivePairBufferRegistry(Dispatchers.Unconfined)

    @Test fun `changedRange is null for identical texts`() {
        assertNull(LiveEditApplier.changedRange("a\nb\n", "a\nb\n"))
    }

    @Test fun `changedRange covers an insertion at the end`() {
        val range = LiveEditApplier.changedRange("a\n", "a\nb\n")!!
        assertEquals(2, range.oldStart)
        assertEquals(2, range.oldEnd)
        assertEquals(2, range.newStart)
        assertEquals(4, range.newEnd)
    }

    @Test fun `changedRange covers a middle replacement`() {
        val range = LiveEditApplier.changedRange("a\nold\nb\n", "a\nnew\nb\n")!!
        assertEquals(2, range.oldStart)
        assertEquals(5, range.oldEnd)
        assertEquals(2, range.newStart)
        assertEquals(5, range.newEnd)
    }

    @Test fun `changedRange covers a deletion`() {
        val range = LiveEditApplier.changedRange("a\nb\nc\n", "a\nc\n")!!
        assertEquals(2, range.oldStart)
        assertEquals(4, range.oldEnd)
        assertEquals(2, range.newStart)
        assertEquals(2, range.newEnd)
    }

    @Test fun `changedRange spans a whole rewrite`() {
        val range = LiveEditApplier.changedRange("one", "two\nthree\n")!!
        assertEquals(0, range.oldStart)
        assertEquals(3, range.oldEnd)
        assertEquals(0, range.newStart)
        assertEquals(10, range.newEnd)
    }

    @Test fun `apply writes the buffer and flushes to disk`() = runBlocking {
        val reg = registry()
        val buffer = FakeBuffer("a\nold\nb\n")
        reg.register("s1", "a.kt", buffer)
        val outcome = LiveEditApplier.apply(reg, "s1", "a.kt", "a\nold\nb\n", "a\nnew\nb\n", FileFs(temp.root))
        assertEquals(LiveEditOutcome.AppliedToBuffer(true), outcome)
        assertEquals("a\nnew\nb\n", buffer.text)
        assertEquals("a\nnew\nb\n", buffer.disk)
        assertEquals("v2" to "a\nnew\nb\n", buffer.savedMark)
    }

    @Test fun `apply with no open buffer reports NotOpen`() = runBlocking {
        val outcome = LiveEditApplier.apply(registry(), "s1", "a.kt", "a\n", "b\n", FileFs(temp.root))
        assertEquals(LiveEditOutcome.NotOpen, outcome)
    }

    @Test fun `apply with a changed buffer reports Stale and touches nothing`() = runBlocking {
        val reg = registry()
        val buffer = FakeBuffer("a\nuser typed\nold\nb\n")
        reg.register("s1", "a.kt", buffer)
        val outcome = LiveEditApplier.apply(reg, "s1", "a.kt", "a\nold\nb\n", "a\nnew\nb\n", FileFs(temp.root))
        assertEquals(LiveEditOutcome.Stale, outcome)
        assertEquals("a\nuser typed\nold\nb\n", buffer.text)
        assertEquals("a\nuser typed\nold\nb\n", buffer.disk)
        assertNull(buffer.savedMark)
    }

    @Test fun `apply keeps the edit in the buffer when the disk write conflicts`() = runBlocking {
        val reg = registry()
        val buffer = FakeBuffer("a\nold\nb\n").also { it.failWrite = true }
        reg.register("s1", "a.kt", buffer)
        val outcome = LiveEditApplier.apply(reg, "s1", "a.kt", "a\nold\nb\n", "a\nnew\nb\n", FileFs(temp.root))
        assertEquals(LiveEditOutcome.AppliedToBuffer(false), outcome)
        assertEquals("a\nnew\nb\n", buffer.text)
        assertEquals("a\nold\nb\n", buffer.disk)
        assertNull(buffer.savedMark)
    }

    @Test fun `apply reports BufferApplyFailed when the buffer refuses the edit`() = runBlocking {
        val reg = registry()
        val buffer = FakeBuffer("a\nold\nb\n").also { it.failReplace = true }
        reg.register("s1", "a.kt", buffer)
        val outcome = LiveEditApplier.apply(reg, "s1", "a.kt", "a\nold\nb\n", "a\nnew\nb\n", FileFs(temp.root))
        assertEquals(LiveEditOutcome.BufferApplyFailed, outcome)
        assertEquals("a\nold\nb\n", buffer.text)
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun `registry keys are session plus normalized path`() {
        val reg = registry()
        val buffer = FakeBuffer("x")
        reg.register("s1", "./a.kt", buffer)
        assertEquals(buffer, reg.get("s1", "a.kt"))
        assertNull(reg.get("s2", "a.kt"))
        assertNull(reg.get("s1", "b.kt"))
        reg.unregister("s1", "a.kt")
        assertNull(reg.get("s1", "a.kt"))
    }
}
