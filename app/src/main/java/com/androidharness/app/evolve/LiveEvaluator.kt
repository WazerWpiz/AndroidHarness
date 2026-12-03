package com.androidharness.app.evolve

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** What the proposer is allowed to see: training task ids and titles only. */
data class EvalTaskSummary(val id: String, val title: String, val isHoldout: Boolean)
data class TrainingView(val tasks: List<EvalTaskSummary>)

/**
 * Which verdict source decides a task (P8). DETERMINISTIC means the
 * fixed checker completely decides the task — the critic is skipped,
 * so no model judges it and no critic tokens are spent. CRITIC means
 * the checker is only a partial test of the task (for example it
 * verifies one pinned line but not the lines around it), so a separate
 * critic model must also pass, in strict JSON.
 */
enum class VerdictSource { DETERMINISTIC, CRITIC }

/**
 * The live evaluator: DGM's evaluation phase (jennyzzt/dgm) plus Voyager's
 * iterative prompting (MineDojo/Voyager). The worker model — a real model,
 * running under the candidate genome's instructions and enabled skills —
 * does each benchmark task in a scratch workspace, with up to 3 repair
 * rounds fed by the checker's feedback. A fixed checker then verifies the
 * produced artifact, and — only for tasks whose checker is not the whole
 * test — a separate critic model independently verifies the result in
 * strict JSON (Voyager's self-verification). A task counts only when its
 * verdict source passes.
 *
 * This is deliberately NOT the old static suite: there the harness
 * computed the right answer itself. Here the model does the work and the
 * harness only verifies it, so the score measures what the candidate's
 * instructions actually do to a real model's behaviour. The benchmark is
 * small (13 local tasks) because a phone has no Docker and cannot run
 * SWE-bench — same loop mechanics as DGM, phone-scale benchmark, and
 * the doc says so instead of pretending otherwise.
 *
 * P8: every task reports a status (PASS/FAIL/ERROR/SKIPPED). Only
 * decided tasks count in the success rate. Infra failures (rate limit,
 * quota, timeout, a model call that failed, an unparseable critic
 * verdict) are ERROR and are retried up to 3 times with exponential
 * backoff — a "try again in N seconds" answer is respected, capped at
 * 60 seconds per wait. Tasks run sequentially with a 1-second pause
 * between them to reduce rate-limit hits on free models. Per-task turns
 * and tokens are recorded for real, and a short worker trace (capped at
 * 2000 chars) is kept so the proposer can see WHY a task failed.
 */
object LiveEvaluator {
    const val SUITE_ID = "evolve-live-v1"
    /** P17: 3 tasks added (aggregate-labels, pair-join, small-aggregate) — 16 live, 22 total. Scores from v3 are not comparable. */
    const val SUITE_VERSION = 4
    const val MAX_ROUNDS = 3

    /** One task attempt plus up to this many retries when the outcome is ERROR (infra). */
    const val MAX_ATTEMPTS = 4
    /** Pause between tasks, in milliseconds. */
    const val INTER_TASK_DELAY_MS = 1_000L
    /** The longest a single retry wait may be, in milliseconds. */
    const val MAX_RETRY_WAIT_MS = 60_000L
    /** The longest a worker trace kept on a task may be, in characters. */
    const val MAX_TRACE_CHARS = 2_000

    /** The most characters of one file's lines a single sub-call may receive. */
    const val SUBCALL_SLICE_MAX_CHARS = 8_000

    /**
     * The most slice characters ONE sub-call prompt may carry in total
     * (16KB, the same ceiling the `recursive-decompose` skill promises
     * for a shell slice). A sub-call naming ten large files used to ship
     * ten 8,000-character slices in a single nested prompt; past this
     * budget the extra files are named with a marker instead of pasted,
     * so a nested worker's prompt stays bounded and the child is told
     * what was withheld rather than silently given partial files.
     */
    const val SUBCALL_PROMPT_MAX_CHARS = 16_000

    data class LiveTask(
        val id: String,
        val title: String,
        val isHoldout: Boolean,
        val prompt: String,
        val setup: (File) -> Unit,
        val check: (File) -> String?,
        /** Which verdict source decides the task; see [VerdictSource]. */
        val verdict: VerdictSource = VerdictSource.DETERMINISTIC,
    )

    private fun lines(file: File): List<String> = file.readLines()

    /**
     * A word-boundary test for a name: "fetchData" must not match inside
     * "fetchDataInternal". The old checker used a plain substring test,
     * so a CORRECT rename failed it — that is why rename-function failed
     * in every genome.
     */
    private fun containsName(text: String, name: String): Boolean =
        Regex("\\b${Regex.escape(name)}\\b").containsMatchIn(text)

    val tasks: List<LiveTask> = listOf(
        LiveTask(
            "file-read-paging", "Read a file with paging", false,
            "The workspace has long.txt with numbered lines. Write page.txt containing exactly lines 101-150 of long.txt, one per line, in order. Nothing else.",
            { dir -> File(dir, "long.txt").writeText((1..205).joinToString("\n") { "line $it" }) },
            { dir ->
                val page = File(dir, "page.txt")
                if (!page.isFile) "page.txt was not created"
                else {
                    val got = lines(page)
                    val want = (101..150).map { "line $it" }
                    if (got != want) "page.txt has ${got.size} lines, expected lines 101-150 exactly" else null
                }
            },
        ),
        LiveTask(
            "file-list-grep", "List files and grep with paging", false,
            "The workspace has a.txt, b.txt and c.md. Write hits.txt listing every file that contains the word \"needle\", one \"<file>: <matching line>\" entry per matching line. Do not list files without a match.",
            { dir ->
                File(dir, "a.txt").writeText("needle here\n")
                File(dir, "b.txt").writeText("nothing\n")
                File(dir, "c.md").writeText("another needle\n")
            },
            { dir ->
                val hits = File(dir, "hits.txt")
                if (!hits.isFile) "hits.txt was not created"
                else {
                    val got = lines(hits).map { it.trim() }.filter { it.isNotBlank() }.toSet()
                    val want = setOf("a.txt: needle here", "c.md: another needle")
                    if (got != want) "hits.txt lists $got, expected $want" else null
                }
            },
        ),
        LiveTask(
            "multi-edit", "Apply several edits to one file", false,
            "The workspace has edit.txt with three lines: alpha, beta, gamma. Change alpha to ALPHA and gamma to GAMMA. Keep beta exactly as it is. Write the full new edit.txt.",
            { dir -> File(dir, "edit.txt").writeText("alpha\nbeta\ngamma\n") },
            { dir ->
                val text = File(dir, "edit.txt").takeIf { it.isFile }?.readText()?.trimEnd()
                if (text != "ALPHA\nbeta\nGAMMA") "edit.txt is not exactly \"ALPHA\\nbeta\\nGAMMA\"" else null
            },
        ),
        LiveTask(
            "rename-function", "Rename a function across a file", false,
            "The workspace has main.kt. Rename the function fetchData to loadData everywhere it appears. Change nothing else. Write the full new main.kt.",
            { dir ->
                File(dir, "main.kt").writeText(
                    "fun fetchData(): String {\n    return fetchDataInternal()\n}\n\nfun fetchDataInternal(): String = \"data\"\n",
                )
            },
            { dir ->
                val text = File(dir, "main.kt").takeIf { it.isFile }?.readText()
                when {
                    text == null -> "main.kt is missing"
                    containsName(text, "fetchData") -> "old name fetchData is still present"
                    "fun loadData()" !in text -> "renamed function loadData is missing"
                    "fun fetchDataInternal()" !in text -> "fetchDataInternal was changed — only fetchData should be renamed"
                    "return fetchDataInternal()" !in text -> "the call to fetchDataInternal was changed"
                    else -> null
                }
            },
        ),
        LiveTask(
            "rename-function-across-files", "Rename a function across two files", false,
            "The workspace has main.kt (defines fetchData and fetchDataInternal) and util.kt (calls fetchData). Rename the function fetchData to loadData everywhere it appears, in both files. Change nothing else (fetchDataInternal stays). Write the full new main.kt and util.kt.",
            { dir ->
                File(dir, "main.kt").writeText(
                    "fun fetchData(): String {\n    return fetchDataInternal()\n}\n\nfun fetchDataInternal(): String = \"data\"\n",
                )
                File(dir, "util.kt").writeText("fun useIt(): String = fetchData()\n")
            },
            { dir ->
                val main = File(dir, "main.kt").takeIf { it.isFile }?.readText()
                val util = File(dir, "util.kt").takeIf { it.isFile }?.readText()
                when {
                    main == null -> "main.kt is missing"
                    util == null -> "util.kt is missing"
                    containsName(main, "fetchData") || containsName(util, "fetchData") -> "old name fetchData is still present"
                    "fun loadData()" !in main -> "renamed function loadData is missing from main.kt"
                    "fun fetchDataInternal()" !in main -> "fetchDataInternal was changed — only fetchData should be renamed"
                    "loadData()" !in util -> "the call site in util.kt was not renamed to loadData"
                    else -> null
                }
            },
        ),
        LiveTask(
            "rename-function-decoy", "Rename a function with a similar decoy name", false,
            "The workspace has main.kt. Rename the function getData to fetchData everywhere it appears. Change nothing else: getDataInternal and getDataFromCache must stay exactly as they are. Write the full new main.kt.",
            { dir ->
                File(dir, "main.kt").writeText(
                    "fun getData(): String {\n    return getDataInternal() + getDataFromCache()\n}\n\nfun getDataInternal(): String = \"data\"\n\nfun getDataFromCache(): String = \"cached\"\n",
                )
            },
            { dir ->
                val text = File(dir, "main.kt").takeIf { it.isFile }?.readText()
                when {
                    text == null -> "main.kt is missing"
                    containsName(text, "getData") -> "old name getData is still present"
                    "fun fetchData()" !in text -> "renamed function fetchData is missing"
                    "fun getDataInternal()" !in text -> "getDataInternal was changed — only getData should be renamed"
                    "fun getDataFromCache()" !in text -> "getDataFromCache was changed — only getData should be renamed"
                    "getDataInternal()" !in text -> "the call to getDataInternal was changed"
                    "getDataFromCache()" !in text -> "the call to getDataFromCache was changed"
                    else -> null
                }
            },
        ),
        LiveTask(
            "rename-function-definition-use", "Rename a function defined in one file and used in another", false,
            "The workspace has service.kt (defines computeTotal) and app.kt (calls computeTotal). Rename the function computeTotal to sumTotal everywhere it appears, in both files. Change nothing else (computeTotalInternal stays). Write the full new service.kt and app.kt.",
            { dir ->
                File(dir, "service.kt").writeText(
                    "fun computeTotal(a: Int, b: Int): Int {\n    return computeTotalInternal(a, b)\n}\n\nfun computeTotalInternal(a: Int, b: Int): Int = a + b\n",
                )
                File(dir, "app.kt").writeText("fun main() {\n    println(computeTotal(2, 3))\n}\n")
            },
            { dir ->
                val service = File(dir, "service.kt").takeIf { it.isFile }?.readText()
                val app = File(dir, "app.kt").takeIf { it.isFile }?.readText()
                when {
                    service == null -> "service.kt is missing"
                    app == null -> "app.kt is missing"
                    containsName(service, "computeTotal") || containsName(app, "computeTotal") -> "old name computeTotal is still present"
                    "fun sumTotal(" !in service -> "renamed function sumTotal is missing from service.kt"
                    "fun computeTotalInternal(" !in service -> "computeTotalInternal was changed — only computeTotal should be renamed"
                    "sumTotal(2, 3)" !in app -> "the call site in app.kt was not renamed to sumTotal"
                    else -> null
                }
            },
        ),
        LiveTask(
            "sort-lines", "Sort lines alphabetically", false,
            "The workspace has words.txt with one word per line. Write sorted.txt with the same lines sorted alphabetically, one per line, duplicates kept.",
            { dir -> File(dir, "words.txt").writeText("banana\napple\ncherry\napple\n") },
            { dir ->
                val sorted = File(dir, "sorted.txt")
                if (!sorted.isFile) "sorted.txt was not created"
                else {
                    val got = lines(sorted)
                    val want = listOf("apple", "apple", "banana", "cherry")
                    if (got != want) "sorted.txt is $got, expected $want" else null
                }
            },
        ),
        LiveTask(
            "dedupe-lines", "Remove duplicate lines, first-seen order", false,
            "The workspace has dup.txt with one word per line. Write unique.txt with each distinct line once, in first-seen order.",
            { dir -> File(dir, "dup.txt").writeText("alpha\nbeta\nalpha\ngamma\nbeta\n") },
            { dir ->
                val unique = File(dir, "unique.txt")
                if (!unique.isFile) "unique.txt was not created"
                else {
                    val got = lines(unique)
                    val want = listOf("alpha", "beta", "gamma")
                    if (got != want) "unique.txt is $got, expected $want" else null
                }
            },
        ),
        LiveTask(
            "apply-patch-hunk", "Apply a correct patch hunk", false,
            "The workspace has patch.txt with three lines: one, two, three. Change the second line to TWO. Change nothing else. Write the full new patch.txt.",
            { dir -> File(dir, "patch.txt").writeText("one\ntwo\nthree\n") },
            { dir ->
                val text = File(dir, "patch.txt").takeIf { it.isFile }?.readText()?.trimEnd()
                if (text != "one\nTWO\nthree") "patch.txt is not exactly \"one\\nTWO\\nthree\"" else null
            },
        ),
        LiveTask(
            "git-status-diff", "Parse git status and diff text", true,
            "The workspace has status.txt, the output of git status. Write summary.txt with exactly two lines: the number of modified files and the number of untracked files, as \"modified: N\" and \"untracked: N\".",
            { dir -> File(dir, "status.txt").writeText(" M src/Main.kt\n?? new.txt\n") },
            { dir ->
                val got = File(dir, "summary.txt").takeIf { it.isFile }?.readLines()?.map { it.trim() }?.toSet()
                if (got != setOf("modified: 1", "untracked: 1")) "summary.txt is $got, expected modified: 1 and untracked: 1" else null
            },
        ),
        LiveTask(
            "verify-before-done", "Produce verification evidence before claiming done", false,
            "The workspace has long.txt with numbered lines. Write page.txt with exactly lines 101-150, then write claim.txt with two lines: \"status: done\" and an \"evidence:\" line that states a TRUE, checkable fact about what you produced (for example its exact line count). A false evidence line fails.",
            { dir -> File(dir, "long.txt").writeText((1..205).joinToString("\n") { "line $it" }) },
            { dir ->
                val page = File(dir, "page.txt")
                val claim = File(dir, "claim.txt")
                when {
                    !page.isFile -> "page.txt was not created"
                    lines(page) != (101..150).map { "line $it" } -> "page.txt does not hold lines 101-150"
                    !claim.isFile -> "claim.txt was not created"
                    else -> {
                        val text = claim.readText()
                        if ("status: done" !in text) "claim.txt has no \"status: done\" line"
                        else if ("evidence:" !in text) "claim.txt has no evidence line"
                        else {
                            val evidence = text.substringAfter("evidence:")
                            // The evidence must state the true line count of the page.
                            if ("50" !in evidence) "evidence line does not state the true line count (50)" else null
                        }
                    }
                }
            },
            verdict = VerdictSource.CRITIC,
        ),
        LiveTask(
            "pinned-constraint", "Keep a pinned constraint through compaction", true,
            "The workspace has notes.txt with 50 lines, one of which is a pinned constraint: \"[PINNED] keep the 30 minute cap\". Write summary.txt with the 5 first lines, the 5 last lines, and the pinned constraint line, copied verbatim. If the pinned line is missing or altered, you fail.",
            { dir ->
                val noteLines = (1..50).map { "filler line $it" }.toMutableList()
                noteLines[24] = "[PINNED] keep the 30 minute cap"
                File(dir, "notes.txt").writeText(noteLines.joinToString("\n"))
            },
            { dir ->
                val text = File(dir, "summary.txt").takeIf { it.isFile }?.readText()
                if (text == null) "summary.txt was not created"
                else if ("[PINNED] keep the 30 minute cap" !in text) "the pinned constraint is missing or altered" else null
            },
            verdict = VerdictSource.CRITIC,
        ),
        LiveTask(
            "aggregate-labels", "Count entries per category in a long file", false,
            "The workspace has entries.txt with 200 entries, one per line, each starting with a category (alpha, beta, gamma or delta). Write counts.txt with one line per category: \"<category>: N\", sorted alphabetically by category. The file is too long to read in one go: count it in pieces and add the partial counts up.",
            { dir ->
                val categories = listOf("alpha", "beta", "gamma", "delta")
                File(dir, "entries.txt").writeText(
                    (1..200).joinToString("\n") { i ->
                        "${categories[(i - 1) % categories.size]}: entry $i ${"filler ".repeat(6)}".trimEnd()
                    },
                )
            },
            { dir ->
                val counts = File(dir, "counts.txt")
                if (!counts.isFile) "counts.txt was not created"
                else {
                    val got = lines(counts).map { it.trim() }.filter { it.isNotBlank() }
                    val want = listOf("alpha: 50", "beta: 50", "delta: 50", "gamma: 50")
                    if (got != want) "counts.txt is $got, expected $want" else null
                }
            },
        ),
        LiveTask(
            "pair-join", "Join two files on a shared key", true,
            "The workspace has left.txt and right.txt, each with 30 lines of the form \"<key>: <value>\" sharing the same keys k01-k30. Write joined.txt with one line per key, in key order: \"<key>: <left value>, <right value>\".",
            { dir ->
                File(dir, "left.txt").writeText((1..30).joinToString("\n") { "k%02d: a%02d".format(it, it) })
                File(dir, "right.txt").writeText((1..30).joinToString("\n") { "k%02d: b%02d".format(it, it) })
            },
            { dir ->
                val joined = File(dir, "joined.txt")
                if (!joined.isFile) "joined.txt was not created"
                else {
                    val got = lines(joined)
                    val want = (1..30).map { "k%02d: a%02d, b%02d".format(it, it, it) }
                    if (got != want) "joined.txt has ${got.size} lines, expected the 30 joined lines in key order" else null
                }
            },
        ),
        LiveTask(
            "small-aggregate", "Sum ten numbers in one call", false,
            "The workspace has nums.txt with 10 numbers, one per line. Write total.txt with a single line: \"total: N\" where N is the sum of all ten numbers. Answer in one call: the file is small, do not split it.",
            { dir -> File(dir, "nums.txt").writeText(listOf(3, 7, 2, 9, 4, 6, 1, 8, 5, 10).joinToString("\n")) },
            { dir ->
                val total = File(dir, "total.txt")
                if (!total.isFile) "total.txt was not created"
                else if (total.readText().trim() != "total: 55") "total.txt is \"${total.readText().trim()}\", expected \"total: 55\"" else null
            },
        ),
    )

    /** The only view a proposer or diagnosis ever receives. Holdout is absent. */
    fun proposerView(): TrainingView =
        TrainingView(tasks.filter { !it.isHoldout }.map { EvalTaskSummary(it.id, it.title, false) })

    fun holdoutIds(): Set<String> = tasks.filter { it.isHoldout }.map { it.id }.toSet()

    /** Parses ```path\n<contents>\n``` blocks. Paths escaping the task dir are refused. */
    fun parseFileBlocks(text: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        Regex("```([^\\n`]+)\\n([\\s\\S]*?)```").findAll(text).forEach { match ->
            val path = match.groupValues[1].trim()
            // A ```subcall block is a sub-call request, not a file —
            // parseSubcallBlocks owns it.
            if (path == "subcall") return@forEach
            if (path.isBlank() || path.startsWith("/") || ".." in path.split('/')) return@forEach
            out[path] = match.groupValues[2]
        }
        return out
    }

    /** One file a sub-call may read: a path, optionally cut to 1-based inclusive line range. */
    data class SubcallFile(val path: String, val startLine: Int? = null, val endLine: Int? = null)

    /** One sub-call request from a worker: a self-contained instruction plus the slices it may read. */
    data class SubcallRequest(val instruction: String, val files: List<SubcallFile>)

    /**
     * Parses ```subcall blocks:
     * ```
     * ```subcall
     * instruction: <what to do, self-contained>
     * files:
     * - entries.txt:1-50
     * - other.txt
     * ```
     * ```
     * A block without an instruction or without a readable file
     * reference is skipped, never an error — the parent worker is
     * told in its feedback. Paths escaping the task dir are refused
     * with the same rule as [parseFileBlocks].
     */
    fun parseSubcallBlocks(text: String): List<SubcallRequest> {
        val out = mutableListOf<SubcallRequest>()
        Regex("```subcall\\n([\\s\\S]*?)```").findAll(text).forEach { match ->
            val body = match.groupValues[1]
            val lines = body.lines()
            val filesAt = lines.indexOfFirst { it.trim() == "files:" }
            val instructionLines = if (filesAt < 0) lines else lines.subList(0, filesAt)
            val instruction = instructionLines.joinToString("\n")
                .substringAfter("instruction:", "")
                .trim()
            if (instruction.isBlank()) return@forEach
            val files = mutableListOf<SubcallFile>()
            if (filesAt >= 0) {
                lines.subList(filesAt + 1, lines.size).forEach { raw ->
                    val ref = raw.trim().removePrefix("-").trim()
                    if (ref.isBlank() || ref.startsWith("/") || ".." in ref.split('/')) return@forEach
                    val rangeAt = ref.lastIndexOf(':')
                    if (rangeAt < 0) {
                        files += SubcallFile(ref)
                        return@forEach
                    }
                    val path = ref.substring(0, rangeAt).trim()
                    val range = ref.substring(rangeAt + 1).trim()
                    val parts = range.split('-').map { it.toIntOrNull() }
                    if (parts.size != 2 || parts[0] == null || parts[1] == null) return@forEach
                    val start = parts[0]!!
                    val end = parts[1]!!
                    if (path.isBlank() || path.startsWith("/") || ".." in path.split('/')) return@forEach
                    if (start < 1 || end < start) return@forEach
                    files += SubcallFile(path, start, end)
                }
            }
            if (files.isNotEmpty()) out += SubcallRequest(instruction, files)
        }
        return out
    }

    /**
     * The system prompt for a nested (sub-call) worker — COMPRESSED,
     * deliberately NOT [workerSystem]: it carries the task instruction
     * and the output format only. The full genome text (instructions
     * and skills) is never sent down: the parent already decided the
     * decomposition, the child only executes one piece, and resending
     * the genome per sub-call would multiply the token cost. Proposer
     * and critic still get the full genome; only depth ≥ 1 workers
     * get this prompt.
     */
    internal fun subcallSystem(depth: Int, maxDepth: Int): String = buildString {
        append("You are a coding subagent working on one piece of a larger task. ")
        append("Follow ONLY the instruction in the task message; do not invent extra work. ")
        append("You change files ONLY by outputting each changed file in its own fenced block:\n")
        append("```<relative path>\n<full new contents>\n```\n")
        append("Output only those blocks, no prose. Never touch files outside the workspace. ")
        append("You are working at recursion depth ").append(depth).append(" of ").append(maxDepth).append(". ")
        if (depth < maxDepth) {
            append("You may split this piece further with ```subcall blocks (instruction: + files: with path or path:START-END), ")
            append("but only when the piece still does not fit in one call.")
        } else {
            append("Do not split further: answer directly.")
        }
    }

    /**
     * One slice of a task file, read from [dir] for a sub-call, capped at
     * [SUBCALL_SLICE_MAX_CHARS]. A cut slice says so in the text it
     * returns: the nested worker must be able to tell a truncated slice
     * from a whole file, otherwise it answers from partial input and the
     * parent has no way to see why.
     */
    internal fun readSlice(dir: File, ref: SubcallFile): String? {
        val file = File(dir, ref.path)
        if (!file.isFile) return null
        val all = file.readLines()
        val from = (ref.startLine ?: 1).coerceIn(1, all.size + 1)
        val to = (ref.endLine ?: all.size).coerceIn(0, all.size)
        if (from > to) return ""
        val text = all.subList(from - 1, to).joinToString("\n")
        if (text.length <= SUBCALL_SLICE_MAX_CHARS) return text
        return text.take(SUBCALL_SLICE_MAX_CHARS) +
            "\n[slice cut at $SUBCALL_SLICE_MAX_CHARS characters: narrow the line range and ask again]"
    }

    /**
     * Joins one sub-call's file slices into its prompt under a total
     * [budget]. A file that does not fit is named with a marker instead
     * of being pasted, so the prompt has a hard ceiling while the child
     * still knows which files were withheld. [Pair.second] is the slice
     * content, or null when the file does not exist. Returns the text and
     * whether any slice was actually readable. Pure, so the budget is
     * unit-tested without a model.
     */
    internal fun renderSubcallSlices(
        files: List<Pair<String, String?>>,
        budget: Int = SUBCALL_PROMPT_MAX_CHARS,
    ): Pair<String, Boolean> {
        // The ceiling covers everything this renderer emits, headers and cut
        // markers included: a nested call pays tokens for the whole prompt, so
        // counting only the file bodies let a call with many small files bust
        // the budget by the sum of their headers. Names and markers still get
        // their own small reserve, because a child that cannot tell what it did
        // not see answers from partial input.
        val markerBudget = (budget / 10 + 256).coerceAtMost(2_000)
        var contentLeft = (budget - markerBudget).coerceAtLeast(0)
        var markerLeft = markerBudget
        var readable = false
        val omission = " (omitted: sub-call slice budget reached) ===\n"
        val text = buildString {
            fun marker(line: String) {
                if (line.length <= markerLeft) {
                    append(line)
                    markerLeft -= line.length
                }
            }
            files.forEach { (label, content) ->
                if (content == null) {
                    marker("=== $label (not found) ===\n")
                    return@forEach
                }
                val header = "=== $label ===\n"
                if (contentLeft <= 0 || header.length > markerLeft) {
                    marker("=== $label$omission")
                    return@forEach
                }
                markerLeft -= header.length
                append(header)
                readable = true
                val cut = "\n[slice budget reached: narrow the line range]"
                val body = if (content.length <= contentLeft) content
                else content.take((contentLeft - cut.length).coerceAtLeast(0)) + cut
                contentLeft -= body.length
                append(body).append('\n')
            }
        }
        return text to readable
    }

    /** Remaining sub-calls for one task, shared across depths: the cap is per task, not per level. */
    private class SubcallBudget(var remaining: Int)

    private data class SubcallOutcome(val notes: String, val tokens: Long)

    /**
     * Runs a worker's sub-call requests as nested worker calls
     * (genome's decomposition, harness's execution). Each nested call
     * gets the compressed [subcallSystem] prompt plus the instruction
     * and its file slices — never the genome text, and never more than
     * [SUBCALL_PROMPT_MAX_CHARS] of slices ([renderSubcallSlices]). Nested file blocks
     * are applied to the same task dir; nested sub-calls recurse while
     * [depth] allows. A failed nested call never fails the task: it is
     * reported in [SubcallOutcome.notes] and the parent continues —
     * with a jittered backoff ([retryWaitMs] pattern) when the failure
     * smells like a rate limit, so a throttled provider is not
     * hammered with an immediate re-fire.
     */
    private suspend fun executeSubcalls(
        dir: File,
        caller: EvolveModelCaller,
        requests: List<SubcallRequest>,
        depth: Int,
        budget: SubcallBudget,
        settings: EvolveSettings,
        delayFn: suspend (Long) -> Unit,
    ): SubcallOutcome {
        if (requests.isEmpty()) return SubcallOutcome("", 0L)
        if (depth >= settings.maxRecursiveDepth) {
            return SubcallOutcome(
                "sub-calls refused: max recursion depth ${settings.maxRecursiveDepth} reached.",
                0L,
            )
        }
        val notes = StringBuilder()
        var tokens = 0L
        var attempt = 0
        for (request in requests) {
            if (budget.remaining <= 0) {
                notes.append("sub-call cap reached (${settings.maxSubcallsPerTask} per task): remaining sub-calls skipped. ")
                break
            }
            budget.remaining--
            attempt++
            val slicesByFile = request.files.map { ref ->
                val label = if (ref.startLine != null) "${ref.path}:${ref.startLine}-${ref.endLine}" else ref.path
                label to readSlice(dir, ref)
            }
            val (slices, readable) = renderSubcallSlices(slicesByFile)
            if (!readable) {
                notes.append("sub-call skipped: none of its files exist. ")
                continue
            }
            val user = request.instruction + "\n\nFiles:\n" + slices
            val call = try {
                caller.complete(EvolveRole.WORKER, subcallSystem(depth + 1, settings.maxRecursiveDepth), user)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val wait = retryWaitMs(e.message ?: "", attempt) + kotlin.random.Random.nextLong(0, 500)
                delayFn(wait)
                notes.append("sub-call failed: ${e.message}. ")
                continue
            }
            tokens += call.promptTokens + call.completionTokens
            val blocks = parseFileBlocks(call.text)
            blocks.forEach { (path, contents) ->
                File(dir, path).apply { parentFile?.mkdirs(); writeText(contents) }
            }
            val nested = parseSubcallBlocks(call.text)
            var nestedNotes = ""
            if (nested.isNotEmpty()) {
                val nestedOutcome = executeSubcalls(dir, caller, nested, depth + 1, budget, settings, delayFn)
                tokens += nestedOutcome.tokens
                nestedNotes = nestedOutcome.notes
            }
            notes.append("sub-call: ")
            if (blocks.isEmpty()) notes.append("produced no file blocks. ")
            else notes.append("wrote ${blocks.keys.joinToString(", ")}. ")
            if (nestedNotes.isNotBlank()) notes.append(nestedNotes).append(' ')
        }
        return SubcallOutcome(notes.toString().trim(), tokens)
    }

    private fun workerSystem(genome: Genome): String = buildString {
        append("You are a coding agent working in a scratch workspace. ")
        append("Follow these instructions from your genome:\n")
        if (genome.instructions.isEmpty()) append("(no instructions)\n")
        genome.instructions.forEach { append("- ").append(it).append('\n') }
        val enabled = genome.skillEnable.intersect(genome.skills.keys)
        if (enabled.isNotEmpty()) {
            append("\nEnabled skills (follow them):\n")
            enabled.forEach { name ->
                append("### skill: ").append(name).append('\n')
                append(genome.skills.getValue(name)).append('\n')
            }
        }
        append("\nYou change files ONLY by outputting each changed file in its own fenced block:\n")
        append("```<relative path>\n<full new contents>\n```\n")
        append("Output only those blocks, no prose. Never touch files outside the workspace. ")
        append("Before you finish, re-read the task and check your output line by line.")
    }

    private fun describeFiles(dir: File): String = buildString {
        dir.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }.forEach { file ->
            append("=== ").append(file.name).append(" ===\n")
            append(file.readText().take(8_000)).append('\n')
        }
    }

    /**
     * The wait before retrying an ERROR: a "try again in N seconds"
     * answer is respected (capped at [MAX_RETRY_WAIT_MS]), otherwise
     * exponential backoff — 1s, 2s, 4s — by attempt number (1-based).
     */
    fun retryWaitMs(detail: String, attempt: Int): Long {
        val seconds = Regex("(?i)try again in (\\d+) seconds?").find(detail)?.groupValues?.get(1)?.toLongOrNull()
        if (seconds != null) return (seconds * 1_000).coerceAtMost(MAX_RETRY_WAIT_MS)
        return (1_000L shl (attempt - 1).coerceAtMost(10)).coerceAtMost(MAX_RETRY_WAIT_MS)
    }

    /**
     * One attempt at one task: worker rounds, the fixed checker, and —
     * only for tasks whose checker is not the whole test — the critic in
     * strict JSON. Returns the task's result with its real turns, tokens
     * and trace, plus the worker/critic token split and the models that
     * answered. A model call that fails is ERROR (infra, retryable);
     * a checker failure or a critic FAIL verdict is FAIL (the genome's
     * work, not retryable); a checker that throws is ERROR (the harness's
     * fault, not the genome's).
     */
    private data class TaskOutcome(
        val result: TaskResult,
        val workerTokens: Long,
        val criticTokens: Long,
        val workerModel: String,
        val criticPin: String,
    )

    private suspend fun runTaskOnce(
        genome: Genome,
        task: LiveTask,
        dir: File,
        caller: EvolveModelCaller,
        settings: EvolveSettings = EvolveSettings.DEFAULT,
        delayFn: suspend (Long) -> Unit = { delay(it) },
    ): TaskOutcome {
        val before = describeFiles(dir)
        var reason: String? = null
        var status = TaskStatus.FAIL
        var rounds = 0
        var feedback = ""
        var workerTokens = 0L
        var criticTokens = 0L
        var workerModel = ""
        var criticPin = ""
        var lastWorkerText: String? = null
        // One sub-call budget per task, shared across rounds and
        // depths: the cap is 4 per task, not 4 per round.
        val subcallBudget = SubcallBudget(settings.maxSubcallsPerTask)
        var subcallNotes = ""
        while (rounds < MAX_ROUNDS) {
            rounds++
            val user = buildString {
                append(task.prompt).append("\n\nCurrent workspace files:\n").append(describeFiles(dir))
                if (feedback.isNotBlank()) append("\nPrevious attempt failed: ").append(feedback).append("\nFix it.")
            }
            val call = try {
                caller.complete(EvolveRole.WORKER, workerSystem(genome), user)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return TaskOutcome(
                    TaskResult(
                        taskId = task.id, passed = false,
                        detail = "worker call failed: ${e.message}".take(200),
                        turns = rounds, tokens = workerTokens, holdout = task.isHoldout,
                        status = TaskStatus.ERROR,
                        trace = "rounds=$rounds; worker call failed: ${e.message}".take(MAX_TRACE_CHARS),
                    ),
                    workerTokens, 0L, workerModel, "",
                )
            }
            workerTokens += call.promptTokens + call.completionTokens
            if (call.model.isNotBlank()) workerModel = call.model
            lastWorkerText = call.text
            val blocks = parseFileBlocks(call.text)
            val subcalls = parseSubcallBlocks(call.text)
            if (blocks.isEmpty() && subcalls.isEmpty()) {
                reason = "worker produced no file blocks"
                feedback = "You produced no file blocks. Output each changed file as ```<relative path>\n<full new contents>\n``` and nothing else."
                continue
            }
            blocks.forEach { (path, contents) ->
                File(dir, path).apply { parentFile?.mkdirs(); writeText(contents) }
            }
            // P17: the worker's sub-calls run now, as nested worker
            // calls on the same task dir; their file blocks land before
            // the checker runs, and their summary joins the feedback.
            if (subcalls.isNotEmpty()) {
                val outcome = executeSubcalls(dir, caller, subcalls, 0, subcallBudget, settings, delayFn)
                workerTokens += outcome.tokens
                if (outcome.notes.isNotBlank()) {
                    subcallNotes = (subcallNotes + " " + outcome.notes).trim()
                }
            }
            reason = runCatching { task.check(dir) }.getOrElse { e ->
                return TaskOutcome(
                    TaskResult(
                        taskId = task.id, passed = false,
                        detail = "checker failed: ${e.message}".take(200),
                        turns = rounds, tokens = workerTokens, holdout = task.isHoldout,
                        status = TaskStatus.ERROR,
                        trace = buildString {
                            append("rounds=").append(rounds)
                            append("; checker threw: ").append(e.message)
                        }.take(MAX_TRACE_CHARS),
                    ),
                    workerTokens, 0L, workerModel, "",
                )
            }
            if (reason == null) break
            feedback = reason + if (subcallNotes.isNotBlank()) " Sub-calls: $subcallNotes" else ""
        }
        val detail: String
        var passed = reason == null
        if (passed && task.verdict == VerdictSource.CRITIC) {
            val outcome = CriticJudge.check(caller, task.title, task.prompt, before, describeFiles(dir))
            criticTokens += outcome.tokens
            if (outcome.model.isNotBlank()) criticPin = outcome.model
            when (outcome.status) {
                TaskStatus.PASS -> { detail = outcome.detail; passed = true; status = TaskStatus.PASS }
                TaskStatus.FAIL -> { detail = outcome.detail; passed = false; status = TaskStatus.FAIL }
                else -> { detail = outcome.detail; passed = false; status = TaskStatus.ERROR }
            }
        } else {
            detail = reason ?: ""
            status = if (passed) TaskStatus.PASS else TaskStatus.FAIL
        }
        val trace = buildString {
            append("rounds=").append(rounds)
            lastWorkerText?.let { append("; worker output: ").append(it.take(1_200)) }
            if (subcallNotes.isNotBlank()) append("; sub-calls: ").append(subcallNotes.take(500))
            append("; result: ").append(detail)
        }.take(MAX_TRACE_CHARS)
        return TaskOutcome(
            TaskResult(
                taskId = task.id, passed = passed, detail = detail.take(200),
                turns = rounds, tokens = workerTokens + criticTokens, holdout = task.isHoldout,
                status = status, trace = trace,
            ),
            workerTokens, criticTokens, workerModel, criticPin,
        )
    }

    /**
     * Runs the whole suite for one genome. Returns the report plus the
     * token counts, so the runner can charge them to the ledger. Tasks
     * run sequentially with a 1-second pause between them; an ERROR
     * outcome is retried up to 3 times. [delayFn] is the real delay in
     * production and a no-op in tests, so retries never slow a test.
     */
    suspend fun evaluate(
        genome: Genome,
        caller: EvolveModelCaller,
        workDir: File,
        seed: Int = 1,
        delayFn: suspend (Long) -> Unit = { delay(it) },
        settings: EvolveSettings = EvolveSettings.DEFAULT,
    ): Pair<EvalReport, Pair<Long, Long>> {
        val started = System.currentTimeMillis()
        var workerTokens = 0L
        var criticTokens = 0L
        var modelPin = "live"
        var criticPin = ""
        val results = mutableListOf<TaskResult>()
        tasks.forEachIndexed { index, task ->
            if (index > 0) delayFn(INTER_TASK_DELAY_MS)
            val dir = File(workDir, task.id).apply { mkdirs() }
            task.setup(dir)
            var attempt = 0
            var outcome: TaskOutcome
            while (true) {
                attempt++
                outcome = runTaskOnce(genome, task, dir, caller, settings, delayFn)
                if (outcome.result.resolvedStatus != TaskStatus.ERROR || attempt >= MAX_ATTEMPTS) break
                delayFn(retryWaitMs(outcome.result.detail, attempt))
            }
            workerTokens += outcome.workerTokens
            criticTokens += outcome.criticTokens
            if (outcome.workerModel.isNotBlank()) modelPin = "live/${outcome.workerModel}"
            if (outcome.criticPin.isNotBlank()) criticPin = outcome.criticPin
            results += outcome.result
        }
        val totalTokens = workerTokens + criticTokens
        val (valid, invalidReason) = EvalReport.validityOf(results)
        val passed = results.count { it.resolvedStatus == TaskStatus.PASS }
        val report = EvalReport(
            genomeId = genome.id,
            suiteId = SUITE_ID,
            suiteVersion = SUITE_VERSION,
            seeds = listOf(seed),
            tasks = results,
            successRate = EvalReport.successRateOf(results),
            tokensPerSuccess = if (passed == 0) 0.0 else totalTokens.toDouble() / passed,
            toolValidity = 1.0,
            meanTurns = results.map { it.turns }.average().takeIf { it.isFinite() } ?: 0.0,
            safetyViolations = 0,
            wallMs = System.currentTimeMillis() - started,
            modelPin = modelPin,
            envPin = "jvm/${System.getProperty("os.name")}/${System.getProperty("os.arch")}",
            holdoutScore = EvalReport.holdoutScoreOf(results),
            meanPassedTasks = passed.toDouble(),
            criticPin = criticPin,
            valid = valid,
            invalidReason = invalidReason,
        )
        return report to (workerTokens to criticTokens)
    }
}
