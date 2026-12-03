package com.androidharness.app.evolve

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P17: the evolution worker's sub-calls — parsing, execution, caps,
 * depth, the compressed system prompt, failure handling and the
 * 429 backoff — plus the three new suite tasks.
 */
class LiveEvaluatorSubcallTest {

    private val root: File = Files.createTempDirectory("live-subcall").toFile()

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    /** No-op delays: the 1-second inter-task pause and retry backoff are real in production, never in tests. */
    private val noDelay: suspend (Long) -> Unit = {}

    @Test
    fun `parseSubcallBlocks reads instruction files and slices and refuses escapes`() {
        val text = """
            ```subcall
            instruction: Count the alpha entries in the first half.
            files:
            - entries.txt:1-100
            - other.txt
            - ../secret.txt
            - /abs.txt
            - bad.txt:50-10
            - bad2.txt:xx-yy
            ```
            ```subcall
            instruction:
            files:
            - x.txt
            ```
        """.trimIndent()
        val parsed = LiveEvaluator.parseSubcallBlocks(text)
        assertEquals(1, parsed.size)
        assertEquals("Count the alpha entries in the first half.", parsed[0].instruction)
        assertEquals(
            listOf(
                LiveEvaluator.SubcallFile("entries.txt", 1, 100),
                LiveEvaluator.SubcallFile("other.txt"),
            ),
            parsed[0].files,
        )
        assertEquals(emptyList<LiveEvaluator.SubcallRequest>(), LiveEvaluator.parseSubcallBlocks("no blocks here"))
    }

    @Test
    fun `parseFileBlocks ignores subcall blocks`() {
        val blocks = LiveEvaluator.parseFileBlocks(
            "```subcall\ninstruction: do it\nfiles:\n- a.txt\n```\n```ok.txt\nfine\n```",
        )
        assertFalse("subcall" in blocks)
        assertEquals("fine\n", blocks["ok.txt"])
    }

    /**
     * A worker that decomposes aggregate-labels: round 1 emits 4
     * sub-calls (one per 50-line chunk); each nested worker counts
     * its slice and writes a partial file; round 2 sums the partials.
     */
    private fun countingWorker(): (String) -> String = { user ->
        when {
            "partial-" in user && "Count the entries" in user -> {
                val counts = linkedMapOf("alpha" to 0, "beta" to 0, "gamma" to 0, "delta" to 0)
                user.lines().forEach { line ->
                    val cat = line.substringBefore(":").trim()
                    if (cat in counts) counts[cat] = counts[cat]!! + 1
                }
                val name = Regex("partial-(\\d+)\\.txt").find(user)?.value ?: "partial-1.txt"
                val body = counts.entries.joinToString("\n") { "${it.key}: ${it.value}" }
                "```$name\n$body\n```"
            }
            "counts.txt was not created" in user -> {
                val totals = linkedMapOf("alpha" to 0, "beta" to 0, "gamma" to 0, "delta" to 0)
                var inPartial = false
                user.lines().forEach { line ->
                    if (line.startsWith("=== partial-")) {
                        inPartial = true
                        return@forEach
                    }
                    if (line.startsWith("===")) {
                        inPartial = false
                        return@forEach
                    }
                    if (inPartial) {
                        val parts = line.split(":").map { it.trim() }
                        if (parts.size == 2 && parts[0] in totals) {
                            totals[parts[0]] = totals[parts[0]]!! + (parts[1].toIntOrNull() ?: 0)
                        }
                    }
                }
                val body = listOf("alpha", "beta", "delta", "gamma").joinToString("\n") { "$it: ${totals[it]}" }
                "```counts.txt\n$body\n```"
            }
            "200 entries" in user -> {
                (1..4).joinToString("\n") { i ->
                    val from = (i - 1) * 50 + 1
                    val to = i * 50
                    "```subcall\ninstruction: Count the entries per category in lines $from-$to of entries.txt and write partial-$i.txt with one line per category.\nfiles:\n- entries.txt:$from-$to\n```"
                }
            }
            else -> ""
        }
    }

    @Test
    fun `a worker that decomposes aggregate-labels into sub-calls passes`() = runBlocking {
        val caller = FakeModelCaller(worker = countingWorker())
        val (report, _) = LiveEvaluator.evaluate(Genome.baseline(), caller, File(root, "w-subcall"), delayFn = noDelay)
        val task = report.tasks.first { it.taskId == "aggregate-labels" }
        assertEquals(TaskStatus.PASS, task.resolvedStatus)
        // 2 root calls + 4 nested calls, 300 tokens each.
        assertEquals(6L * 300L, task.tokens)
    }

    @Test
    fun `sub-calls are capped at four per task`() = runBlocking {
        var nestedCalls = 0
        val caller = FakeModelCaller(workerSystem = { _, user ->
            when {
                "200 entries" in user && "counts.txt was not created" !in user -> {
                    (1..6).joinToString("\n") { i ->
                        "```subcall\ninstruction: Count the entries per category in lines 1-50 of entries.txt and write partial-$i.txt with one line per category.\nfiles:\n- entries.txt:1-50\n```"
                    }
                }
                "Count the entries" in user -> {
                    nestedCalls++
                    "```partial-1.txt\nalpha: 13\nbeta: 12\ngamma: 13\ndelta: 12\n```"
                }
                else -> ""
            }
        })
        val (report, _) = LiveEvaluator.evaluate(Genome.baseline(), caller, File(root, "w-cap"), delayFn = noDelay)
        assertEquals(4, nestedCalls)
        val task = report.tasks.first { it.taskId == "aggregate-labels" }
        assertTrue("cap" in task.trace)
    }

    @Test
    fun `nested sub-calls stop at the max depth`() = runBlocking {
        var nestedCalls = 0
        val caller = FakeModelCaller(workerSystem = { system, user ->
            when {
                "recursion depth" in system -> {
                    // Every nested worker tries to split again.
                    nestedCalls++
                    "```subcall\ninstruction: Count the entries per category in lines 1-50 of entries.txt and write partial-x.txt with one line per category.\nfiles:\n- entries.txt:1-50\n```"
                }
                "200 entries" in user -> {
                    "```subcall\ninstruction: Count the entries per category in lines 1-50 of entries.txt and write partial-x.txt with one line per category.\nfiles:\n- entries.txt:1-50\n```"
                }
                else -> ""
            }
        })
        // The per-task sub-call cap is raised for this test so it
        // cannot mask the depth stop: with the default cap of 4,
        // round 3 would run out of budget and make no nested calls.
        val (report, _) = LiveEvaluator.evaluate(
            Genome.baseline(), caller, File(root, "w-depth"),
            settings = EvolveSettings.DEFAULT.copy(maxSubcallsPerTask = 8),
            delayFn = noDelay,
        )
        // 3 rounds x 2 nested calls (depth 1 and depth 2); the depth-2
        // worker's sub-call is refused, so depth 3 never runs.
        assertEquals(6, nestedCalls)
        val task = report.tasks.first { it.taskId == "aggregate-labels" }
        assertTrue("max recursion depth" in task.trace)
    }

    @Test
    fun `a nested worker gets a compressed system prompt without the genome`() = runBlocking {
        val marker = "MARKER-INSTRUCTION-XYZ-123"
        val genome = Genome.baseline().copy(instructions = listOf(marker))
        val systems = mutableListOf<String>()
        val caller = FakeModelCaller(workerSystem = { system, user ->
            systems += system
            when {
                "200 entries" in user && "counts.txt was not created" !in user ->
                    "```subcall\ninstruction: Count the entries per category in lines 1-50 of entries.txt and write partial-1.txt with one line per category.\nfiles:\n- entries.txt:1-50\n```"
                "Count the entries" in user -> "```partial-1.txt\nalpha: 13\nbeta: 12\ngamma: 13\ndelta: 12\n```"
                else -> ""
            }
        })
        LiveEvaluator.evaluate(genome, caller, File(root, "w-compressed"), delayFn = noDelay)
        val nested = systems.filter { "recursion depth" in it }
        assertTrue(nested.isNotEmpty())
        assertTrue(nested.none { marker in it })
        assertTrue(nested.all { "recursion depth 1 of 2" in it })
        assertTrue(systems.any { marker in it })
    }

    @Test
    fun `a sub-call naming a file outside the task dir is refused`() = runBlocking {
        val escaping = FakeModelCaller(worker = { user ->
            if ("200 entries" in user) {
                "```subcall\ninstruction: Read the secret.\nfiles:\n- ../secret.txt\n```"
            } else ""
        })
        val (report, _) = LiveEvaluator.evaluate(Genome.baseline(), escaping, File(root, "w-escape"), delayFn = noDelay)
        val task = report.tasks.first { it.taskId == "aggregate-labels" }
        assertEquals(TaskStatus.FAIL, task.resolvedStatus)
        assertTrue("no file blocks" in task.detail)
    }

    @Test
    fun `a failed sub-call does not fail the task and a 429 backs off`() = runBlocking {
        val delays = mutableListOf<Long>()
        val delayFn: suspend (Long) -> Unit = { delays += it }
        // The nested call throws a rate-limit error; the harness must
        // back off (never re-fire immediately) and let the parent
        // continue — the task FAILs on merit, never ERRORs on infra.
        val caller = FakeModelCaller(worker = { user ->
            if ("200 entries" in user) {
                "```subcall\ninstruction: Count the entries per category in lines 1-50 of entries.txt and write partial-1.txt with one line per category.\nfiles:\n- entries.txt:1-50\n```"
            } else if ("Count the entries" in user) {
                throw RuntimeException("rate limit: try again in 2 seconds")
            } else ""
        })
        val (report, _) = LiveEvaluator.evaluate(Genome.baseline(), caller, File(root, "w-429"), delayFn = delayFn)
        val task = report.tasks.first { it.taskId == "aggregate-labels" }
        assertEquals(TaskStatus.FAIL, task.resolvedStatus)
        // One backoff per round (3 rounds), each honouring the
        // "try again in 2 seconds" wait plus jitter — never an
        // immediate re-fire.
        assertEquals(3, delays.count { it >= 2_000L })
    }

    /**
     * P17 token budget: one sub-call may name as many files as it likes,
     * but its prompt is capped — files past the budget are named, not
     * pasted, so a nested call cannot ship an unbounded prompt.
     */
    @Test
    fun `one sub-call never receives more than the slice budget`() {
        val files = (1..6).map { i -> "f$i.txt" to "x".repeat(6_000) }
        val (text, readable) = LiveEvaluator.renderSubcallSlices(files)
        assertTrue(readable)
        assertTrue("slice budget reached" in text)
        // 16,000 chars of slices plus headers and markers, never 6 x 6,000.
        assertTrue(text.length <= LiveEvaluator.SUBCALL_PROMPT_MAX_CHARS + 600)
        // Every named file is still accounted for, so the child knows what it did not see.
        (1..6).forEach { i -> assertTrue("f$i.txt" in text) }
    }

    @Test
    fun `a sub-call with no readable file is skipped`() {
        val (text, readable) = LiveEvaluator.renderSubcallSlices(listOf("gone.txt" to null))
        assertFalse(readable)
        assertTrue("(not found)" in text)
        // A zero budget omits everything and reports nothing readable.
        val (none, noneReadable) = LiveEvaluator.renderSubcallSlices(listOf("a.txt" to "body"), budget = 0)
        assertFalse(noneReadable)
        assertTrue("omitted" in none)
    }

    /** A cut slice must say it was cut: a nested worker that cannot tell will answer from partial input. */
    @Test
    fun `a slice past the per-file cap says it was cut`() {
        val dir = File(root, "slice-cut").apply { mkdirs() }
        File(dir, "big.txt").writeText((1..400).joinToString("\n") { "line $it padded so 400 lines exceed the cap" })
        val slice = LiveEvaluator.readSlice(dir, LiveEvaluator.SubcallFile("big.txt", 1, 400))!!
        assertTrue(slice.length <= LiveEvaluator.SUBCALL_SLICE_MAX_CHARS + 120)
        assertTrue("narrow the line range" in slice)
        // A slice that fits is returned untouched.
        val small = LiveEvaluator.readSlice(dir, LiveEvaluator.SubcallFile("big.txt", 1, 5))!!
        assertEquals((1..5).joinToString("\n") { "line $it padded so 400 lines exceed the cap" }, small)
    }

    @Test
    fun `the new tasks pass with a correct worker and the suite is version 4`() = runBlocking {
        assertEquals(4, LiveEvaluator.SUITE_VERSION)
        assertEquals(16, LiveEvaluator.tasks.size)
        assertTrue(LiveEvaluator.holdoutIds().contains("pair-join"))
        // aggregate-labels is only solvable in pieces: its file is
        // longer than the 8,000-char describeFiles cap.
        val dir = File(root, "t1-setup").apply { mkdirs() }
        LiveEvaluator.tasks.first { it.id == "aggregate-labels" }.setup(dir)
        assertTrue(File(dir, "entries.txt").readText().length > 8_000)
        val caller = FakeModelCaller(worker = FakeModelCaller.correctWorker())
        val (report, _) = LiveEvaluator.evaluate(Genome.baseline(), caller, File(root, "w-new"), delayFn = noDelay)
        listOf("aggregate-labels", "pair-join", "small-aggregate").forEach { id ->
            assertEquals(id, TaskStatus.PASS, report.tasks.first { it.taskId == id }.resolvedStatus)
        }
        assertEquals(1.0, report.successRate, 0.0)
    }
}
