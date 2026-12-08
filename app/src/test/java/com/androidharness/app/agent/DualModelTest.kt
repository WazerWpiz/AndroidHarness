package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.HarnessProvider
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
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
        // Unparseable is now only a fenced block that does not parse, or long
        // prose: short prose without a block is NoFile (prose fallback).
        assertEquals(DualModelWriterOutcome.Unparseable,
            DualModelDecisions.decideWriterOutcome(Result.success("```kotlin\nfun orphan() {}\n```")))
        assertEquals(DualModelWriterOutcome.Failed("boom"),
            DualModelDecisions.decideWriterOutcome(Result.failure(IllegalStateException("boom"))))
        assertTrue(DualModelDecisions.decideWriterOutcome(Result.success("   ")) is DualModelWriterOutcome.Failed)
    }

    @Test fun `draft over the cap is discarded whole, never truncated`() {
        val big = "x".repeat(DualModelDraftParser.MAX_CONTENT_CHARS + 1)
        assertTrue(DualModelDraftParser.parse("File: a.kt\n```kotlin\n$big\n```").isEmpty())
        // Exactly at the cap still parses, in full.
        val atCap = "x".repeat(DualModelDraftParser.MAX_CONTENT_CHARS)
        assertEquals(listOf(DualModelDraft("a.kt", atCap)),
            DualModelDraftParser.parse("File: a.kt\n```kotlin\n$atCap\n```"))
    }

    @Test fun `one oversized draft poisons the whole reply, good drafts are not kept silently`() {
        val big = "x".repeat(DualModelDraftParser.MAX_CONTENT_CHARS + 1)
        val text = "File: a.kt\n```kotlin\none\n```\nFile: b.kt\n```kotlin\n$big\n```"
        assertTrue(DualModelDraftParser.parse(text).isEmpty())
        assertEquals(DualModelWriterOutcome.Unparseable,
            DualModelDecisions.decideWriterOutcome(Result.success(text)))
    }

    @Test fun `oversized draft yields Unparseable, not a truncated draft`() {
        val big = "x".repeat(DualModelDraftParser.MAX_CONTENT_CHARS + 1)
        assertEquals(DualModelWriterOutcome.Unparseable,
            DualModelDecisions.decideWriterOutcome(Result.success(
                "File: a.kt\n```kotlin\n$big\n```")))
    }

    @Test fun `oversized draft carries a too-large warning naming the path and size`() {
        val big = "x".repeat(DualModelDraftParser.MAX_CONTENT_CHARS + 1)
        val warning = DualModelDraftParser.oversizedWarning(
            "File: a.kt\n```kotlin\n$big\n```")
        assertNotNull(warning)
        assertTrue(warning!!.contains("a.kt"))
        assertTrue(warning.contains("100001"))
        assertTrue(warning.contains("100000"))
        assertTrue(warning.contains("draft discarded"))
        assertTrue(warning.contains("not truncated"))
        // A normal reply carries no warning.
        assertNull(DualModelDraftParser.oversizedWarning("File: a.kt\n```kotlin\none\n```"))
    }

    @Test fun `writer retry on oversized draft ends unparseable with the too-large warning first`() = runBlocking {
        var calls = 0
        val big = "x".repeat(DualModelDraftParser.MAX_CONTENT_CHARS + 1)
        val run = DualModelChain.runWriterWithRetry("sys", emptyList()) { _, _ ->
            calls++
            Result.success("File: a.kt\n```kotlin\n$big\n```")
        }
        assertEquals(2, calls)
        assertEquals(DualModelWriterOutcome.Unparseable, run.outcome)
        assertTrue(run.rawText.startsWith("[draft too large:"))
        assertTrue(run.rawText.contains("a.kt"))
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

    @Test fun `writer retry runs once on unparseable, then uses the retry draft`() = runBlocking {
        var calls = 0
        val run = DualModelChain.runWriterWithRetry("sys",
            listOf(ChatMessage(role = Role.USER, text = "hi"))) { _, _ ->
            calls++
            if (calls == 1) Result.success("```kotlin\nfun orphan() {}\n```")
            else Result.success("File: a.kt\n```kotlin\none\n```")
        }
        assertEquals(2, calls)
        assertEquals(DualModelWriterOutcome.Drafts(listOf(DualModelDraft("a.kt", "one"))), run.outcome)
        assertTrue(run.rawText.contains("one"))
    }

    @Test fun `writer retry stops after one retry and reports unparseable`() = runBlocking {
        var calls = 0
        val run = DualModelChain.runWriterWithRetry("sys", emptyList()) { _, _ ->
            calls++
            Result.success("```kotlin\nfun orphan() {}\n```")
        }
        assertEquals(2, calls)
        assertEquals(DualModelWriterOutcome.Unparseable, run.outcome)
    }

    @Test fun `writer refusal is not retried`() = runBlocking {
        var calls = 0
        val run = DualModelChain.runWriterWithRetry("sys", emptyList()) { _, _ ->
            calls++
            Result.success("Maaf, saya tidak bisa.")
        }
        assertEquals(1, calls)
        assertEquals(DualModelWriterOutcome.Refused, run.outcome)
    }

    @Test fun `NO_FILE variants map to the NoFile outcome`() {
        assertEquals(DualModelWriterOutcome.NoFile,
            DualModelDecisions.decideWriterOutcome(Result.success("NO_FILE")))
        assertEquals(DualModelWriterOutcome.NoFile,
            DualModelDecisions.decideWriterOutcome(Result.success("no_file.")))
        assertEquals(DualModelWriterOutcome.NoFile,
            DualModelDecisions.decideWriterOutcome(Result.success("  No_File\n")))
        // Anything longer than the exact line is not the exact-line NO_FILE,
        // but short prose is NoFile through the prose fallback, not
        // Unparseable; only long prose stays Unparseable. A draft stays Drafts.
        assertEquals(DualModelWriterOutcome.NoFile,
            DualModelDecisions.decideWriterOutcome(Result.success("NO_FILE, here is why.")))
        assertEquals(DualModelWriterOutcome.Unparseable,
            DualModelDecisions.decideWriterOutcome(Result.success("NO_FILE, here is why. " + "x".repeat(500))))
        assertEquals(DualModelWriterOutcome.Drafts(listOf(DualModelDraft("a.kt", "one"))),
            DualModelDecisions.decideWriterOutcome(Result.success("NO_FILE\nFile: a.kt\n```kotlin\none\n```")))
    }

    @Test fun `short prose without a code block or File line is NoFile, the two real phone cases`() {
        // Real Writer replies from Kazaya's phone (2026-12-07): both used to
        // fall to Unparseable + raw dump; both are now NoFile.
        assertEquals(DualModelWriterOutcome.NoFile,
            DualModelDecisions.decideWriterOutcome(Result.success("Saya adalah model AI dari freeapillm.com")))
        assertEquals(DualModelWriterOutcome.NoFile,
            DualModelDecisions.decideWriterOutcome(Result.success("Hi! How can I help you? 😊")))
        assertEquals(DualModelWriterOutcome.NoFile,
            DualModelDecisions.decideWriterOutcome(Result.success("Here is a plan with no code at all.")))
        // Boundary: 499 chars of prose is NoFile, 500 chars stays Unparseable.
        assertEquals(DualModelWriterOutcome.NoFile,
            DualModelDecisions.decideWriterOutcome(Result.success("x".repeat(499))))
        assertEquals(DualModelWriterOutcome.Unparseable,
            DualModelDecisions.decideWriterOutcome(Result.success("x".repeat(500))))
        assertEquals(DualModelWriterOutcome.Unparseable,
            DualModelDecisions.decideWriterOutcome(Result.success("This is a long explanation. ".repeat(20))))
        // A File: or Path: line with no block is a failed draft attempt, not prose.
        assertEquals(DualModelWriterOutcome.Unparseable,
            DualModelDecisions.decideWriterOutcome(Result.success("File: a.kt")))
        assertEquals(DualModelWriterOutcome.Unparseable,
            DualModelDecisions.decideWriterOutcome(Result.success("Path: a.kt")))
        // A fenced block that does not parse stays Unparseable.
        assertEquals(DualModelWriterOutcome.Unparseable,
            DualModelDecisions.decideWriterOutcome(Result.success("```kotlin\nfun orphan() {}\n```")))
        // The fallback never swallows a real draft, a refusal, or exact NO_FILE.
        assertEquals(DualModelWriterOutcome.Drafts(listOf(DualModelDraft("a.kt", "one"))),
            DualModelDecisions.decideWriterOutcome(Result.success("File: a.kt\n```kotlin\none\n```")))
        assertEquals(DualModelWriterOutcome.Refused,
            DualModelDecisions.decideWriterOutcome(Result.success("Maaf, saya tidak bisa.")))
        assertEquals(DualModelWriterOutcome.NoFile,
            DualModelDecisions.decideWriterOutcome(Result.success("NO_FILE")))
    }

    @Test fun `prose NoFile is not retried`() = runBlocking {
        var calls = 0
        val run = DualModelChain.runWriterWithRetry("sys", emptyList()) { _, _ ->
            calls++
            Result.success("Hi! How can I help you? 😊")
        }
        assertEquals(1, calls)
        assertEquals(DualModelWriterOutcome.NoFile, run.outcome)
    }

    @Test fun `NO_FILE is not retried`() = runBlocking {
        var calls = 0
        val run = DualModelChain.runWriterWithRetry("sys", emptyList()) { _, _ ->
            calls++
            Result.success("NO_FILE")
        }
        assertEquals(1, calls)
        assertEquals(DualModelWriterOutcome.NoFile, run.outcome)
    }

    @Test fun `retry returning NO_FILE after unparseable ends as NoFile`() = runBlocking {
        var calls = 0
        val run = DualModelChain.runWriterWithRetry("sys", emptyList()) { _, _ ->
            calls++
            if (calls == 1) Result.success("```kotlin\nfun orphan() {}\n```")
            else Result.success("NO_FILE")
        }
        assertEquals(2, calls)
        assertEquals(DualModelWriterOutcome.NoFile, run.outcome)
    }

    @Test fun `writer system prompt offers the NO_FILE escape`() {
        val prompt = DualModelPrompts.writerSystem()
        assertTrue(prompt.contains("NO_FILE"))
        assertTrue(prompt.contains("greeting"))
    }

    @Test fun `writer retry system offers the NO_FILE escape`() {
        val prompt = DualModelPrompts.writerRetrySystem("some prose without code")
        assertTrue(prompt.contains("NO_FILE"))
    }

    @Test fun `a normal file request still yields drafts for the full chain`() {
        assertEquals(
            DualModelWriterOutcome.Drafts(listOf(DualModelDraft("a.kt", "one"))),
            DualModelDecisions.decideWriterOutcome(Result.success(
                "File: a.kt\n```kotlin\none\n```")))
    }

    @Test fun `writer retry system reminds the format and shows the failed output`() {
        val prompt = DualModelPrompts.writerRetrySystem("some prose without code")
        assertTrue(prompt.contains("File: <workspace-relative path>"))
        assertTrue(prompt.contains("some prose without code"))
    }

    @Test fun `role resolver picks the slot, falls back to active, and reports a missing key`() {
        val active = ProviderConfig("active", "Active", ProviderType.OPENAI_COMPAT, "https://example.test", "active-model")
        val writer = ProviderConfig("w", "Writer", ProviderType.OPENAI_COMPAT, "https://example.test", "writer-model")
        val providers = listOf(active, writer)
        val resolved = DualRoleResolver.resolve("w", "writer-model", providers, active, null) { "secret" }
        assertEquals(DualRoleResolution.Resolved(DualRoleChoice(writer, "writer-model", "secret")), resolved)
        // An unknown slot provider falls back to the active provider.
        val fallback = DualRoleResolver.resolve("gone", null, providers, active, null) { "secret" }
        assertEquals(DualRoleResolution.Resolved(DualRoleChoice(active, "active-model", "secret")), fallback)
        // A blank key is reported with the provider name.
        val noKey = DualRoleResolver.resolve("w", null, providers, active, null) { null }
        assertEquals(DualRoleResolution.NoKey("Writer"), noKey)
        // No provider anywhere.
        assertEquals(DualRoleResolution.NoProvider,
            DualRoleResolver.resolve(null, null, emptyList(), null, null) { null })
    }

    @Test fun `role resolver uses the harness key for the harness provider`() {
        val harness = ProviderConfig(HarnessProvider.ID, "Harness", ProviderType.OPENAI_COMPAT, "https://example.test", "hm")
        val resolved = DualRoleResolver.resolve(HarnessProvider.ID, null, listOf(harness), null, "harness-key") { null }
        assertEquals(DualRoleResolution.Resolved(DualRoleChoice(harness, "hm", "harness-key")), resolved)
    }

    @Test fun `editor tools check only refuses a positively tool-less model`() {
        assertTrue(DualRoleResolver.editorToolsSupported(null))
        assertTrue(DualRoleResolver.editorToolsSupported(true))
        assertFalse(DualRoleResolver.editorToolsSupported(false))
    }

    @Test fun `visible draft text shows the header and every file, raw output is bounded`() {
        val text = DualModelPrompts.writerDraftVisibleText("Draft Penulis (free):",
            listOf(DualModelDraft("a.kt", "fun a() {}"), DualModelDraft("b.kt", "fun b() {}")))
        assertTrue(text.startsWith("Draft Penulis (free):"))
        assertTrue(text.contains("File: a.kt") && text.contains("fun a() {}"))
        assertTrue(text.contains("File: b.kt") && text.contains("fun b() {}"))
        val raw = DualModelPrompts.writerRawVisibleText("Header:", "x".repeat(10_000))
        assertTrue(raw.startsWith("Header:"))
        assertTrue(raw.length <= "Header:".length + 2 + DualModelChain.MAX_VISIBLE_RAW_CHARS)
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
