package com.androidharness.app.agent

import com.androidharness.app.workspace.WorkspaceFs
import com.androidharness.app.workspace.normalizeRelPath
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Live pair-coding: the agent's file edits land in the open editor buffer
 * instead of straight to disk, so the user watches the change happen and the
 * editor never shows stale text.
 *
 * The port is deliberately small so unit tests can fake it: the real
 * implementation is [com.androidharness.app.ui.files.EditorBuffer], which
 * owns the sora `Content` and the disk codec. The applier never touches the
 * view itself; Content mutations run on the Main dispatcher.
 */
interface LivePairBuffer {
    /** Current text of the open buffer, or null when it has no document yet. */
    fun currentText(): String?

    /** Replace [oldStart, oldEnd) with `newText[newStart, newEnd)`; false when there is no document. */
    fun replaceRange(oldStart: Int, oldEnd: Int, newStart: Int, newEnd: Int, newText: String): Boolean

    /** Encode [text] back to disk bytes with the file's own charset/BOM/EOL; null when unknown. */
    fun encode(text: String): ByteArray?

    /** The disk version the buffer was loaded/saved from, for the conflict check. */
    fun diskVersion(): String?

    /**
     * Write [bytes] to [path] when the disk still matches [expectedVersion].
     * Returns the new disk version on success, null on conflict.
     */
    fun writeDisk(workspace: WorkspaceFs, path: String, expectedVersion: String, bytes: ByteArray): String?

    /** Record that [text] is now saved on disk under [version]; clears the dirty flag. */
    fun markSaved(version: String, text: String)
}

/** session + workspace-relative path → the open editor buffer, if any. */
class LivePairBufferRegistry(
    /** Where Content mutations and Compose state writes run; Main on device, injectable in tests. */
    val mainContext: CoroutineDispatcher = Dispatchers.Main,
) {
    private val buffers = ConcurrentHashMap<String, LivePairBuffer>()

    private fun key(sessionId: String, path: String) = "$sessionId|${normalizeRelPath(path)}"

    fun register(sessionId: String, path: String, buffer: LivePairBuffer) {
        buffers[key(sessionId, path)] = buffer
    }

    fun unregister(sessionId: String, path: String) {
        buffers.remove(key(sessionId, path))
    }

    fun get(sessionId: String?, path: String): LivePairBuffer? =
        sessionId?.let { buffers[key(it, path)] }

    fun text(sessionId: String?, path: String): String? = get(sessionId, path)?.currentText()
}

sealed interface LiveEditOutcome {
    /** The file is not open in any editor for this session; the caller writes disk as usual. */
    data object NotOpen : LiveEditOutcome
    /** The edit is in the open buffer; [flushedToDisk] says whether disk already has it too. */
    data class AppliedToBuffer(val flushedToDisk: Boolean) : LiveEditOutcome
    /** The buffer changed since the caller read it (the user typed); the caller writes disk instead. */
    data object Stale : LiveEditOutcome
    /** The buffer could not take the edit; the caller writes disk instead. */
    data object BufferApplyFailed : LiveEditOutcome
}

/** Minimal changed span between two file texts: [oldStart, oldEnd) becomes [newStart, newEnd). */
data class ChangedRange(val oldStart: Int, val oldEnd: Int, val newStart: Int, val newEnd: Int)

object LiveEditApplier {

    /** Null when the texts are identical. The span is never wrong, only sometimes wider than minimal. */
    fun changedRange(before: String, after: String): ChangedRange? {
        if (before == after) return null
        var start = 0
        while (start < before.length && start < after.length && before[start] == after[start]) start++
        var oldEnd = before.length
        var newEnd = after.length
        while (oldEnd > start && newEnd > start && before[oldEnd - 1] == after[newEnd - 1]) {
            oldEnd--
            newEnd--
        }
        return ChangedRange(start, oldEnd, start, newEnd)
    }

    /**
     * Apply [afterText] (computed from [beforeText]) to the open buffer for
     * [sessionId]/[path], then flush the buffer to disk so the agent's next
     * read sees the new content. Disk is only written when it still matches
     * the buffer's version; on conflict the edit stays buffer-only and the
     * next editor save shows the usual conflict dialog.
     */
    suspend fun apply(
        registry: LivePairBufferRegistry?,
        sessionId: String?,
        path: String,
        beforeText: String,
        afterText: String,
        workspace: WorkspaceFs,
    ): LiveEditOutcome {
        val buffer = registry?.get(sessionId, path) ?: return LiveEditOutcome.NotOpen
        val mainContext = registry.mainContext
        val current = buffer.currentText() ?: return LiveEditOutcome.NotOpen
        if (current != beforeText) return LiveEditOutcome.Stale
        val range = changedRange(beforeText, afterText) ?: return LiveEditOutcome.AppliedToBuffer(false)
        val ok = withContext(mainContext) {
            buffer.replaceRange(range.oldStart, range.oldEnd, range.newStart, range.newEnd, afterText)
        }
        if (!ok) return LiveEditOutcome.BufferApplyFailed
        val version = buffer.diskVersion() ?: return LiveEditOutcome.AppliedToBuffer(false)
        val bytes = buffer.encode(afterText) ?: return LiveEditOutcome.AppliedToBuffer(false)
        val newVersion = withContext(Dispatchers.IO) {
            buffer.writeDisk(workspace, path, version, bytes)
        } ?: return LiveEditOutcome.AppliedToBuffer(false)
        withContext(mainContext) { buffer.markSaved(newVersion, afterText) }
        return LiveEditOutcome.AppliedToBuffer(true)
    }
}
