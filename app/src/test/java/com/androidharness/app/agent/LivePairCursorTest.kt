package com.androidharness.app.agent

import com.androidharness.app.core.ToolCallData
import com.androidharness.app.workspace.FileFs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LivePairCursorTest {
    @get:Rule val temp = TemporaryFolder()

    private fun editCall(id: String, path: String, old: String, new: String) =
        ToolCallData(id, "edit_file", buildJsonObject {
            put("path", JsonPrimitive(path))
            put("old_string", JsonPrimitive(old))
            put("new_string", JsonPrimitive(new))
        }.toString())

    @Test fun `edit cursor points at the old_string line`() = runBlocking {
        temp.root.resolve("a.kt").writeText("one\nold1\nold2\nfour\n")
        val draft = LiveCodeTracker().ready(editCall("a", "a.kt", "old1\nold2", "new1"), FileFs(temp.root))!!
        assertEquals(AgentCursor("a.kt", 2, 1), draft.cursor)
    }

    @Test fun `edit cursor column points at the match inside its line`() = runBlocking {
        temp.root.resolve("a.kt").writeText("fun x() { old(); }\n")
        val draft = LiveCodeTracker().ready(editCall("a", "a.kt", "old();", "new();"), FileFs(temp.root))!!
        assertEquals(AgentCursor("a.kt", 1, 11), draft.cursor)
    }

    @Test fun `edit cursor falls back to line one when the anchor is gone`() = runBlocking {
        temp.root.resolve("a.kt").writeText("one\ntwo\n")
        val draft = LiveCodeTracker().ready(editCall("a", "a.kt", "missing", "new"), FileFs(temp.root))!!
        assertEquals(AgentCursor("a.kt", 1, 1), draft.cursor)
    }

    @Test fun `edit cursor prefers the open buffer over disk`() = runBlocking {
        temp.root.resolve("a.kt").writeText("one\ntwo\n")
        val tracker = LiveCodeTracker(bufferText = { if (it == "a.kt") "user\nold1\nold2\n" else null })
        val draft = tracker.ready(editCall("a", "a.kt", "old1\nold2", "new1"), FileFs(temp.root))!!
        assertEquals(AgentCursor("a.kt", 2, 1), draft.cursor)
    }

    @Test fun `patch cursor points at the first hunk new start`() = runBlocking {
        val patch = "--- a/one.kt\n+++ b/one.kt\n@@ -5,2 +5,3 @@\n-old\n+new\n+extra\n context\n"
        val call = ToolCallData("p", "apply_patch", buildJsonObject { put("patch", JsonPrimitive(patch)) }.toString())
        val draft = LiveCodeTracker().ready(call, FileFs(temp.root))!!
        assertEquals(AgentCursor("one.kt", 5, 1), draft.cursor)
    }

    @Test fun `write cursor is the top of the file`() = runBlocking {
        val call = ToolCallData("w", "write_file", """{"path":"new.kt","content":"x\n"}""")
        val draft = LiveCodeTracker().ready(call, FileFs(temp.root))!!
        assertEquals(AgentCursor("new.kt", 1, 1), draft.cursor)
    }

    @Test fun `last explanation sentence takes the final readable line`() {
        assertEquals("Saya tambah tombol Simpan supaya kamu bisa menyimpan.",
            lastExplanationSentence("Baik, saya baca dulu filenya.\nSaya tambah tombol Simpan supaya kamu bisa menyimpan."))
        assertEquals("Saya tambah tombol Simpan supaya kamu bisa menyimpan.",
            lastExplanationSentence("Saya tambah tombol Simpan supaya kamu bisa menyimpan.\n```kotlin\nval x = 1\n```"))
        assertNull(lastExplanationSentence(""))
        assertNull(lastExplanationSentence("{\"path\": \"a.kt\"}"))
    }

    @Test fun `long lines without a short last sentence fall back to canned`() {
        val long = "x".repeat(250)
        assertNull(lastExplanationSentence(long))
        val withTail = long + ". Pendek."
        assertEquals("Pendek.", lastExplanationSentence(withTail))
    }

    @Test fun `canned explanations name the file and the change`() {
        val edit = LiveCodeDraft("a", "edit_file",
            listOf(LiveCodeFile("src/Main.kt", 2, 4, emptyList())), 10)
        assertEquals("Mengganti 4 baris dengan 2 baris di Main.kt", edit.cannedExplanation())
        val write = LiveCodeDraft("w", "write_file",
            listOf(LiveCodeFile("src/New.kt", 3, 0, emptyList())), 10)
        assertEquals("Menulis file New.kt", write.cannedExplanation())
        val patch = LiveCodeDraft("p", "apply_patch",
            listOf(LiveCodeFile("a.kt", 1, 1, emptyList()), LiveCodeFile("b.kt", 1, 1, emptyList())), 10)
        assertEquals("Menerapkan patch ke 2 file", patch.cannedExplanation())
        val multi = LiveCodeDraft("m", "multi_edit",
            listOf(LiveCodeFile("a.kt", 2, 2, emptyList())), 10)
        assertEquals("Menerapkan beberapa perubahan di a.kt", multi.cannedExplanation())
    }
}
