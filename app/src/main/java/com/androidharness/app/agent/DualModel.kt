package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role

/**
 * Two models, one Code task (dual-model mode, Code chat only).
 *
 * The Writer writes text/code with NO tools at all, so a free model without
 * tool calling can still do coding work. The Editor is tool-capable and only
 * applies the Writer's draft to files through the existing edit tools; it
 * never writes from scratch. The toggle defaults OFF: with it off, a Code
 * run is exactly the old single-model run.
 *
 * This file is pure logic (no Android, no network): the parser, the refusal
 * heuristic, the prompts and the routing decisions, so all of it is covered
 * by plain JVM unit tests. The actual model call lives in [DualModelWriter].
 */
data class DualModelDraft(val path: String, val content: String)

/**
 * Tolerant parsing of a Writer reply into file drafts.
 *
 * Accepted shapes (the writer prompt asks for the first one):
 * - a `File: <workspace-relative path>` (or `Path:`) line, then a fenced
 *   code block with the file's full new content;
 * - a fenced block whose info string carries the path, e.g.
 *   ```kotlin app/src/main/java/com/example/Foo.kt;
 * - a `// path: <path>` / `# path: <path>` comment as the first line inside
 *   the block (stripped from the content).
 *
 * A block with no recoverable path is skipped; when no block yields a path
 * the result is empty and the caller falls back to single-model mode.
 * Paths are workspace-relative only: absolute paths and `..` are rejected,
 * and the edit tools re-check them before anything is written.
 */
object DualModelDraftParser {
    const val MAX_DRAFTS = 5
    const val MAX_CONTENT_CHARS = 100_000

    private val fence = Regex("```([^`\n]*)\n(.*?)```", RegexOption.DOT_MATCHES_ALL)
    private val fileLine = Regex("^(?:File|Path|FILE|PATH)\\s*:\\s*(.+?)\\s*$")
    private val pathToken = Regex("[\\w\\-.]+(?:/[\\w\\-.]+)+\\.[A-Za-z0-9]+")
    private val pathComment = Regex("^(?://|#|<!--)\\s*[Pp]ath\\s*:\\s*(.+?)\\s*(?:-->)?\\s*$")

    fun parse(text: String): List<DualModelDraft> {
        val drafts = mutableListOf<DualModelDraft>()
        val seen = mutableSetOf<String>()
        for (match in fence.findAll(text)) {
            if (drafts.size >= MAX_DRAFTS) break
            val info = match.groupValues[1].trim()
            var content = match.groupValues[2]
            val before = text.substring(0, match.range.first).lines()
                .map { it.trim() }.filter { it.isNotEmpty() }.takeLast(3)
            var path = before.firstNotNullOfOrNull { fileLine.find(it)?.groupValues?.get(1)?.let(::cleanPath) }
                ?: pathToken.find(info)?.value?.let(::cleanPath)
            if (path == null) {
                val lines = content.lines()
                val first = lines.firstOrNull { it.isNotBlank() }?.trim()
                val commented = first?.let { pathComment.find(it)?.groupValues?.get(1)?.let(::cleanPath) }
                if (commented != null) {
                    path = commented
                    content = lines.dropWhile { it.isBlank() }.drop(1).joinToString("\n")
                }
            }
            val clean = path ?: continue
            val body = content.trim().take(MAX_CONTENT_CHARS)
            if (body.isEmpty() || !seen.add(clean)) continue
            drafts += DualModelDraft(clean, body)
        }
        return drafts
    }

    /** Workspace-relative path, or null when the raw value cannot be a target. */
    fun cleanPath(raw: String): String? {
        val path = raw.trim().trim('`', '"', '\'').removePrefix("./").trim()
        if (path.isEmpty() || path.startsWith("/") || path.startsWith("\\")) return null
        if (path.split('/').any { it == ".." || it.isEmpty() }) return null
        if (!path.contains('/') && !path.contains('.')) return null
        return path
    }
}

/**
 * Heuristic refusal check for a Writer reply. A refusal never carries code,
 * so any fenced block disqualifies it, and a refusal is short. This is a
 * heuristic, not a guarantee: a provider can always refuse in words this
 * list does not know, and then the draft simply fails to parse and the
 * Editor takes the task alone.
 */
object DualModelRefusal {
    private const val MAX_REFUSAL_CHARS = 1_000
    private val phrases = listOf(
        "i'm sorry", "i am sorry", "i can't", "i cannot", "i'm unable", "i am unable",
        "unable to help", "cannot help", "can't help", "as an ai", "as a language model",
        "maaf", "tidak bisa", "tidak dapat", "saya tidak mampu",
    )

    fun looksLikeRefusal(text: String): Boolean {
        if (text.contains("```")) return false
        val lower = text.trim().lowercase()
        if (lower.isEmpty() || lower.length > MAX_REFUSAL_CHARS) return false
        return phrases.any { lower.contains(it) }
    }
}

/** What the Writer call produced, and what the run should do with it. */
sealed interface DualModelWriterOutcome {
    data class Drafts(val drafts: List<DualModelDraft>) : DualModelWriterOutcome
    data object Refused : DualModelWriterOutcome
    data object Unparseable : DualModelWriterOutcome
    data class Failed(val message: String) : DualModelWriterOutcome
}

object DualModelDecisions {
    fun decideWriterOutcome(result: Result<String>): DualModelWriterOutcome {
        val text = result.getOrElse { return DualModelWriterOutcome.Failed(it.message ?: "Writer failed") }
        if (text.isBlank()) return DualModelWriterOutcome.Failed("Writer returned no text")
        if (DualModelRefusal.looksLikeRefusal(text)) return DualModelWriterOutcome.Refused
        val drafts = DualModelDraftParser.parse(text)
        return if (drafts.isEmpty()) DualModelWriterOutcome.Unparseable
        else DualModelWriterOutcome.Drafts(drafts)
    }

    /** Short model name for the "written by / applied by" label. */
    fun shortName(model: String): String = model.substringAfterLast('/').takeIf { it.isNotBlank() } ?: model
}

/** The exact words each side of a dual-model run gets. */
object DualModelPrompts {
    fun writerSystem(): String = """
        You write code. You have no tools and cannot read or change any file.
        Write the complete new content of every file the task needs, one fenced
        code block per file. Before each block, write exactly one line:
        File: <workspace-relative path>
        Example:
        File: app/src/main/java/com/example/Foo.kt
        ```kotlin
        package com.example
        ...
        ```
        Rules: full file content in each block, never a diff or a snippet;
        never invent a path the user did not ask about; if the task is unclear,
        write the most reasonable complete file and say so in one short line
        after the blocks. No preamble, no explanation before the first File line.
    """.trimIndent()

    /**
     * Writer messages: the recent turn history (bounded, latest last) plus
     * the current request. Tool results and system notes are left out; the
     * Writer only needs what was asked and what was already said.
     */
    fun writerMessages(userText: String, history: List<ChatMessage>): List<ChatMessage> {
        val kept = history.filter { it.role == Role.USER || it.role == Role.ASSISTANT }
            .takeLast(6).map { it.copy(text = it.text.take(800)) }
        return kept + ChatMessage(role = Role.USER, text = userText)
    }

    /**
     * The instruction the Editor receives as a system message, invisible in
     * the chat list but part of the run history. The Editor must apply the
     * draft, not write from scratch: read each target file first, then apply
     * with the edit tools, changing as little as possible when the draft does
     * not match the file on disk.
     */
    fun editorInstruction(userText: String, drafts: List<DualModelDraft>, writerName: String): String = buildString {
        appendLine("[Dua model] This task is split: $writerName wrote the draft below, you apply it to files.")
        appendLine("User request: $userText")
        appendLine("Apply each draft, do not write from scratch:")
        for (draft in drafts) {
            appendLine("--- File: ${draft.path} ---")
            appendLine(draft.content)
            appendLine("--- end of ${draft.path} ---")
        }
        appendLine("Steps: 1) read_file each target first to see what is on disk now.")
        appendLine("2) Apply the draft with write_file or edit_file, adjusting as little as possible when it does not match the file.")
        appendLine("3) Change no other file. 4) Reply with one short line per file saying what changed.")
    }

    /** Short follow-up for the single Editor retry: the draft is still in history. */
    fun editorRetryText(): String =
        "The previous Editor attempt failed or was refused. Try again: apply the draft in the system message above with the edit tools. Do not write from scratch."
}
