package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.HarnessProvider
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.effectiveApiKey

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

    /**
     * Parses Writer/Critic replies into drafts. A draft whose content exceeds
     * [MAX_CONTENT_CHARS] is discarded whole — never truncated: a truncated
     * draft would reach the Editor as if it were the complete file, and the
     * file tail would be silently overwritten. One oversized draft poisons
     * the whole reply (no drafts at all), so the caller falls back to the
     * Unparseable path — one Writer retry, then the Editor working alone
     * from the file on disk — instead of applying a partial set with one
     * file silently missing. See [oversizedWarning] for the visible warning.
     */
    fun parse(text: String): List<DualModelDraft> {
        val (drafts, oversized) = scan(text)
        return if (oversized.isEmpty()) drafts else emptyList()
    }

    /**
     * Bracketed warning for a reply that contained a draft too large to use,
     * in the codebase's `[truncated N chars of X]` marker style (see
     * ContextHygiene, MemoryNotes). Null when no draft exceeds the cap. The
     * oversized draft is discarded, not truncated, so the warning — not a
     * partial file — is what the user sees.
     */
    fun oversizedWarning(text: String): String? {
        val oversized = scan(text).oversized
        if (oversized.isEmpty()) return null
        val detail = oversized.joinToString("; ") { (path, length) -> "$path ($length chars)" }
        return "[draft too large: $detail, over the $MAX_CONTENT_CHARS-char limit; draft discarded, not truncated]"
    }

    /** One scan of the fenced blocks: usable drafts plus oversized paths. */
    private fun scan(text: String): ScanResult {
        val drafts = mutableListOf<DualModelDraft>()
        val oversized = mutableListOf<Pair<String, Int>>()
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
            val body = content.trim()
            if (body.length > MAX_CONTENT_CHARS) {
                oversized += clean to body.length
                continue
            }
            if (body.isEmpty() || !seen.add(clean)) continue
            drafts += DualModelDraft(clean, body)
        }
        return ScanResult(drafts, oversized)
    }

    private data class ScanResult(val drafts: List<DualModelDraft>, val oversized: List<Pair<String, Int>>)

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
    /** The Writer says no file needs changing: the run answers directly, no chain. */
    data object NoFile : DualModelWriterOutcome
}

object DualModelDecisions {
    /**
     * A Writer reply is short prose, not a broken draft, when it is under
     * this many characters (trimmed). The two real cases from Kazaya's phone
     * (2026-12-07) are far shorter: "Saya adalah model AI dari
     * freeapillm.com" (39) and "Hi! How can I help you? 😊" (26).
     */
    const val MAX_PROSE_NOFILE_CHARS = 500

    /** A line that starts a file draft ("File: ..." / "Path: ..."), case-insensitive. */
    private val fileLineStart = Regex("^(?:file|path)\\s*:", RegexOption.IGNORE_CASE)

    fun decideWriterOutcome(result: Result<String>): DualModelWriterOutcome {
        val text = result.getOrElse { return DualModelWriterOutcome.Failed(it.message ?: "Writer failed") }
        if (text.isBlank()) return DualModelWriterOutcome.Failed("Writer returned no text")
        if (isNoFile(text)) return DualModelWriterOutcome.NoFile
        if (DualModelRefusal.looksLikeRefusal(text)) return DualModelWriterOutcome.Refused
        val drafts = DualModelDraftParser.parse(text)
        if (drafts.isNotEmpty()) return DualModelWriterOutcome.Drafts(drafts)
        return if (isShortProse(text)) DualModelWriterOutcome.NoFile
        else DualModelWriterOutcome.Unparseable
    }

    /**
     * Short prose with no fenced code block and no File:/Path: line: the
     * Writer answered in words instead of writing a file — a greeting, an
     * identity statement, a short answer. That is not a broken draft, so it
     * is NoFile, not Unparseable: the run answers directly as a normal
     * single-model reply, with no retry, no raw dump, and no Critic/Editor
     * chain. A fenced block that failed to parse, a File: line with no
     * block, or long prose (>= [MAX_PROSE_NOFILE_CHARS] chars) stay
     * Unparseable: the Writer tried to write a file and failed, so the
     * single retry still applies.
     *
     * Honest limit: a Writer that writes a prose explanation without code
     * for a real file task also lands here — but today that case ends in
     * Editor-alone with no draft, so capability does not shrink, only the
     * display gets cleaner.
     */
    fun isShortProse(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length >= MAX_PROSE_NOFILE_CHARS) return false
        if (trimmed.contains("```")) return false
        if (trimmed.lines().any { fileLineStart.containsMatchIn(it.trim()) }) return false
        return true
    }

    /**
     * Exactly one line "NO_FILE" (case-insensitive, one trailing period
     * allowed): the Writer declares no file needs creating or changing.
     * Anything longer — prose, an explanation, a draft — is not NO_FILE.
     */
    fun isNoFile(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.equals("NO_FILE", ignoreCase = true) ||
            trimmed.equals("NO_FILE.", ignoreCase = true)
    }

    /**
     * What the Critic did with the Writer's drafts. A Corrected answer wins
     * over prose: drafts are parsed first, so a Critic that fixes code is
     * used even when it also writes an explanation. A plain "OK" (or "Oke")
     * approves the Writer's drafts. Anything else — failure, refusal, prose
     * without drafts — is Unusable, and the caller keeps the Writer's
     * drafts: the Critic never blocks a run.
     */
    fun decideCriticOutcome(result: Result<String>, originalDrafts: List<DualModelDraft>): DualModelCriticOutcome {
        val text = result.getOrElse { return DualModelCriticOutcome.Unusable }
        if (text.isBlank()) return DualModelCriticOutcome.Unusable
        if (DualModelRefusal.looksLikeRefusal(text)) return DualModelCriticOutcome.Unusable
        val drafts = DualModelDraftParser.parse(text)
        if (drafts.isNotEmpty()) return DualModelCriticOutcome.Corrected(mergeDrafts(originalDrafts, drafts))
        val trimmed = text.trim().lowercase()
        val ok = trimmed == "ok" || trimmed == "ok." || trimmed == "oke" || trimmed == "oke." ||
            ((trimmed.startsWith("ok") || trimmed.startsWith("oke")) && trimmed.length <= 120 && !trimmed.contains("```"))
        return if (ok) DualModelCriticOutcome.Approved else DualModelCriticOutcome.Unusable
    }

    /**
     * Critic drafts replace the Writer's draft for the same path; untouched paths keep the Writer's.
     * A correction for a path the Writer never drafted is dropped: the Critic reviews drafts,
     * it cannot invent a new target file — those drafts would otherwise reach the Editor as
     * final targets and trio mode could create a file nobody asked for.
     */
    fun mergeDrafts(original: List<DualModelDraft>, corrected: List<DualModelDraft>): List<DualModelDraft> {
        val byPath = original.associateBy { it.path }.toMutableMap()
        for (draft in corrected) {
            if (draft.path !in byPath) continue
            byPath[draft.path] = draft
        }
        return original.map { it.path }.take(DualModelDraftParser.MAX_DRAFTS).mapNotNull { byPath[it] }
    }

    /** Short model name for the "written by / applied by" label. */
    fun shortName(model: String): String = model.substringAfterLast('/').takeIf { it.isNotBlank() } ?: model
}

/** The exact words each side of a dual-model run gets. */
object DualModelPrompts {
    fun writerSystem(): String = """
        You write code. You have no tools and cannot read or change any file.
        If the request does not need to create or change any file at all — a greeting, a question, an explanation — reply with exactly one line:
        NO_FILE
        No code block, no explanation, nothing else.
        Otherwise, write the complete new content of every file the task needs, one fenced
        code block per file. Before each block, write exactly one line:
        File: <workspace-relative path>
        Example:
        File: app/src/main/java/com/example/Foo.kt
        ```kotlin
        package com.example
        ...
        ```
        Rules: full file content in each block, never a diff or a snippet;
        never invent a path the user did not ask about; if the task needs a file but is unclear,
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

    /**
     * Retry after an unreadable draft: remind the format, and show the failed
     * output (bounded) so the model can see its own mistake.
     */
    fun writerRetrySystem(firstOutput: String): String = """
        Your previous reply could not be read as file drafts. Write it again,
        exactly in this format and nothing else:
        File: <workspace-relative path>
        ```<language>
        <complete new content of the file>
        ```
        One fenced block per file, full content in each block, no explanation
        outside the blocks. If no file needs changing at all, reply with exactly
        one line instead: NO_FILE
        Your previous reply was:
        ${firstOutput.take(2_000)}
    """.trimIndent()

    /** The Critic reviews drafts only: no tools, no file access of its own. */
    fun criticSystem(): String = """
        You review code drafts. You have no tools and cannot read or change any file.
        The user request, the Writer's draft, and the current content of each target
        file are in the next message. If the draft is correct and complete, reply
        with exactly one line: OK
        If anything is wrong, incomplete, or would break the existing file, return
        the corrected draft in the same format the Writer used:
        File: <workspace-relative path>
        ```<language>
        <complete new content of the file>
        ```
        Only include files you actually change; untouched files keep the Writer's
        draft. No explanation outside the blocks.
    """.trimIndent()

    /** One user message carrying the request, the draft, and the files on disk now. */
    fun criticMessages(userText: String, drafts: List<DualModelDraft>, fileContents: Map<String, String>): List<ChatMessage> {
        val text = buildString {
            appendLine("User request: $userText")
            appendLine()
            appendLine("Writer's draft:")
            for (draft in drafts) {
                appendLine("--- File: ${draft.path} ---")
                appendLine(draft.content)
                appendLine("--- end of ${draft.path} ---")
            }
            for ((path, content) in fileContents) {
                appendLine()
                appendLine("Current content of $path:")
                appendLine("```")
                appendLine(content)
                appendLine("```")
            }
        }
        return listOf(ChatMessage(role = Role.USER, text = text.toString()))
    }

    /** Visible text of parsed drafts, shown in the chat so the user can see what the Writer wrote. */
    fun writerDraftVisibleText(header: String, drafts: List<DualModelDraft>): String = buildString {
        appendLine(header)
        for (draft in drafts) {
            appendLine()
            appendLine("File: ${draft.path}")
            appendLine("```")
            appendLine(draft.content)
            appendLine("```")
        }
    }.trimEnd()

    /** Visible text of an unreadable Writer reply: the raw output, bounded, so the failure is diagnosable. */
    fun writerRawVisibleText(header: String, rawText: String): String =
        "$header\n\n" + rawText.take(DualModelChain.MAX_VISIBLE_RAW_CHARS)
}

/** One resolved text-role slot in a dual/trio chain: provider, model, key. */
data class DualRoleChoice(val provider: ProviderConfig, val model: String, val apiKey: String)

sealed interface DualRoleResolution {
    data class Resolved(val choice: DualRoleChoice) : DualRoleResolution
    data object NoProvider : DualRoleResolution
    data class NoKey(val providerName: String) : DualRoleResolution
}

/**
 * The single shared resolution path for every text role in a dual/trio
 * chain (Writer, Critic). A slot without a provider falls back to the
 * active provider, keeping its model override; a slot without a model keeps
 * the provider's default model. The Editor's provider/model/key stay in the
 * run flow (entangled with planning/retry), but its tool-capability check
 * goes through [editorToolsSupported] here so the rule lives in one place.
 */
object DualRoleResolver {
    fun resolve(
        slotProviderId: String?,
        slotModel: String?,
        providers: List<ProviderConfig>,
        activeProvider: ProviderConfig?,
        harnessApiKey: String?,
        apiKeyFor: (String) -> String?,
    ): DualRoleResolution {
        val provider = slotProviderId?.let { id -> providers.firstOrNull { it.id == id } }
            ?: activeProvider ?: return DualRoleResolution.NoProvider
        val model = slotModel?.takeIf { it.isNotBlank() } ?: provider.model
        val key = if (provider.id == HarnessProvider.ID) harnessApiKey.orEmpty()
        else provider.effectiveApiKey(apiKeyFor(provider.id))
        if (key.isBlank()) return DualRoleResolution.NoKey(provider.name.toString())
        return DualRoleResolution.Resolved(DualRoleChoice(provider, model, key))
    }

    /** True unless the catalog positively reports this model as tool-less. */
    fun editorToolsSupported(tools: Boolean?): Boolean = tools != false
}

/** What one Writer attempt (plus its single retry) produced, and the raw text to show. */
data class DualModelWriterRun(val outcome: DualModelWriterOutcome, val rawText: String)

/** What the Critic did with the Writer's drafts. */
sealed interface DualModelCriticOutcome {
    /** The draft is fine as-is. */
    data object Approved : DualModelCriticOutcome
    /** Use these drafts instead (merged with the Writer's by path). */
    data class Corrected(val drafts: List<DualModelDraft>) : DualModelCriticOutcome
    /** Critic failed, refused, or answered unreadably: keep the Writer's drafts. */
    data object Unusable : DualModelCriticOutcome
}

data class DualModelCriticRun(val outcome: DualModelCriticOutcome, val drafts: List<DualModelDraft>)

/**
 * The role chain, as pure suspend orchestration over an injected no-tools
 * completion call. The caller supplies the model call; this decides retries
 * and fallbacks so every mode (dual, trio) runs the same steps. The Writer
 * gets exactly one retry, only on Unparseable: a refusal is not a format
 * problem, so retrying it would only burn tokens.
 */
object DualModelChain {
    /** Current file content sent to the Critic, per file. */
    const val MAX_CRITIC_FILE_CHARS = 8_000
    /** Raw Writer output shown in the chat when a draft cannot be read. */
    const val MAX_VISIBLE_RAW_CHARS = 4_000

    suspend fun runWriterWithRetry(
        system: String,
        messages: List<ChatMessage>,
        call: suspend (system: String, messages: List<ChatMessage>) -> Result<String>,
    ): DualModelWriterRun {
        val first = call(system, messages)
        val firstText = first.getOrNull().orEmpty()
        val firstOutcome = DualModelDecisions.decideWriterOutcome(first)
        if (firstOutcome !is DualModelWriterOutcome.Unparseable) {
            return DualModelWriterRun(firstOutcome, firstText)
        }
        val retry = call(DualModelPrompts.writerRetrySystem(firstText), messages)
        val retryText = retry.getOrNull().orEmpty()
        val retryOutcome = DualModelDecisions.decideWriterOutcome(retry)
        return DualModelWriterRun(retryOutcome, withOversizeWarning(retryOutcome, retryText))
    }

    /**
     * When the final Writer attempt failed because a draft was too large, the
     * warning goes first in the raw text the chat shows for an unreadable
     * draft — otherwise the user would only see the start of a huge code
     * dump and never learn the draft was discarded for its size.
     */
    private fun withOversizeWarning(outcome: DualModelWriterOutcome, rawText: String): String {
        if (outcome !is DualModelWriterOutcome.Unparseable) return rawText
        val warning = DualModelDraftParser.oversizedWarning(rawText) ?: return rawText
        return "$warning\n\n$rawText"
    }

    suspend fun runCritic(
        system: String,
        messages: List<ChatMessage>,
        originalDrafts: List<DualModelDraft>,
        call: suspend (system: String, messages: List<ChatMessage>) -> Result<String>,
    ): DualModelCriticRun {
        val outcome = DualModelDecisions.decideCriticOutcome(call(system, messages), originalDrafts)
        return when (outcome) {
            DualModelCriticOutcome.Approved -> DualModelCriticRun(outcome, originalDrafts)
            is DualModelCriticOutcome.Corrected -> DualModelCriticRun(outcome, outcome.drafts)
            DualModelCriticOutcome.Unusable -> DualModelCriticRun(outcome, originalDrafts)
        }
    }
}
