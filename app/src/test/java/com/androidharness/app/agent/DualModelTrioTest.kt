package com.androidharness.app.agent

import com.androidharness.app.core.Role
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DualModelTrioTest {
    private val writerDrafts = listOf(
        DualModelDraft("a.kt", "fun a() {}"),
        DualModelDraft("b.kt", "fun b() {}"),
    )

    @Test fun `critic OK keeps the writer drafts`() {
        assertEquals(DualModelCriticOutcome.Approved,
            DualModelDecisions.decideCriticOutcome(Result.success("OK"), writerDrafts))
        assertEquals(DualModelCriticOutcome.Approved,
            DualModelDecisions.decideCriticOutcome(Result.success("Oke, sudah benar."), writerDrafts))
    }

    @Test fun `critic corrected drafts replace by path and keep the rest`() {
        val outcome = DualModelDecisions.decideCriticOutcome(Result.success(
            "File: a.kt\n```kotlin\nfun aFixed() {}\n```"), writerDrafts)
        assertEquals(DualModelCriticOutcome.Corrected(listOf(
            DualModelDraft("a.kt", "fun aFixed() {}"),
            DualModelDraft("b.kt", "fun b() {}"),
        )), outcome)
    }

    @Test fun `critic cannot add a file the writer never drafted`() {
        val outcome = DualModelDecisions.decideCriticOutcome(Result.success(
            "File: c.kt\n```kotlin\nfun c() {}\n```"), writerDrafts)
        // The new path is dropped: the Critic reviews drafts, it cannot
        // invent a target file the Writer never wrote, so the Writer's
        // drafts stand unchanged.
        assertEquals(DualModelCriticOutcome.Corrected(writerDrafts), outcome)
    }

    @Test fun `critic correction keeps corrected writer paths and drops a new path in the same reply`() {
        val outcome = DualModelDecisions.decideCriticOutcome(Result.success(
            "File: a.kt\n```kotlin\nfun aFixed() {}\n```\nFile: c.kt\n```kotlin\nfun c() {}\n```"), writerDrafts)
        assertEquals(DualModelCriticOutcome.Corrected(listOf(
            DualModelDraft("a.kt", "fun aFixed() {}"),
            DualModelDraft("b.kt", "fun b() {}"),
        )), outcome)
    }

    @Test fun `critic failure, refusal and prose without drafts are unusable`() {
        assertEquals(DualModelCriticOutcome.Unusable,
            DualModelDecisions.decideCriticOutcome(Result.failure(IllegalStateException("down")), writerDrafts))
        assertEquals(DualModelCriticOutcome.Unusable,
            DualModelDecisions.decideCriticOutcome(Result.success("Maaf, saya tidak bisa."), writerDrafts))
        assertEquals(DualModelCriticOutcome.Unusable,
            DualModelDecisions.decideCriticOutcome(
                Result.success("The draft looks mostly fine, but check the imports."), writerDrafts))
        assertEquals(DualModelCriticOutcome.Unusable,
            DualModelDecisions.decideCriticOutcome(Result.success("   "), writerDrafts))
    }

    @Test fun `mergeDrafts replaces same path, drops new paths, keeps order`() {
        val merged = DualModelDecisions.mergeDrafts(writerDrafts, listOf(
            DualModelDraft("b.kt", "fun bFixed() {}"),
            DualModelDraft("c.kt", "fun c() {}"),
        ))
        assertEquals(listOf(
            DualModelDraft("a.kt", "fun a() {}"),
            DualModelDraft("b.kt", "fun bFixed() {}"),
        ), merged)
    }

    @Test fun `mergeDrafts with only new paths returns the writer drafts unchanged`() {
        val merged = DualModelDecisions.mergeDrafts(writerDrafts, listOf(
            DualModelDraft("c.kt", "fun c() {}"),
        ))
        assertEquals(writerDrafts, merged)
    }

    @Test fun `critic run keeps original drafts on approved and unusable, corrected on fix`() = runBlocking {
        val ok = DualModelChain.runCritic("sys", emptyList(), writerDrafts) { _, _ -> Result.success("OK") }
        assertEquals(DualModelCriticOutcome.Approved, ok.outcome)
        assertEquals(writerDrafts, ok.drafts)
        val bad = DualModelChain.runCritic("sys", emptyList(), writerDrafts) { _, _ ->
            Result.failure(IllegalStateException("down"))
        }
        assertEquals(DualModelCriticOutcome.Unusable, bad.outcome)
        assertEquals(writerDrafts, bad.drafts)
        val fixed = DualModelChain.runCritic("sys", emptyList(), writerDrafts) { _, _ ->
            Result.success("File: a.kt\n```kotlin\nfun aFixed() {}\n```")
        }
        assertTrue(fixed.outcome is DualModelCriticOutcome.Corrected)
        assertEquals(listOf(DualModelDraft("a.kt", "fun aFixed() {}"), DualModelDraft("b.kt", "fun b() {}")), fixed.drafts)
    }

    @Test fun `critic messages carry the request, the draft and the file on disk`() {
        val messages = DualModelPrompts.criticMessages("Add a button", writerDrafts,
            mapOf("a.kt" to "fun aOld() {}"))
        assertEquals(1, messages.size)
        assertEquals(Role.USER, messages[0].role)
        val text = messages[0].text
        assertTrue(text.contains("Add a button"))
        assertTrue(text.contains("a.kt") && text.contains("fun a() {}"))
        assertTrue(text.contains("fun aOld() {}"))
        val system = DualModelPrompts.criticSystem()
        assertTrue(system.contains("OK"))
        assertTrue(system.contains("File: <workspace-relative path>"))
    }
}
