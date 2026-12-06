package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.StreamEvent
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DualModelTest {
    @Test fun `File line plus fenced block parses to one draft`() {
        val drafts = DualModelDraftParser.parse(
            "File: app/src/main/java/com/example/Foo.kt\n```kotlin\npackage com.example\n```"
        )
        assertEquals(listOf(DualModelDraft("app/src/main/java/com/example/Foo.kt", "package com.example")), drafts)
    }

    @Test fun `path in the fence info string is accepted`() {
        val drafts = DualModelDraftParser.parse(
            "```kotlin app/src/main/java/com/example/Bar.kt\nfun bar() {}\n```"
        )
        assertEquals(listOf(DualModelDraft("app/src/main/java/com/example/Bar.kt", "fun bar() {}")), drafts)
    }

    @Test fun `leading path comment inside the block is stripped from content`() {
        val drafts = DualModelDraftParser.parse(
            "```kotlin\n// path: src/Baz.kt\nfun baz() {}\n```"
        )
        assertEquals(listOf(DualModelDraft("src/Baz.kt", "fun baz() {}")), drafts)
    }

    @Test fun `multiple files parse in order`() {
        val drafts = DualModelDraftParser.parse(
            "File: a.kt\n```kotlin\none\n```\nFile: b.kt\n```kotlin\ntwo\n```"
        )
        assertEquals(listOf(DualModelDraft("a.kt", "one"), DualModelDraft("b.kt", "two")), drafts)
    }

    @Test fun `block without any path is skipped`() {
        assertTrue(DualModelDraftParser.parse("```kotlin\nfun orphan() {}\n```").isEmpty())
        assertTrue(DualModelDraftParser.parse("Just some prose, no code at all.").isEmpty())
    }

    @Test fun `absolute and parent paths are rejected`() {
        assertNull(DualModelDraftParser.cleanPath("/etc/passwd"))
        assertNull(DualModelDraftParser.cleanPath("../escape.kt"))
        assertNull(DualModelDraftParser.cleanPath("a/../../b.kt"))
        assertEquals("a/b.kt", DualModelDraftParser.cleanPath("./a/b.kt"))
        assertEquals("a.kt", DualModelDraftParser.cleanPath("`a.kt`"))
    }

    @Test fun `duplicate paths keep the first draft only`() {
        val drafts = DualModelDraftParser.parse(
            "File: a.kt\n```kotlin\nfirst\n```\nFile: a.kt\n```kotlin\nsecond\n```"
        )
        assertEquals(listOf(DualModelDraft("a.kt", "first")), drafts)
    }

    @Test fun `english and indonesian refusals are recognised, code is not`() {
        assertTrue(DualModelRefusal.looksLikeRefusal("I'm sorry, I can't help with that."))
        assertTrue(DualModelRefusal.looksLikeRefusal("Maaf, saya tidak bisa membantu dengan itu."))
        assertTrue(DualModelRefusal.looksLikeRefusal("As an AI language model, I cannot write that file."))
        assertFalse(DualModelRefusal.looksLikeRefusal("```kotlin\nfun ok() {}\n```"))
        assertFalse(DualModelRefusal.looksLikeRefusal("Here is the file you asked for, no apology needed."))
        assertFalse(DualModelRefusal.looksLikeRefusal("Maaf ".repeat(300)))
    }

    @Test fun `writer outcome routes drafts, refusal, unparseable and failure`() {
        val drafts = DualModelDecisions.decideWriterOutcome(Result.success(
            "File: a.kt\n```kotlin\none\n```"))
        assertEquals(DualModelWriterOutcome.Drafts(listOf(DualModelDraft("a.kt", "one"))), drafts)
        assertEquals(DualModelWriterOutcome.Refused,
            DualModelDecisions.decideWriterOutcome(Result.success("Maaf, saya tidak bisa.")))
        assertEquals(DualModelWriterOutcome.Unparseable,
            DualModelDecisions.decideWriterOutcome(Result.success("Here is a plan with no code at all.")))
        assertEquals(DualModelWriterOutcome.Failed("boom"),
            DualModelDecisions.decideWriterOutcome(Result.failure(IllegalStateException("boom"))))
        assertTrue(DualModelDecisions.decideWriterOutcome(Result.success("   ")) is DualModelWriterOutcome.Failed)
    }

    @Test fun `shortName drops the provider prefix`() {
        assertEquals("free", DualModelDecisions.shortName("kilo-auto/free"))
        assertEquals("gpt-4o", DualModelDecisions.shortName("gpt-4o"))
    }

    @Test fun `writer messages keep only recent user and assistant turns, bounded`() {
        val history = (1..8).map {
            ChatMessage(role = if (it % 2 == 0) Role.ASSISTANT else Role.USER, text = "m$it")
        } + ChatMessage(role = Role.SYSTEM, text = "system note") +
            ChatMessage(role = Role.USER, text = "x".repeat(2000))
        val messages = DualModelPrompts.writerMessages("Do it", history)
        assertEquals(7, messages.size)
        assertEquals(Role.USER, messages.last().role)
        assertEquals("Do it", messages.last().text)
        assertTrue(messages.dropLast(1).none { it.role == Role.SYSTEM })
        assertTrue(messages.all { it.text.length <= 800 })
    }

    @Test fun `editor instruction names the file and tells the editor to read first`() {
        val text = DualModelPrompts.editorInstruction("Add a button",
            listOf(DualModelDraft("a.kt", "fun a() {}")), "WriterX")
        assertTrue(text.contains("a.kt"))
        assertTrue(text.contains("fun a() {}"))
        assertTrue(text.contains("read_file"))
        assertTrue(text.contains("WriterX"))
        assertTrue(text.contains("Add a button"))
    }

    @Test fun `writer collects text deltas and throws on provider failure`() = runBlocking {
        val config = ProviderConfig("p", "P", com.androidharness.app.llm.ProviderType.OPENAI_COMPAT, "https://example.test", "m")
        val ok = DualModelWriter.complete(config, "k", "sys",
            listOf(ChatMessage(role = Role.USER, text = "hi"))) { _, _, _, _, _ ->
            flowOf(StreamEvent.TextDelta("hel"), StreamEvent.TextDelta("lo"))
        }
        assertEquals("hello", ok)
        try {
            DualModelWriter.complete(config, "k", "sys",
                listOf(ChatMessage(role = Role.USER, text = "hi"))) { _, _, _, _, _ ->
                flowOf(StreamEvent.Failure("quota hit", 429))
            }
            fail("expected failure")
        } catch (e: IllegalStateException) {
            assertEquals("quota hit", e.message)
        }
    }
}
