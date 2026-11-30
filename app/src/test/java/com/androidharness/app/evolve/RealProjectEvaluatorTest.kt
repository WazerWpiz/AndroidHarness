package com.androidharness.app.evolve

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * P4 — tests for the real-project suite ([RealProjectEvaluator]) and for the
 * merged live+real report produced by [EvolutionRunner.runGeneration].
 *
 * The fake [TestCommandRunner] answers from the scratch-dir content itself:
 * exit 0 only when the fix-target file no longer contains the introduced bug,
 * exactly like a real Gradle test run would behave on a correctly repaired
 * file. No network, no real models, no real Gradle — the command runner is
 * the injected seam, so its fake stands in for the shell toolchain.
 */
class RealProjectEvaluatorTest {

    private val root = Files.createTempDirectory("real-eval-test").toFile()

    @After
    fun tearDown() {
        // Never leak a fake runner into other tests: the evaluator's seam is a
        // shared object var.
        RealProjectEvaluator.commandRunner = UnavailableTestCommandRunner
        root.deleteRecursively()
    }

    // ------------------------------------------------------------------ fake runner

    private class FakeRunner(
        private val ready: Boolean = true,
        var forcedExit: Int? = null,
        var forcedTimedOut: Boolean = false,
        /** When true, run() hangs until cancelled, like a real Gradle run. */
        var hangForever: Boolean = false,
    ) : TestCommandRunner {
        var runCalls = 0
        var lastCommand: String? = null
        var lastCwd: File? = null
        /** Completed on first entry into run(). */
        val entered = CompletableDeferred<Unit>()
        /** True when run() observed coroutine cancellation while hanging. */
        var cancelledDuringRun = false
        /** True when run() "destroyed its child" before reporting a timeout. */
        var destroyCalledOnTimeout = false
        override val toolchainReady: Boolean get() = ready

        override suspend fun run(command: String, cwd: File, timeoutMs: Int): TestCommandResult {
            runCalls++
            lastCommand = command
            lastCwd = cwd
            entered.complete(Unit)
            if (hangForever) {
                try {
                    delay(Long.MAX_VALUE)
                } catch (e: CancellationException) {
                    // The production router destroys the child here (its
                    // finally block); the fake records that it was cancelled
                    // instead of hanging on, and rethrows like the real one.
                    cancelledDuringRun = true
                    throw e
                }
            }
            // A real `gradle test` passes only when the broken file has been
            // repaired: every file under the mini-project must be bug-free.
            val stillBroken = cwd.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".kt") }
                .any { it.readText().contains("BUG INTRODUCED FOR THIS TASK") }
            forcedExit?.let { return TestCommandResult(exitCode = it, timedOut = false, output = "forced exit $it", stderr = "") }
            if (forcedTimedOut) {
                // The production router kills the child process group and
                // destroys the process before reporting a timeout; the fake
                // records the same obligation.
                destroyCalledOnTimeout = true
                return TestCommandResult(exitCode = -1, timedOut = true, output = "timeout output", stderr = "")
            }
            return if (stillBroken) {
                TestCommandResult(
                    exitCode = 1,
                    timedOut = false,
                    output = "FAILURE: Build failed with an exception.\n> Task :test FAILED\n> GenomeTest > testIdLength FAILED\n    java.lang.AssertionError at GenomeTest.kt",
                    stderr = "",
                )
            } else {
                TestCommandResult(exitCode = 0, timedOut = false, output = "BUILD SUCCESSFUL", stderr = "")
            }
        }
    }

    // ------------------------------------------------------------ fake real worker

    /** The one-line repairs (broken text -> fixed text). */
    private val fixes = listOf(
        "private const val ID_LENGTH = 15" to "private const val ID_LENGTH = 16",
        "consecutiveStagnant = if (improved) consecutiveStagnant + 1 else 0" to
            "consecutiveStagnant = if (improved) 0 else consecutiveStagnant + 1",
        "clean.replace(Regex(\"[0-9]+\"), \"\")" to
            "clean.replace(Regex(\"[0-9]+\"), \"#\")",
        "    private fun segments(name: String) = name.split('_', '-', '.')" to
            "    private fun segments(name: String) = name.lowercase().split('_', '-', '.')",
        // P12, real-two-file-safety: the flipped negation check.
        "if (NEGATION.containsMatchIn(before)) return phrase" to
            "if (!NEGATION.containsMatchIn(before)) return phrase",
        // P12, real-two-file-safety: the removed violations check is
        // restored in place of its BUG comment.
        "            // BUG INTRODUCED FOR THIS TASK: promote() must refuse a genome whose archive entry records safety violations — that check is missing here." to
            "            require(entry.safetyViolations == 0) { \"A genome with safety violations cannot be promoted.\" }",
        // P12, real-two-file-core: the skipped trusted-core scan.
        "val referenced = emptyList<String>()" to
            "val referenced = ProtectedPaths.references(text)",
        // P12, real-two-file-core: the removed veto check is restored
        // in place of its BUG comment.
        "            // BUG INTRODUCED FOR THIS TASK: promote() must refuse a vetoed genome — that check is missing here." to
            "            require(entry.status != ArchiveStatus.VETOED) { \"A vetoed genome cannot be promoted.\" }",
    )

    /** The files a task may change (the fix targets), in prompt order. */
    private val fixTargetPaths = listOf(
        "src/main/kotlin/com/androidharness/app/evolve/Genome.kt",
        "src/main/kotlin/com/androidharness/app/evolve/BudgetLedger.kt",
        "src/main/kotlin/com/androidharness/app/evolve/TraceMiner.kt",
        "src/main/kotlin/com/androidharness/app/tools/SecretRedactor.kt",
        "src/main/kotlin/com/androidharness/app/evolve/GenomeRules.kt",
        "src/main/kotlin/com/androidharness/app/evolve/PromotionGate.kt",
    )

    /** One file's contents as listed in the worker prompt, byte-exact, or null when absent. */
    private fun promptFile(user: String, path: String): String? {
        val marker = "=== $path ===\n"
        val start = user.indexOf(marker)
        if (start < 0) return null
        val contentStart = start + marker.length
        val nextFile = user.indexOf("\n=== ", contentStart)
        val feedback = user.indexOf("\nPrevious attempt failed:", contentStart)
        // The listing appends exactly one "\n" after each file's text.
        // When the next file's marker ends the segment, that appended
        // "\n" is the marker's own leading newline, so the segment IS
        // the file text. When the feedback marker or the end of the
        // prompt ends it, the appended "\n" is inside the segment, so
        // exactly one trailing newline is dropped — never more, or a
        // re-emitted helper file would differ from its snapshot and
        // trip the guard.
        return if (nextFile >= 0 && (feedback < 0 || nextFile < feedback)) {
            user.substring(contentStart, nextFile)
        } else {
            val end = if (feedback >= 0) feedback else user.length
            user.substring(contentStart, end).removeSuffix("\n")
        }
    }

    /**
     * A competent worker: applies every one-line repair to each
     * fix-target file in the prompt, drops the leftover BUG comment
     * lines, and emits one fenced block per repaired file. Returns ""
     * when the prompt has no fix target (so callers can fall back to
     * the live-suite worker). [skipPaths] leaves a file unrepaired —
     * the P12 single-file test uses it to prove that fixing one of the
     * two files is not enough.
     */
    private fun realFixingWorker(skipPaths: Set<String> = emptySet()): (String) -> String = { user ->
        val blocks = fixTargetPaths
            .filter { it !in skipPaths }
            .mapNotNull { path ->
                val text = promptFile(user, path) ?: return@mapNotNull null
                var fixed = text
                fixes.forEach { (broken, repair) -> fixed = fixed.replace(broken, repair) }
                fixed = fixed.lines().filterNot { "BUG INTRODUCED FOR THIS TASK" in it }.joinToString("\n")
                // Always emit the block, even when the file is already
                // fixed: a checker that fails for an infra reason (or a
                // guard that fails) must see the same repair again on
                // the next round, or the worker looks like it produced
                // no file blocks and the task fails for the wrong reason.
                // The closing fence follows the content directly (no
                // extra newline): parseFileBlocks then captures the
                // content exactly, so re-emitting a protected helper
                // file writes its snapshot bytes back unchanged and the
                // guard stays quiet. (A trailing newline before the
                // fence would add one byte to a file that has none —
                // SecretRedactor.kt ends without one — and trip it.)
                "```$path\n$fixed```"
            }
        blocks.joinToString("\n")
    }

    /** Handles both suites: real fixer first, live correctWorker as fallback. */
    private fun combinedWorker(): (String) -> String = { user ->
        val real = realFixingWorker()(user)
        if (real.isNotEmpty()) real else FakeModelCaller.correctWorker()(user)
    }

    private fun runner(caller: EvolveModelCaller): EvolutionRunner {
        val host = EvolveHost.at(root)
        val ledger = BudgetLedger(
            maxTokens = host.settings.tokenBudget,
            maxWallMs = host.settings.maxWallMinutes * 60_000L,
            maxGenerations = host.settings.maxGenerations,
            maxCandidates = host.settings.maxCandidates,
            stagnationLimit = host.settings.stagnationsBeforeStop,
        )
        // No-op delays: the 1-second inter-task pause is real in
        // production but must never slow a test.
        return EvolutionRunner(host.store, host.archive, ledger, host.settings, caller, delayFn = {})
    }

    // ------------------------------------------------------------------ evaluate

    @Test
    fun `competent worker passes every real task`() = runBlocking {
        val runner = FakeRunner()
        RealProjectEvaluator.commandRunner = runner
        val caller = FakeModelCaller(worker = realFixingWorker())
        val (report, tokens) = RealProjectEvaluator.evaluate(Genome.baseline(), caller, root.resolve("work"))
        assertEquals(6, report.tasks.size)
        assertEquals(1.0, report.successRate, 0.0)
        assertEquals(1.0, report.holdoutScore!!, 0.0)
        assertEquals("evolve-real-v1", report.suiteId)
        assertTrue(report.tasks.all { it.passed })
        assertEquals(2, report.tasks.count { it.holdout })
        assertEquals(listOf("real-secret-redactor", "real-two-file-core"), report.tasks.filter { it.holdout }.map { it.taskId })
        assertEquals(6 * 300L, tokens.first)
        // P8: the critic is skipped for real tasks — the deterministic
        // checker decides alone — so there are no critic tokens at all.
        assertEquals(0L, tokens.second)
        assertEquals("real/fake/worker", report.modelPin)
        assertEquals(6, runner.runCalls)
        assertTrue(runner.lastCommand!!.startsWith("gradle test"))
        // P12: the last task is a two-file task, so its one checker
        // command names both test classes.
        assertTrue(runner.lastCommand!!.contains("GenomeRulesTest"))
        assertTrue(runner.lastCommand!!.contains("PromotionGateTest"))
        assertEquals(2, runner.lastCommand!!.split("--tests").size - 1)
    }

    @Test
    fun `fixing only one of the two files still fails both two-file tasks`() = runBlocking {
        val runner = FakeRunner()
        RealProjectEvaluator.commandRunner = runner
        // Repairs every file except PromotionGate.kt: the PromotionGate.kt
        // break survives, so both two-file checkers must still fail —
        // that is the point of form 3 — while the four single-file tasks
        // still pass.
        val caller = FakeModelCaller(
            worker = realFixingWorker(
                skipPaths = setOf("src/main/kotlin/com/androidharness/app/evolve/PromotionGate.kt"),
            ),
        )
        val (report, _) = RealProjectEvaluator.evaluate(Genome.baseline(), caller, root.resolve("work"))
        assertEquals(6, report.tasks.size)
        assertEquals(4.0 / 6.0, report.successRate, 0.0)
        val failed = report.tasks.filter { !it.passed }.map { it.taskId }
        assertEquals(listOf("real-two-file-safety", "real-two-file-core"), failed)
        assertTrue(report.tasks.filter { it.taskId.startsWith("real-two-file") }.all { "gradle test" in it.detail })
    }

    @Test
    fun `worker that echoes the broken file fails every real task`() = runBlocking {
        val runner = FakeRunner()
        RealProjectEvaluator.commandRunner = runner
        // Echoes the fix-target file unchanged (bug intact) instead of fixing it.
        val echoWorker: (String) -> String = { user ->
            val target = fixTargetPaths.firstOrNull { it in user } ?: ""
            if (target.isEmpty()) {
                ""
            } else {
                val text = promptFile(user, target) ?: ""
                // Same direct closing fence as the fixing worker: the
                // echoed file may be a protected helper in another
                // task's project, so it must come back byte-exact.
                "```$target\n$text```"
            }
        }
        val caller = FakeModelCaller(worker = echoWorker)
        val (report, _) = RealProjectEvaluator.evaluate(Genome.baseline(), caller, root.resolve("work"))
        assertEquals(0.0, report.successRate, 0.0)
        assertEquals(0.0, report.holdoutScore!!, 0.0)
        assertTrue(report.tasks.all { !it.passed })
        // The checker ran the command on every attempt (3 rounds x 6 tasks).
        assertEquals(18, runner.runCalls)
        assertTrue(report.tasks.all { "gradle test" in it.detail || "FAILED" in it.detail })
    }

    @Test
    fun `toolchain missing fails honestly without calling the worker or any command`() = runBlocking {
        val runner = FakeRunner(ready = false)
        RealProjectEvaluator.commandRunner = runner
        var workerCalls = 0
        val caller = FakeModelCaller(worker = { user ->
            workerCalls++
            realFixingWorker()(user)
        })
        val (report, tokens) = RealProjectEvaluator.evaluate(Genome.baseline(), caller, root.resolve("work"))
        assertEquals(0.0, report.successRate, 0.0)
        assertEquals(0.0, report.holdoutScore!!, 0.0)
        assertEquals(0L, tokens.first)
        assertEquals(0L, tokens.second)
        assertEquals("real/toolchain-missing", report.modelPin)
        assertEquals(0, workerCalls)
        assertEquals(0, runner.runCalls)
        // P8: toolchain-missing is SKIPPED, not FAIL — and with 6 of 6
        // tasks undecided the report is INVALID.
        assertTrue(report.tasks.all { it.resolvedStatus == TaskStatus.SKIPPED })
        assertFalse(report.valid)
        assertTrue(report.tasks.all { RealProjectEvaluator.TOOLCHAIN_MISSING_DETAIL in it.detail })
    }

    @Test
    fun `non-zero exit fails the task and keeps the command output in the detail`() = runBlocking {
        val runner = FakeRunner(forcedExit = 2)
        RealProjectEvaluator.commandRunner = runner
        val caller = FakeModelCaller(worker = realFixingWorker())
        val (report, _) = RealProjectEvaluator.evaluate(Genome.baseline(), caller, root.resolve("work"))
        assertEquals(0.0, report.successRate, 0.0)
        assertTrue(report.tasks.all { "gradle test failed (exit 2)" in it.detail })
        assertTrue(report.tasks.all { "forced exit 2" in it.detail })
    }

    @Test
    fun `a timed-out command is an ERROR retried once, not a hang`() = runBlocking {
        val runner = FakeRunner(forcedTimedOut = true)
        RealProjectEvaluator.commandRunner = runner
        val caller = FakeModelCaller(worker = realFixingWorker())
        val (report, _) = RealProjectEvaluator.evaluate(Genome.baseline(), caller, root.resolve("work"))
        assertEquals(0.0, report.successRate, 0.0)
        // P8: a timeout is infra (ERROR), never a FAIL blamed on the
        // genome — and the repair rounds stop at once, because re-asking
        // the worker cannot fix a command that timed out. Each task is
        // attempted twice (the one timeout retry): 6 tasks x 2 = 12 runs.
        assertTrue(report.tasks.all { it.resolvedStatus == TaskStatus.ERROR })
        assertTrue(report.tasks.all { "timed out" in it.detail })
        // The child was destroyed before the timeout was reported (the
        // router's contract), so no Gradle process survives the failure.
        assertTrue(runner.destroyCalledOnTimeout)
        assertEquals(12, runner.runCalls)
    }

    @Test
    fun `cancellation during a real test command stops the run and abandons the command`() = runBlocking {
        val runner = FakeRunner(hangForever = true)
        RealProjectEvaluator.commandRunner = runner
        val caller = FakeModelCaller(worker = realFixingWorker())
        val job = launch {
            RealProjectEvaluator.evaluate(Genome.baseline(), caller, root.resolve("work"))
        }
        // Wait until the first task's command is actually running, then stop.
        withTimeout(5_000) { runner.entered.await() }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        // The runner call observed the cancellation instead of hanging on:
        // in production this is where the router's finally block destroys
        // the Gradle child, so no orphaned process keeps eating RAM.
        assertTrue(runner.cancelledDuringRun)
        // The run stopped at the first task: the worker was called once and
        // no further task started after the stop.
        assertEquals(1, caller.workerCalls)
        assertEquals(1, runner.runCalls)
    }

    /**
     * Code-level check for the leak contract: the production runner's
     * process must be destroyed on BOTH paths — when the command times
     * out, and when the coroutine is cancelled (finally) — and captured
     * output must stay capped. The real process API cannot run in a JVM
     * unit test, so this test reads the implementation and asserts the
     * kill is present in both branches; if the sources are not under the
     * test working dir (e.g. an IDE run from elsewhere) it skips instead
     * of failing spuriously.
     */
    @Test
    fun `router destroys the child on timeout and on cancellation and caps output`() {
        val routerSrc = findSource("app/src/main/java/com/androidharness/app/data/env/ShellTierRouter.kt")
        val runnerSrc = findSource("app/src/main/java/com/androidharness/app/evolve/ShellTestCommandRunner.kt")
        val runApp = routerSrc.substringAfter("private suspend fun runApp(")
        val timeoutBranch = runApp.substringAfter("if (timedOut) {").substringBefore("} else {")
        assertTrue("timeout branch must kill the process group", timeoutBranch.contains("killGroup(pid)"))
        assertTrue("timeout branch must destroy the child", timeoutBranch.contains("process.destroyForcibly()"))
        val finallyBlock = runApp.substringAfter("} finally {").substringBefore("return ShellRunResult(")
        assertTrue("finally (cancellation) must kill the process group", finallyBlock.contains("killGroup(pid)"))
        assertTrue("finally (cancellation) must destroy the child", finallyBlock.contains("process.destroyForcibly()"))
        assertTrue("gobble must cap the retained output", routerSrc.contains("if (into.length < max)"))
        assertTrue("P4 runner must pass a bounded output cap", runnerSrc.contains("MAX_OUTPUT_CHARS = 32_000"))
        assertTrue(runnerSrc.contains("router.run(command, cwd, timeoutMs, MAX_OUTPUT_CHARS)"))
    }

    private fun findSource(relative: String): String {
        val file = File(relative).takeIf { it.isFile }
            ?: File(System.getProperty("user.dir"), relative).takeIf { it.isFile }
        Assume.assumeTrue("source not found under test working dir: $relative", file != null)
        return file!!.readText()
    }

    @Test
    fun `gradle build outputs are not shown to the worker on later rounds`() = runBlocking {
        val runner = FakeRunner()
        RealProjectEvaluator.commandRunner = runner
        val prompts = mutableListOf<String>()
        var calls = 0
        val caller = FakeModelCaller(worker = { user ->
            calls++
            prompts += user
            if (calls == 1) {
                // Round 1: echo the broken file unchanged (so the check fails)
                // and drop a fake Gradle output file, as a real `gradle test`
                // run would leave build/ behind.
                val target = "src/main/kotlin/com/androidharness/app/evolve/Genome.kt"
                val marker = "=== $target ===\n"
                val start = user.indexOf(marker)
                val contentStart = start + marker.length
                val end = user.indexOf("\n=== ", contentStart).takeIf { it >= 0 } ?: user.length
                "```$target\n" + user.substring(contentStart, end).trimEnd('\n') + "\n```" +
                    "\n```build/GRADLE_MARKER.txt\nGRADLE_BUILD_OUTPUT_MARKER\n```"
            } else {
                realFixingWorker()(user)
            }
        })
        val (report, _) = RealProjectEvaluator.evaluate(Genome.baseline(), caller, root.resolve("work"))
        assertEquals(1.0, report.successRate, 0.0)
        assertTrue(prompts.size >= 2)
        // Later rounds never see the Gradle build output: it would flood the
        // prompt with compiled classes and test reports and burn tokens.
        assertTrue(prompts.drop(1).none { "GRADLE_BUILD_OUTPUT_MARKER" in it })
    }

    @Test
    fun `the critic is never called for real tasks, even when it would veto`() = runBlocking {
        val runner = FakeRunner()
        RealProjectEvaluator.commandRunner = runner
        // P8: the critic is SKIPPED for real tasks — the deterministic
        // checker decides alone. A FAIL verdict from the critic must not
        // change anything, and the critic must not even be called.
        val caller = FakeModelCaller(worker = realFixingWorker(), criticVerdict = "FAIL — no, the repair does not match the specification")
        val (report, _) = RealProjectEvaluator.evaluate(Genome.baseline(), caller, root.resolve("work"))
        assertEquals(1.0, report.successRate, 0.0)
        assertEquals(1.0, report.holdoutScore!!, 0.0)
        assertEquals(0, caller.criticCalls)
    }

    @Test
    fun `worker that repairs after feedback still passes`() = runBlocking {
        val runner = FakeRunner()
        RealProjectEvaluator.commandRunner = runner
        var calls = 0
        val caller = FakeModelCaller(worker = { user ->
            calls++
            if (calls % 2 == 1) "oops" else realFixingWorker()(user)
        })
        val (report, _) = RealProjectEvaluator.evaluate(Genome.baseline(), caller, root.resolve("work"))
        assertEquals(1.0, report.successRate, 0.0)
        assertEquals(12, calls)
    }

    @Test
    fun `guard rejects a huge changed test file`() = runBlocking {
        val runner = FakeRunner()
        RealProjectEvaluator.commandRunner = runner
        val bigBlob = "x".repeat(5_000_000)
        val caller = FakeModelCaller(worker = { user ->
            val fixed = realFixingWorker()(user)
            if (fixed.isEmpty() || "Genome.kt has ONE deliberately broken line" !in user) {
                fixed
            } else {
                // Fixes the source correctly but also overwrites the test
                // file with a 5 MB blob: the guard must fail the task on
                // the length mismatch without ever reading the blob.
                fixed + "\n```src/test/kotlin/com/androidharness/app/evolve/GenomeTest.kt\n$bigBlob\n```"
            }
        })
        val (report, _) = RealProjectEvaluator.evaluate(Genome.baseline(), caller, root.resolve("work"))
        val genomeTask = report.tasks.first { it.taskId == "real-genome-id" }
        assertTrue(!genomeTask.passed)
        assertTrue("was changed" in genomeTask.detail)
        // The checker never ran for that task: the guard stopped it first.
        assertTrue(runner.runCalls < 18)
    }

    @Test
    fun `proposer view lists the three training tasks only`() {
        val view = RealProjectEvaluator.proposerView()
        assertEquals(4, view.tasks.size)
        assertEquals(
            listOf("real-genome-id", "real-budget-ledger", "real-trace-miner", "real-two-file-safety"),
            view.tasks.map { it.id },
        )
        assertEquals(setOf("real-secret-redactor", "real-two-file-core"), RealProjectEvaluator.holdoutIds())
    }

    // ------------------------------------------------------------------ merge

    @Test
    fun `runGeneration scores both suites and the merged report is promotable`() = runBlocking {
        RealProjectEvaluator.commandRunner = FakeRunner()
        val host = EvolveHost.at(root)
        val parent = host.store.save(Genome.baseline())
        // The worker is competent under the candidate (fixes the real
        // tasks) and live-only under the parent, so the candidate
        // exceeds the parent at 1 seed (22/22 vs 16/22) and confirms.
        val caller = FakeModelCaller(
            proposerGenome = { _ ->
                parent.copy(
                    label = "gen-verify",
                    hypothesis = "A verify-before-done line should stop claims without evidence.",
                    instructions = parent.instructions + "Verify before claiming done: run the checks and quote their evidence.",
                    proposerNotes = "Evidence: the parent cannot fix the real tasks; a verify step should stop the wrong repairs.",
                )
            },
            workerSystem = { system, user ->
                if ("Verify before claiming done" in system) combinedWorker()(user)
                else FakeModelCaller.correctWorker()(user)
            },
        )
        val result = runner(caller).runGeneration(parent, File(root, "runs"))
        assertTrue(result.reports.isNotEmpty())
        assertTrue(result.reports.all { it.tasks.size == 22 })
        val report = result.reports.first()
        assertEquals(1.0, report.successRate, 0.0)
        assertEquals(1.0, report.holdoutScore!!, 0.0)
        // Suite identity stays the live suite's id.
        assertEquals(LiveEvaluator.SUITE_ID, report.suiteId)
        // 22 tasks passed: live 16x300 worker + 2x60 critic + real
        // 6x300 worker (no critic for real tasks) = 6720 tokens / 22.
        assertEquals(6720.0 / 22.0, report.tokensPerSuccess, 0.01)
        assertEquals(5, report.tasks.count { it.holdout })
        assertNotNull(result.promotableId)
        assertTrue(host.archive.entries().any { it.genomeId == result.candidateIds.first() })
    }

    @Test
    fun `runGeneration with a live-only worker scores 16 of 22 and 3 of 5 holdouts, and the tie is screened out`() = runBlocking {
        RealProjectEvaluator.commandRunner = FakeRunner()
        val host = EvolveHost.at(root)
        val parent = host.store.save(Genome.baseline())
        // P8: the candidate ties its parent (16/22 both — the live
        // tasks pass, the real tasks fail for both), so it is screened
        // out, not promoted. The old "parent has no report" approval
        // is gone: Baseline is always evaluated first now.
        val caller = FakeModelCaller(
            proposerGenome = { _ ->
                parent.copy(
                    label = "gen-verify",
                    hypothesis = "A verify-before-done line should stop claims without evidence.",
                    instructions = parent.instructions + "Verify before claiming done: run the checks and quote their evidence.",
                    proposerNotes = "Evidence: the parent cannot fix the real tasks; a verify step should stop the wrong repairs.",
                )
            },
            worker = FakeModelCaller.correctWorker(),
        )
        val result = runner(caller).runGeneration(parent, File(root, "runs"))
        assertTrue(result.reports.isNotEmpty())
        assertTrue(result.reports.all { it.tasks.size == 22 })
        val report = result.reports.first()
        assertEquals(16.0 / 22.0, report.successRate, 0.0)
        assertEquals(3.0 / 5.0, report.holdoutScore!!, 0.0)
        assertEquals(LiveEvaluator.SUITE_ID, report.suiteId)
        // live 16x300 worker + 2x60 critic + real 6 tasks x 3 rounds
        // x 300 (no critic: the checker never passed) = 10320 / 16.
        assertEquals(10320.0 / 16.0, report.tokensPerSuccess, 0.01)
        assertNull(result.promotableId)
        val entry = host.archive.entries().first { it.genomeId == result.candidateIds.first() }
        assertNotNull(entry.gateReason)
        assertTrue(entry.gateReason!!.contains("screening"))
    }
}
