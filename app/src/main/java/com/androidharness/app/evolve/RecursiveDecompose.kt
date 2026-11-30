package com.androidharness.app.evolve

/**
 * The recursive-decomposition skill (P17): the genome-side half of the
 * RLM hybrid. The skill text lives here so the proposer prompt quotes
 * one canonical version instead of inventing its own each run, and so
 * tests can prove what the proposer is told.
 *
 * What it is NOT: a full RLM. There is no Python REPL here — slicing is
 * done with shell commands (grep / ripgrep / sed / python3) through the
 * agent's shell tool, and a sub-call is one nested worker call, not a
 * programmatic loop. The skill says so plainly, so no genome can claim
 * the full RLM behaviour. Free models get WORSE with depth (the RLM
 * paper: Qwen3-Coder degrades as depth grows, because a bad split at
 * depth 1 compounds at depth 2), so the skill defaults to depth 1 and
 * forbids recursing on small pieces.
 */
object RecursiveDecompose {

    /** The canonical `recursive-decompose` skill text a genome may adopt. */
    const val SKILL_TEXT =
        "recursive-decompose: when a task is too big to hold in one worker call, split it before you read it.\n" +
            "1. Probe first: list the files and their sizes (ls -l, wc -l). Never paste a whole file into a prompt or a sub-call.\n" +
            "2. Slice with the shell, not by hand: use grep / ripgrep / sed / python3 to cut the exact lines you need " +
            "(for example `sed -n '1,100p' entries.txt` or `grep -n '^alpha' entries.txt`). " +
            "A slicing command runs at most 10 seconds and its output is capped at 300 lines / 16KB — " +
            "if the output is cut, narrow the filter and run again; never guess the missing lines.\n" +
            "3. One sub-call per piece: each sub-call gets a self-contained instruction plus a file reference " +
            "(path and line range, for example entries.txt:101-200), never the file contents.\n" +
            "4. Merge with an explicit rule: say how the pieces combine (in order / sum / union) and verify the merge " +
            "(re-read the result, recount the totals).\n" +
            "5. Do not recurse on small pieces: if a piece fits in one call, answer it directly. Stop at depth 2."

    /** Instruction drafts a candidate genome may adopt alongside the skill. */
    val INSTRUCTIONS = listOf(
        "Split a task that does not fit in one call into sub-calls before reading files: " +
            "slice with grep/sed/python3, one sub-call per piece, then merge with an explicit rule and verify the merge.",
        "Never paste a whole file into a prompt or a sub-call: pass a path and line range instead.",
        "Do not recurse on small pieces and never exceed depth 2: if a piece fits in one call, answer it directly.",
    )

    /**
     * In-context decomposition examples for the proposer prompt (RLM
     * paper §5: examples in the system prompt strongly improve the
     * first decomposition). Short on purpose: the proposer reads them
     * on every proposal.
     */
    val EXAMPLES = listOf(
        "Aggregate: entries.txt has 200 labelled lines and you must count per category. " +
            "Split into 4 sub-calls (lines 1-50, 51-100, 101-150, 151-200), each returns its per-category counts, " +
            "then sum the four partial counts and write counts.txt.",
        "Join: left.txt and right.txt share keys and you must join them. " +
            "Split by key range (a-m, n-z): each sub-call joins its range, " +
            "then concatenate the two outputs in key order and write joined.txt.",
    )
}
