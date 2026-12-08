package com.androidharness.app.sessionmemory

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Part A — one JSONL trace per session: prompts, answers, tool
 * calls and results, file edits, approvals and tokens are recorded
 * and read back; fields and files are capped; only the newest 50
 * sessions are kept; bad ids and corrupt lines never throw.
 */
class SessionTraceRecorderTest {

    private val root: File = Files.createTempDirectory("traces").toFile()
    private val recorder = SessionTraceRecorder.at(root)
    private val sessionId = "123e4567-e89b-12d3-a456-426614174000"

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun user(text: String) = ChatMessage(role = Role.USER, text = text, createdAt = 1000L)
    private fun assistant(text: String, tokens: Int = 0, calls: List<ToolCallData> = emptyList()) =
        ChatMessage(role = Role.ASSISTANT, text = text, outputTokens = tokens, toolCalls = calls, createdAt = 2000L)

    @Test
    fun `prompt and answer round-trip with tokens`() {
        recorder.recordMessage(sessionId, user("fix the crash"))
        recorder.recordMessage(sessionId, assistant("fixed it", tokens = 42))
        val events = recorder.readEvents(sessionId)
        assertEquals(2, events.size)
        assertEquals(SessionTraceRecorder.KIND_PROMPT, events[0].kind)
        assertEquals("fix the crash", events[0].text)
        assertEquals(SessionTraceRecorder.KIND_ANSWER, events[1].kind)
        assertEquals(42, events[1].outputTokens)
    }

    @Test
    fun `tool call and tool result are separate lines`() {
        val call = ToolCallData(id = "c1", name = "read_file", argumentsJson = """{"path":"a.kt"}""")
        recorder.recordMessage(sessionId, assistant("", calls = listOf(call)))
        recorder.recordMessage(sessionId, ChatMessage(role = Role.TOOL, text = "content", toolName = "read_file", toolCallId = "c1", createdAt = 3000L))
        val events = recorder.readEvents(sessionId)
        assertEquals(2, events.size)
        assertEquals(SessionTraceRecorder.KIND_TOOL_CALL, events[0].kind)
        assertEquals("read_file", events[0].tool)
        assertEquals(SessionTraceRecorder.KIND_TOOL_RESULT, events[1].kind)
        assertEquals("read_file", events[1].tool)
        assertTrue(recorder.hasToolActivity(sessionId))
    }

    @Test
    fun `a greeting-only trace has no tool activity`() {
        recorder.recordMessage(sessionId, user("hi"))
        recorder.recordMessage(sessionId, assistant("Hi! How can I help you?"))
        assertFalse(recorder.hasToolActivity(sessionId))
    }

    @Test
    fun `file edit and approval are recorded`() {
        recorder.recordFileEdit(sessionId, "app/Main.kt", 10, 3)
        recorder.recordApproval(sessionId, "plan_approved")
        recorder.recordApproval(sessionId, "tool_denied", "write_file")
        val events = recorder.readEvents(sessionId)
        assertEquals(3, events.size)
        assertEquals(SessionTraceRecorder.KIND_FILE_EDIT, events[0].kind)
        assertEquals("app/Main.kt", events[0].path)
        assertEquals(10L, events[0].added)
        assertEquals(3L, events[0].removed)
        assertEquals("plan_approved", events[1].text)
        assertEquals("tool_denied", events[2].text)
        assertEquals("write_file", events[2].tool)
        assertTrue(recorder.hasToolActivity(sessionId))
    }

    @Test
    fun `empty messages record nothing`() {
        recorder.recordMessage(sessionId, assistant(""))
        assertTrue(recorder.readEvents(sessionId).isEmpty())
        assertFalse(File(root, "$sessionId.jsonl").exists())
    }

    @Test
    fun `long text is capped per field`() {
        recorder.recordMessage(sessionId, user("x".repeat(10_000)))
        val events = recorder.readEvents(sessionId)
        assertEquals(1, events.size)
        assertEquals(SessionTraceRecorder.MAX_TEXT_CHARS, events[0].text.length)
    }

    @Test
    fun `a session id with a path separator records nothing`() {
        recorder.recordMessage("../escape", user("hi"))
        recorder.recordMessage("a/b", user("hi"))
        assertTrue(root.listFiles().orEmpty().none { it.name.endsWith(".jsonl") })
        assertTrue(recorder.readEvents("../escape").isEmpty())
    }

    @Test
    fun `corrupt lines are skipped on read`() {
        val file = File(root, "$sessionId.jsonl").apply { parentFile.mkdirs() }
        recorder.recordMessage(sessionId, user("first"))
        file.appendText("this is not json\n{\"kind\": 1}\n")
        recorder.recordMessage(sessionId, user("second"))
        val events = recorder.readEvents(sessionId)
        assertEquals(listOf("first", "second"), events.map { it.text })
    }

    @Test
    fun `only the newest 50 sessions are kept`() {
        // Pre-create 55 trace files with distinct, increasing mtimes.
        for (i in 0 until 55) {
            File(root, "session-$i.jsonl").apply {
                parentFile.mkdirs()
                writeText("{\"v\":1,\"ts\":1,\"kind\":\"prompt\",\"text\":\"hello $i\"}\n")
                setLastModified(1_000L + i)
            }
        }
        // One new session triggers the prune; the 6 oldest go.
        recorder.recordMessage("session-55", user("hello 55"))
        val kept = root.listFiles { f -> f.name.endsWith(".jsonl") }.orEmpty()
        assertEquals(SessionTraceRecorder.MAX_SESSIONS, kept.size)
        assertTrue(kept.none { it.name == "session-0.jsonl" })
        assertTrue(kept.none { it.name == "session-5.jsonl" })
        assertTrue(kept.any { it.name == "session-6.jsonl" })
        assertTrue(kept.any { it.name == "session-54.jsonl" })
        assertTrue(kept.any { it.name == "session-55.jsonl" })
    }

    @Test
    fun `an oversized file drops its oldest lines`() {
        val big = "y".repeat(SessionTraceRecorder.MAX_TEXT_CHARS)
        for (i in 0 until 200) {
            recorder.recordMessage(sessionId, user("$i $big"))
        }
        val file = File(root, "$sessionId.jsonl")
        assertTrue(file.length() <= SessionTraceRecorder.MAX_FILE_BYTES)
        val events = recorder.readEvents(sessionId)
        assertTrue(events.isNotEmpty())
        // The newest lines survive the trim.
        assertTrue(events.last().text.startsWith("199 "))
    }
}
