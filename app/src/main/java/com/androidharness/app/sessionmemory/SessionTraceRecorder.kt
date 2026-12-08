package com.androidharness.app.sessionmemory

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * One JSONL trace per session (Part A, session memory): prompt,
 * answer, tool calls, tool results, file edits, approvals and
 * tokens, under `session-traces/<sessionId>.jsonl` in filesDir.
 * Local only, durable, one source for lesson extraction and for
 * debugging what a session actually did.
 *
 * Light on purpose (8 GB phone): every text field is capped, each
 * file is capped at [MAX_FILE_BYTES] (oldest lines dropped), and
 * only the [MAX_SESSIONS] most recently touched sessions are kept.
 * Every method is best-effort — a trace failure never throws into
 * the chat path; it is swallowed here.
 */
class SessionTraceRecorder(private val dir: File) {

    private val json = Json { ignoreUnknownKeys = true }

    /** One recorded line, as read back from a trace file. */
    data class TraceEvent(
        val kind: String,
        val timestamp: Long = 0L,
        val text: String = "",
        val tool: String = "",
        val args: String = "",
        val outputTokens: Int = 0,
        val path: String = "",
        val added: Long = 0L,
        val removed: Long = 0L,
        /** Tool calls carried by an answer event, name + args preview each. */
        val tools: List<Pair<String, String>> = emptyList(),
    ) {
        /** True for the kinds that mean the session did tool work (extraction gate). */
        fun isToolActivity(): Boolean = kind == KIND_TOOL_CALL || kind == KIND_FILE_EDIT
    }

    /** A persisted chat message, as one or two trace lines. */
    @Synchronized
    fun recordMessage(sessionId: String, message: ChatMessage) {
        runCatching {
            val file = traceFile(sessionId) ?: return
            val lines = mutableListOf<String>()
            when {
                message.isError -> lines += event(
                    kind = KIND_ERROR, timestamp = message.createdAt,
                    text = message.text,
                )
                message.role == Role.USER -> lines += event(
                    kind = KIND_PROMPT, timestamp = message.createdAt,
                    text = message.text,
                )
                message.role == Role.TOOL -> lines += event(
                    kind = KIND_TOOL_RESULT, timestamp = message.createdAt,
                    text = message.text, tool = message.toolName.orEmpty(),
                )
                message.role == Role.ASSISTANT -> {
                    message.toolCalls.forEach { call ->
                        lines += event(
                            kind = KIND_TOOL_CALL, timestamp = message.createdAt,
                            tool = call.name, args = call.argumentsJson,
                        )
                    }
                    if (message.text.isNotBlank()) {
                        lines += event(
                            kind = KIND_ANSWER, timestamp = message.createdAt,
                            text = message.text, outputTokens = message.outputTokens,
                            tools = message.toolCalls.map { it.name to it.argumentsJson },
                        )
                    }
                }
                message.role == Role.SYSTEM -> lines += event(
                    kind = KIND_SYSTEM, timestamp = message.createdAt,
                    text = message.text,
                )
                else -> lines += event(
                    kind = KIND_SYSTEM, timestamp = message.createdAt,
                    text = message.text,
                )
            }
            if (lines.isNotEmpty()) appendLines(file, lines)
        }
    }

    /** One file edit, with its measured line counts. */
    @Synchronized
    fun recordFileEdit(sessionId: String, relPath: String, added: Long, removed: Long) {
        runCatching {
            val file = traceFile(sessionId) ?: return
            appendLines(file, listOf(event(
                kind = KIND_FILE_EDIT, timestamp = System.currentTimeMillis(),
                path = relPath, added = added, removed = removed,
            )))
        }
    }

    /**
     * One approval decision: "plan_approved" / "plan_discarded" for
     * the plan card, "tool_approved" / "tool_denied" for a tool call.
     * [detail] carries the tool name for tool approvals, else "".
     */
    @Synchronized
    fun recordApproval(sessionId: String, kind: String, detail: String = "") {
        runCatching {
            val file = traceFile(sessionId) ?: return
            appendLines(file, listOf(event(
                kind = KIND_APPROVAL, timestamp = System.currentTimeMillis(),
                text = kind, tool = detail,
            )))
        }
    }

    /** Every event in a session's trace, oldest first. Corrupt lines are skipped. */
    @Synchronized
    fun readEvents(sessionId: String): List<TraceEvent> {
        val name = traceName(sessionId) ?: return emptyList()
        val file = File(dir, name)
        if (!file.isFile) return emptyList()
        return runCatching {
            file.readLines().mapNotNull { line ->
                runCatching { parseEvent(line) }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    /** True when the trace holds any tool call or file edit. */
    fun hasToolActivity(sessionId: String): Boolean =
        readEvents(sessionId).any { it.isToolActivity() }

    private fun event(
        kind: String,
        timestamp: Long,
        text: String = "",
        tool: String = "",
        args: String = "",
        outputTokens: Int = 0,
        path: String = "",
        added: Long = 0L,
        removed: Long = 0L,
        tools: List<Pair<String, String>> = emptyList(),
    ): String {
        val fields = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
            "v" to JsonPrimitive(1),
            "ts" to JsonPrimitive(timestamp),
            "kind" to JsonPrimitive(kind),
            "text" to JsonPrimitive(text.take(MAX_TEXT_CHARS)),
        )
        if (tool.isNotBlank()) fields["tool"] = JsonPrimitive(tool.take(MAX_TEXT_CHARS))
        if (args.isNotBlank()) fields["args"] = JsonPrimitive(args.take(MAX_ARGS_CHARS))
        if (outputTokens > 0) fields["tokens"] = JsonPrimitive(outputTokens)
        if (path.isNotBlank()) fields["path"] = JsonPrimitive(path.take(MAX_TEXT_CHARS))
        if (kind == KIND_FILE_EDIT) {
            fields["added"] = JsonPrimitive(added)
            fields["removed"] = JsonPrimitive(removed)
        }
        if (tools.isNotEmpty()) {
            fields["tools"] = JsonArray(tools.map { (name, callArgs) ->
                JsonObject(mapOf(
                    "name" to JsonPrimitive(name.take(MAX_TEXT_CHARS)),
                    "args" to JsonPrimitive(callArgs.take(MAX_ARGS_CHARS)),
                ))
            })
        }
        return json.encodeToString(JsonObject.serializer(), JsonObject(fields))
    }

    private fun parseEvent(line: String): TraceEvent {
        val obj = json.parseToJsonElement(line).jsonObject
        // The kind must be a string naming a known event: a line like
        // {"kind": 1} is corrupt, not an event with an empty text.
        val kindElement = obj["kind"]
        require(kindElement is JsonPrimitive && kindElement.isString) { "Trace line has no string kind." }
        val kind = kindElement.content
        require(kind in KNOWN_KINDS) { "Unknown trace kind: $kind" }
        val tools = obj["tools"]?.jsonArray?.mapNotNull { element ->
            runCatching {
                val toolObj = element.jsonObject
                toolObj["name"]?.jsonPrimitive?.content.orEmpty() to
                    toolObj["args"]?.jsonPrimitive?.content.orEmpty()
            }.getOrNull()
        }.orEmpty()
        return TraceEvent(
            kind = kind,
            timestamp = obj["ts"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
            text = obj["text"]?.jsonPrimitive?.content.orEmpty(),
            tool = obj["tool"]?.jsonPrimitive?.content.orEmpty(),
            args = obj["args"]?.jsonPrimitive?.content.orEmpty(),
            outputTokens = obj["tokens"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
            path = obj["path"]?.jsonPrimitive?.content.orEmpty(),
            added = obj["added"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
            removed = obj["removed"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
            tools = tools,
        )
    }

    private fun appendLines(file: File, lines: List<String>) {
        file.parentFile?.mkdirs()
        val created = !file.exists()
        file.appendText(lines.joinToString("\n") + "\n")
        if (created) pruneSessions()
        if (file.length() > MAX_FILE_BYTES) trimFile(file)
    }

    /** Drop the oldest lines until the file fits again (keeps the newest half). */
    private fun trimFile(file: File) {
        runCatching {
            val lines = file.readLines()
            if (lines.size < 2) {
                file.writeText("")
                return
            }
            val kept = lines.drop(lines.size / 2)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(kept.joinToString("\n") + "\n")
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }

    /** Keep only the newest [MAX_SESSIONS] trace files, by last touch. */
    private fun pruneSessions() {
        runCatching {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
                .orEmpty().sortedByDescending { it.lastModified() }
            files.drop(MAX_SESSIONS).forEach { it.delete() }
        }
    }

    /** Null when the id cannot be a file name (never trust it into a path). */
    private fun traceFile(sessionId: String): File? {
        val name = traceName(sessionId) ?: return null
        return File(dir, name)
    }

    private fun traceName(sessionId: String): String? {
        if (!SESSION_ID_PATTERN.matches(sessionId)) return null
        return "$sessionId.jsonl"
    }

    companion object {
        const val KIND_PROMPT = "prompt"
        const val KIND_ANSWER = "answer"
        const val KIND_TOOL_CALL = "tool_call"
        const val KIND_TOOL_RESULT = "tool_result"
        const val KIND_FILE_EDIT = "file_edit"
        const val KIND_APPROVAL = "approval"
        const val KIND_SYSTEM = "system"
        const val KIND_ERROR = "error"

        private val KNOWN_KINDS = setOf(
            KIND_PROMPT, KIND_ANSWER, KIND_TOOL_CALL, KIND_TOOL_RESULT,
            KIND_FILE_EDIT, KIND_APPROVAL, KIND_SYSTEM, KIND_ERROR,
        )

        /** Chars kept per text field; tool arguments get less. */
        const val MAX_TEXT_CHARS = 4_000
        const val MAX_ARGS_CHARS = 2_000
        /** Bytes per session file; oldest lines are dropped past this. */
        const val MAX_FILE_BYTES = 512 * 1024L
        /** Sessions kept on disk, newest first. */
        const val MAX_SESSIONS = 50

        private val SESSION_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")

        fun at(dir: File): SessionTraceRecorder = SessionTraceRecorder(dir)
    }
}
