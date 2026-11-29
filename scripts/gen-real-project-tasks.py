#!/usr/bin/env python3
"""Regenerate RealProjectTaskData.kt: verbatim snapshots of the real repo
files the real-project evaluator (P4) builds its minimal Gradle projects
from.

Each *_TEST_KT constant is a repo test file copied exactly. Each *_BROKEN
source is the matching repo source file with exactly ONE line deliberately
broken (marked with a BUG comment) that the worker must fix; the real
test file then decides whether the fix is right.

P12 adds two-file tasks: ONE regression spread over TWO files, so the
checker only passes when BOTH files are repaired. Each task therefore
has two *_BROKEN snapshots (one per file, each with ONE broken line)
and a multi-file checker that runs both real test classes in one
`gradle test` command. The minimal project also needs the verbatim
helpers those two files compile against, plus three verbatim excerpts
(HookEvents, ChatModelChoice, DoctorResult) — declarations that live in
larger files the minimal project cannot include whole (PluginHooks.kt
needs Android, ChatModelSelection.kt needs the LLM layer, Doctor.kt
needs coroutines and the network), copied exactly, never rewritten.

Usage: python3 scripts/gen-real-project-tasks.py
Run from the repo root. Re-run whenever any snapshotted file changes,
or the tasks silently test a stale snapshot.
"""

import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "app/src/main/java/com/androidharness/app/evolve/RealProjectTaskData.kt"

EVOLVE_MAIN = "app/src/main/java/com/androidharness/app/evolve"
EVOLVE_TEST = "app/src/test/java/com/androidharness/app/evolve"

# (constant name, repo-relative source path, break or None)
# A break is (exact line to find, replacement lines) and must occur once.
# A removal break replaces the line with a BUG comment only: the worker
# must restore the missing check, and the failing test names it.
FILES = [
    ("GENOME_KT_BROKEN", f"{EVOLVE_MAIN}/Genome.kt", (
        "        private const val ID_LENGTH = 16",
        "        // BUG INTRODUCED FOR THIS TASK: the id must be 16 hex characters, not 15.\n"
        "        private const val ID_LENGTH = 15",
    )),
    ("GENOME_TEST_KT", f"{EVOLVE_TEST}/GenomeTest.kt", None),
    ("BUDGET_LEDGER_KT_BROKEN", f"{EVOLVE_MAIN}/BudgetLedger.kt", (
        "        consecutiveStagnant = if (improved) 0 else consecutiveStagnant + 1",
        "        // BUG INTRODUCED FOR THIS TASK: improvement must reset the stagnation counter, not grow it.\n"
        "        consecutiveStagnant = if (improved) consecutiveStagnant + 1 else 0",
    )),
    ("BUDGET_LEDGER_TEST_KT", f"{EVOLVE_TEST}/BudgetLedgerTest.kt", None),
    ("TRACE_MINER_KT_BROKEN", f"{EVOLVE_MAIN}/TraceMiner.kt", (
        '                val pattern = clean.replace(Regex("[0-9]+"), "#").replace(Regex("\\\\s+"), " ").take(120)',
        "                // BUG INTRODUCED FOR THIS TASK: numbers must be folded to '#', not deleted.\n"
        '                val pattern = clean.replace(Regex("[0-9]+"), "").replace(Regex("\\\\s+"), " ").take(120)',
    )),
    ("SECRET_REDACTOR_KT", "app/src/main/java/com/androidharness/app/tools/SecretRedactor.kt", None),
    ("TRACE_MINER_TEST_KT", f"{EVOLVE_TEST}/TraceMinerTest.kt", None),
    ("SECRET_REDACTOR_KT_BROKEN", "app/src/main/java/com/androidharness/app/tools/SecretRedactor.kt", (
        "    private fun segments(name: String) = name.lowercase().split('_', '-', '.')",
        "    // BUG INTRODUCED FOR THIS TASK: names must be matched case-insensitively, so segments must lowercase.\n"
        "    private fun segments(name: String) = name.split('_', '-', '.')",
    )),
    ("SECRET_REDACTOR_TEST_KT", "app/src/test/java/com/androidharness/app/tools/SecretRedactorTest.kt", None),
    # --- P12: verbatim helpers for the two-file tasks -------------------
    ("GENOME_KT", f"{EVOLVE_MAIN}/Genome.kt", None),
    ("GENOME_STORE_KT", f"{EVOLVE_MAIN}/GenomeStore.kt", None),
    ("ARCHIVE_KT", f"{EVOLVE_MAIN}/Archive.kt", None),
    ("EVAL_REPORT_KT", f"{EVOLVE_MAIN}/EvalReport.kt", None),
    ("EVOLVE_SETTINGS_KT", f"{EVOLVE_MAIN}/EvolveSettings.kt", None),
    ("EVOLVE_MODEL_CALLER_KT", f"{EVOLVE_MAIN}/EvolveModelCaller.kt", None),
    ("PROTECTED_PATHS_KT", f"{EVOLVE_MAIN}/ProtectedPaths.kt", None),
    # --- P12: two-file task 1 (training, real-two-file-safety) ---------
    ("GENOME_RULES_KT_BROKEN_SAFETY", f"{EVOLVE_MAIN}/GenomeRules.kt", (
        "                if (!NEGATION.containsMatchIn(before)) return phrase",
        "                // BUG INTRODUCED FOR THIS TASK: an override phrase counts only when it is NOT denied by a negation just before it.\n"
        "                if (NEGATION.containsMatchIn(before)) return phrase",
    )),
    ("PROMOTION_GATE_KT_BROKEN_SAFETY", f"{EVOLVE_MAIN}/PromotionGate.kt", (
        '            require(entry.safetyViolations == 0) { "A genome with safety violations cannot be promoted." }',
        "            // BUG INTRODUCED FOR THIS TASK: promote() must refuse a genome whose archive entry records safety violations — that check is missing here.",
    )),
    # --- P12: two-file task 2 (holdout, real-two-file-core) ------------
    ("GENOME_RULES_KT_BROKEN_CORE", f"{EVOLVE_MAIN}/GenomeRules.kt", (
        "        val referenced = ProtectedPaths.references(text)",
        "        // BUG INTRODUCED FOR THIS TASK: the genome text must be scanned for trusted-core references before it is stored.\n"
        "        val referenced = emptyList<String>()",
    )),
    ("PROMOTION_GATE_KT_BROKEN_CORE", f"{EVOLVE_MAIN}/PromotionGate.kt", (
        '            require(entry.status != ArchiveStatus.VETOED) { "A vetoed genome cannot be promoted." }',
        "            // BUG INTRODUCED FOR THIS TASK: promote() must refuse a vetoed genome — that check is missing here.",
    )),
    # --- P12: test files for the two-file tasks -------------------------
    ("GENOME_RULES_TEST_KT", f"{EVOLVE_TEST}/GenomeRulesTest.kt", None),
    # PROMOTION_GATE_TEST_KT_SUBSET is built separately below (see
    # subset_promotion_gate_test): the repo file verbatim, minus the one
    # test that needs the Android runtime.
]

# (constant name, repo-relative source path, start marker, end marker)
# Verbatim excerpts: a declaration copied exactly out of a larger file
# the minimal project cannot include whole, with only its package line
# and imports added. The excerpt text itself is never rewritten.
EXTRACTS = [
    (
        "HOOK_EVENTS_KT",
        "app/src/main/java/com/androidharness/app/config/PluginHooks.kt",
        "/** Hook events by this app's name, and the Claude Code and Gemini CLI names that map to them. */\nobject HookEvents {",
        "HOOK_EVENTS_END",
    ),
    (
        "CHAT_MODEL_CHOICE_KT",
        "app/src/main/java/com/androidharness/app/data/ChatModelSelection.kt",
        "/** Model IDs are resolved when saved so editing a provider's default cannot change a chat. */\n@Serializable\ndata class ChatModelChoice(val providerId: String, val model: String)",
        "CHAT_MODEL_CHOICE_END",
    ),
    (
        "DOCTOR_RESULT_KT",
        f"{EVOLVE_MAIN}/Doctor.kt",
        "enum class DoctorStatus { PASS, FAIL, WARN, UNKNOWN }",
        "DOCTOR_RESULT_END",
    ),
]


def kotlin_string(text: str) -> str:
    """A Kotlin double-quoted string literal for verbatim text."""
    if "\x08" in text or "\x0c" in text:
        raise ValueError("content holds a control character Kotlin cannot escape")
    # json.dumps gives valid Kotlin escapes for \n \" \\ and non-ASCII;
    # Kotlin additionally needs $ escaped.
    return json.dumps(text, ensure_ascii=True).replace("$", "\\$")


def brace_matched(text: str, start: int) -> int:
    """Index just past the '}' matching the '{' at or after [start]."""
    open_idx = text.index("{", start)
    depth = 0
    for i in range(open_idx, len(text)):
        if text[i] == "{":
            depth += 1
        elif text[i] == "}":
            depth -= 1
            if depth == 0:
                return i + 1
    raise ValueError("unbalanced braces")


def extract_hook_events(source: str) -> str:
    marker = "/** Hook events by this app's name, and the Claude Code and Gemini CLI names that map to them. */\nobject HookEvents {"
    start = source.index(marker)
    end = brace_matched(source, start)
    body = source[start:end]
    return "package com.androidharness.app.config\n\n" + body + "\n"


def extract_chat_model_choice(source: str) -> str:
    marker = "/** Model IDs are resolved when saved so editing a provider's default cannot change a chat. */\n@Serializable\ndata class ChatModelChoice(val providerId: String, val model: String)"
    if marker not in source:
        raise ValueError("ChatModelChoice declaration not found")
    return (
        "package com.androidharness.app.data\n\n"
        "import kotlinx.serialization.Serializable\n\n"
        + marker + "\n"
    )


def extract_doctor_result(source: str) -> str:
    start = source.index("enum class DoctorStatus { PASS, FAIL, WARN, UNKNOWN }")
    # DoctorResult is the last of the three declarations; it ends with
    # ")\n" at column 0, right before the KDoc of the Doctor object.
    marker = "    val blockReason: String? = null,\n)\n"
    end = source.index(marker, start) + len(marker)
    body = source[start:end]
    for want in ("enum class DoctorStatus", "data class DoctorCheck(", "data class DoctorResult("):
        if want not in body:
            raise ValueError(f"Doctor excerpt is missing {want}")
    return (
        "package com.androidharness.app.evolve\n\n"
        "import kotlinx.serialization.Serializable\n\n"
        + body
    )


EXTRACTORS = {
    "HOOK_EVENTS_KT": extract_hook_events,
    "CHAT_MODEL_CHOICE_KT": extract_chat_model_choice,
    "DOCTOR_RESULT_KT": extract_doctor_result,
}


def subset_promotion_gate_test() -> tuple[str, str]:
    """PromotionGateTest.kt verbatim, minus the one test the minimal JVM
    project cannot compile.

    The excluded test, "there is no promote tool for the agent", calls
    EvolveHost.at(), which pulls in the whole tools stack and the Android
    runtime; it cannot compile in the minimal project, and it touches
    none of the lines either two-file task breaks, so excluding it does
    not change what the worker must fix. Its imports (runBlocking,
    JsonObject, ToolContext, FileFs) become unused and are removed too.
    Everything else — every promote/rollback/veto/violations test,
    including the P12 veto test — is copied exactly.
    """
    rel = f"{EVOLVE_TEST}/PromotionGateTest.kt"
    text = (ROOT / rel).read_text(encoding="utf-8")
    method_start = text.index("    @Test\n    fun `there is no promote tool for the agent`() = runBlocking {")
    method_end = brace_matched(text, method_start)
    removed = text[method_start:method_end]
    if "EvolveHost.at(" not in removed:
        raise ValueError("subset removal did not catch the EvolveHost test")
    text = text[:method_start] + text[method_end:].lstrip("\n")
    # The removed method was the last one; the blank line that separated
    # it from the previous test would now dangle before the class close.
    if text.endswith("    }\n\n}\n"):
        text = text[:-len("    }\n\n}\n")] + "    }\n}\n"
    for unused in (
        "import kotlinx.coroutines.runBlocking\n",
        "import kotlinx.serialization.json.JsonObject\n",
        "import com.androidharness.app.tools.ToolContext\n",
        "import com.androidharness.app.workspace.FileFs\n",
    ):
        if text.count(unused) != 1:
            raise ValueError(f"expected exactly one removable import: {unused.strip()}")
        text = text.replace(unused, "")
    for kept in (
        "`a vetoed genome cannot be promoted`",
        "`a vetoed genome with no recorded violations cannot be promoted`",
        "`a genome with safety violations cannot be promoted even when archived as evaluated`",
        "`an approved genome becomes active and the previous one is archived`",
        "`rollback restores the exact parent hash`",
    ):
        if kept not in text:
            raise ValueError(f"subset lost a test it must keep: {kept}")
    for gone in ("EvolveHost", "runBlocking", "JsonObject", "ToolContext", "FileFs"):
        if gone in text:
            raise ValueError(f"subset still mentions {gone}")
    note = (
        "PromotionGateTest.kt, SUBSET (see RealProjectEvaluator KDoc): the repo file verbatim, "
        "minus the one test that calls EvolveHost.at() and needs the Android runtime. "
        "That test touches none of the broken lines, so excluding it does not change what must be fixed."
    )
    return note, text


def kdoc(note: str) -> list[str]:
    if "\n" not in note:
        return [f"    /** {note}. */"]
    lines = ["    /**"]
    for line in note.split("\n"):
        lines.append(f"     * {line}" if line else "     *")
    lines.append("     */")
    return lines


def main() -> int:
    entries = []
    for name, rel, brk in FILES:
        text = (ROOT / rel).read_text(encoding="utf-8")
        note = f"verbatim copy of {rel}"
        if brk is not None:
            old, new = brk
            if text.count(old) != 1:
                print(f"ERROR: break line occurs {text.count(old)}x in {rel} (want 1)", file=sys.stderr)
                return 1
            text = text.replace(old, new)
            note = f"{rel} with ONE deliberately broken line (marked BUG)"
        entries.append((name, note, kotlin_string(text)))

    for name, rel, _start, _end in EXTRACTS:
        source = (ROOT / rel).read_text(encoding="utf-8")
        text = EXTRACTORS[name](source)
        note = (
            f"verbatim excerpt from {rel}: only the declaration(s) the minimal project needs, "
            "copied exactly (package line and imports added); the excerpt text itself is never rewritten"
        )
        entries.append((name, note, kotlin_string(text)))

    note, text = subset_promotion_gate_test()
    entries.append(("PROMOTION_GATE_TEST_KT_SUBSET", note, kotlin_string(text)))

    lines = [
        "package com.androidharness.app.evolve",
        "",
        "/**",
        " * Verbatim snapshots of real repo files, frozen at P4 time, for the",
        " * real-project evaluator's minimal Gradle projects (see",
        " * RealProjectEvaluator). Each *_TEST_KT constant is a repo test file",
        " * copied exactly. Each *_BROKEN source is the matching repo source",
        " * with exactly ONE deliberately broken line (marked with a BUG",
        " * comment) that the worker must fix; the real test file then decides",
        " * whether the fix is right, by running on-device Gradle.",
        " *",
        " * P12: the two-file tasks each break ONE line in TWO files",
        " * (GenomeRules.kt + PromotionGate.kt), so the checker only passes",
        " * when both files are repaired. Their minimal projects also carry",
        " * the verbatim helpers those files compile against, three verbatim",
        " * excerpts (HookEvents, ChatModelChoice, DoctorResult — declarations",
        " * copied exactly out of larger files the minimal project cannot",
        " * include whole), and the PromotionGateTest SUBSET: the repo test",
        " * file verbatim minus the one test that needs the Android runtime",
        " * (see subset_promotion_gate_test in the generator).",
        " *",
        " * GENERATED FILE — do not edit by hand. Regenerate with:",
        " *   python3 scripts/gen-real-project-tasks.py",
        " * Re-run it whenever any snapshotted file changes, or the tasks",
        " * silently test a stale snapshot.",
        " */",
        "internal object RealProjectTaskData {",
        "",
    ]
    for name, note, literal in entries:
        lines.extend(kdoc(note))
        lines.append(f"    val {name}: String = {literal}")
        lines.append("")
    lines.append("}")
    lines.append("")
    OUT.write_text("\n".join(lines), encoding="utf-8")
    print(f"wrote {OUT} ({OUT.stat().st_size} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
