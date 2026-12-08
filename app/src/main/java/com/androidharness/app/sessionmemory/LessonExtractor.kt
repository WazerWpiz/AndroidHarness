package com.androidharness.app.sessionmemory

import com.androidharness.app.evolve.EvolveModelCaller
import com.androidharness.app.evolve.EvolveRole
import com.androidharness.app.evolve.validateLessonText

/**
 * Automatic lesson extraction (Part A): one plain model completion
 * over a finished session's trace, never an agent run, never
 * blocking the chat. Best-effort throughout — no model configured,
 * a failed call, or an unparseable answer all mean "no lessons",
 * silently: no toast, no error.
 *
 * The model is asked through [EvolveModelCaller] with the PROPOSER
 * role: the proposer is the role that reads lessons, and when no
 * proposer model is configured the caller falls back to the app's
 * active provider and model — the run's model in the common case.
 * Parsed lessons still pass [validateLessonText] (the same safety
 * net as the templated P15 lessons), so a model-written lesson can
 * never carry a veto word or an override phrase into the store.
 */
object LessonExtractor {

    /** One lesson per line, at most; each lesson at most this long. */
    const val MAX_LESSONS = 3
    const val MAX_LESSON_CHARS = 280
    /** Transcript budget for the extraction prompt. */
    const val MAX_TRANSCRIPT_CHARS = 12_000

    private const val SYSTEM_PROMPT =
        "You extract lessons from a coding-assistant session transcript. " +
            "Write 1 to 3 short lessons: what worked, a correction the user gave, " +
            "or the right command or tool sequence. One lesson per line, each line " +
            "starting with \"- \". Keep each lesson concrete and specific — name the " +
            "file, tool, or command it is about. Skip greetings and small talk. " +
            "If nothing in the transcript is worth remembering, reply with just NONE."

    /**
     * The transcript the model sees: prompts, answers, tool calls and
     * results, file edits, approvals and errors, newest last, capped
     * at [MAX_TRANSCRIPT_CHARS]. System messages carry no lesson
     * signal and are left out.
     */
    fun buildTranscript(
        events: List<SessionTraceRecorder.TraceEvent>,
        maxChars: Int = MAX_TRANSCRIPT_CHARS,
    ): String {
        val out = StringBuilder()
        for (event in events) {
            val line = when (event.kind) {
                SessionTraceRecorder.KIND_PROMPT -> "User: ${event.text}"
                SessionTraceRecorder.KIND_ANSWER -> "Assistant: ${event.text}"
                SessionTraceRecorder.KIND_TOOL_CALL ->
                    "Tool call: ${event.tool}(${event.args})"
                SessionTraceRecorder.KIND_TOOL_RESULT ->
                    "Tool result (${event.tool}): ${event.text}"
                SessionTraceRecorder.KIND_FILE_EDIT ->
                    "File edit: ${event.path} +${event.added} -${event.removed}"
                SessionTraceRecorder.KIND_APPROVAL -> "Approval: ${event.text}"
                SessionTraceRecorder.KIND_ERROR -> "Error: ${event.text}"
                else -> continue
            }
            if (out.isNotEmpty()) out.append('\n')
            out.append(line.take(MAX_TRANSCRIPT_CHARS))
            if (out.length >= maxChars) break
        }
        return out.toString().take(maxChars)
    }

    /**
     * The model's answer into 1–3 lessons: numbered or bulleted
     * lines, or a single bare line. A line is kept only when it
     * passes the lesson safety check; "NONE" means no lessons.
     */
    fun parseLessons(text: String): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.equals("NONE", ignoreCase = true)) return emptyList()
        val lines = trimmed.lines()
        // Only marked lines count: a bare prose sentence is not a
        // lesson, even when it is the whole answer. The prompt asks
        // for "- " lines, so a model that follows it is never lost.
        val candidates = lines.mapNotNull { line ->
            val stripped = line.trim()
                .removePrefix("- ").removePrefix("* ").removePrefix("• ")
                .replace(Regex("^\\d+[.)]\\s*"), "")
            if (stripped == line.trim()) null else stripped
        }
        val lessons = mutableListOf<String>()
        for (candidate in candidates) {
            if (lessons.size >= MAX_LESSONS) break
            val clean = candidate.replace('\n', ' ').replace(Regex("\\s+"), " ")
                .trim().take(MAX_LESSON_CHARS)
            if (clean.isBlank() || clean.equals("NONE", ignoreCase = true) ||
                clean.equals("none.", ignoreCase = true)) continue
            if (lessons.any { it.equals(clean, ignoreCase = true) }) continue
            runCatching { validateLessonText(clean) }.onFailure { continue }
            lessons += clean
        }
        return lessons
    }

    /**
     * One plain completion over the trace; empty on any failure.
     * The caller decides which events to pass (the coordinator
     * passes only the slice since the last extraction).
     */
    suspend fun extract(
        caller: EvolveModelCaller,
        events: List<SessionTraceRecorder.TraceEvent>,
        maxOutputTokens: Int = 1024,
    ): List<String> {
        val transcript = buildTranscript(events)
        if (transcript.isBlank()) return emptyList()
        if (!events.any { it.isToolActivity() }) return emptyList()
        return runCatching {
            val result = caller.complete(
                role = EvolveRole.PROPOSER,
                system = SYSTEM_PROMPT,
                user = transcript,
                maxOutputTokens = maxOutputTokens,
            )
            parseLessons(result.text)
        }.getOrDefault(emptyList())
    }
}
