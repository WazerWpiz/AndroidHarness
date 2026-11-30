package com.androidharness.app.evolve

import com.androidharness.app.data.ChatModelChoice
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P13 — per-role fallback target lists on [EvolveSettings]: [EvolveSettings.normalized]
 * drops blanks, duplicates and the role's own primary, and caps the list
 * at [EvolveSettings.MAX_FALLBACK_TARGETS]; settings stored before P13
 * (without the new fields) still read, with empty fallback lists.
 */
class EvolveSettingsTest {

    private val root: File = Files.createTempDirectory("evolve-settings").toFile()

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun `normalized drops blanks duplicates and the primary and caps at four`() {
        val settings = EvolveSettings(
            proposerModel = ChatModelChoice("harness", "primary"),
            proposerFallbacks = listOf(
                ChatModelChoice("harness", "primary"), // the primary itself
                ChatModelChoice("", "model"), // blank provider
                ChatModelChoice("harness", ""), // blank model
                ChatModelChoice("harness", "second"),
                ChatModelChoice("harness", "second"), // duplicate
                ChatModelChoice("harness", "third"),
                ChatModelChoice("harness", "fourth"),
                ChatModelChoice("harness", "fifth"),
                ChatModelChoice("harness", "sixth"), // past the cap
            ),
        )
        val normalized = settings.normalized()
        assertEquals(
            listOf(
                ChatModelChoice("harness", "second"),
                ChatModelChoice("harness", "third"),
                ChatModelChoice("harness", "fourth"),
                ChatModelChoice("harness", "fifth"),
            ),
            normalized.proposerFallbacks,
        )
    }

    @Test
    fun `fallbacksFor returns the list for each role`() {
        val settings = EvolveSettings(
            workerFallbacks = listOf(ChatModelChoice("a", "w")),
            proposerFallbacks = listOf(ChatModelChoice("b", "p")),
            criticFallbacks = listOf(ChatModelChoice("c", "c")),
        )
        assertEquals(listOf(ChatModelChoice("a", "w")), settings.fallbacksFor(EvolveRole.WORKER))
        assertEquals(listOf(ChatModelChoice("b", "p")), settings.fallbacksFor(EvolveRole.PROPOSER))
        assertEquals(listOf(ChatModelChoice("c", "c")), settings.fallbacksFor(EvolveRole.CRITIC))
    }

    @Test
    fun `settings stored before P13 read with empty fallback lists`() {
        val file = File(root, "settings.json")
        file.writeText("""{"enabled":true,"maxGenerations":3,"maxCandidates":4}""")
        val loaded = EvolveSettingsStore(file).load()
        assertEquals(true, loaded.enabled)
        assertEquals(emptyList<ChatModelChoice>(), loaded.proposerFallbacks)
        assertEquals(emptyList<ChatModelChoice>(), loaded.workerFallbacks)
        assertEquals(emptyList<ChatModelChoice>(), loaded.criticFallbacks)
    }

    @Test
    fun `fallback lists survive a save and load round trip`() {
        val file = File(root, "settings.json")
        val store = EvolveSettingsStore(file)
        val settings = EvolveSettings(
            proposerModel = ChatModelChoice("harness", "primary"),
            proposerFallbacks = listOf(ChatModelChoice("nvidia", "backup")),
        )
        store.save(settings)
        assertEquals(
            listOf(ChatModelChoice("nvidia", "backup")),
            store.load().proposerFallbacks,
        )
    }

    @Test
    fun `P17 recursion caps clamp into their hard limits`() {
        assertEquals(2, EvolveSettings.DEFAULT.maxRecursiveDepth)
        assertEquals(4, EvolveSettings.DEFAULT.maxSubcallsPerTask)
        val clamped = EvolveSettings(maxRecursiveDepth = 99, maxSubcallsPerTask = 99).normalized()
        assertEquals(2, clamped.maxRecursiveDepth)
        assertEquals(8, clamped.maxSubcallsPerTask)
        val off = EvolveSettings(maxRecursiveDepth = 0, maxSubcallsPerTask = 0).normalized()
        assertEquals(0, off.maxRecursiveDepth)
        assertEquals(0, off.maxSubcallsPerTask)
    }

    @Test
    fun `P17 recursion settings survive a save and load round trip`() {
        val file = File(root, "settings-p17.json")
        val store = EvolveSettingsStore(file)
        store.save(EvolveSettings(maxRecursiveDepth = 1, maxSubcallsPerTask = 2))
        val loaded = store.load()
        assertEquals(1, loaded.maxRecursiveDepth)
        assertEquals(2, loaded.maxSubcallsPerTask)
    }
}
