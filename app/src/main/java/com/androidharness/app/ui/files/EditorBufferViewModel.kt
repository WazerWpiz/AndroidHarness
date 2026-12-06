package com.androidharness.app.ui.files

import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import com.androidharness.app.agent.LivePairBuffer
import com.androidharness.app.workspace.WorkspaceFs

/** Keeps the active editor responsive across rotation; EditorDraftStore handles durable recovery. */
internal class EditorBufferViewModel : ViewModel() {
    private var owner: String? = null
    var buffer = EditorBuffer()
        private set

    fun acquire(key: String): EditorBuffer {
        if (owner != key) { owner = key; buffer = EditorBuffer() }
        return buffer
    }
}

internal class EditorBuffer : LivePairBuffer {
    var document: io.github.rosemoe.sora.text.Content? = null
    var selectionStart = 0
    var selectionEnd = 0
    var offsetX = 0
    var offsetY = 0
    val text = mutableStateOf<String?>(null)
    val baseline = mutableStateOf("")
    val saved = mutableStateOf("")
    val editing = mutableStateOf(false)
    /** Markdown view mode the user picked for this file; null until they choose. */
    val markdownPreview = mutableStateOf<Boolean?>(null)
    val dirty = mutableStateOf(false)
    val saving = mutableStateOf(false)
    val decoded = mutableStateOf<EditorFileCodec.Decoded?>(null)
    val diskVersion = mutableStateOf<String?>(null)
    var loaded = false
    val recovered = mutableStateOf(false)

    fun restore(draft: EditorDraft) {
        text.value = draft.text
        baseline.value = draft.baseline
        saved.value = draft.saved
        decoded.value = draft.decoded()
        diskVersion.value = draft.diskVersion
        editing.value = draft.editing
        dirty.value = draft.text != draft.saved
        recovered.value = dirty.value
        loaded = true
    }

    fun draft(): EditorDraft? {
        val current = text.value ?: return null
        val source = decoded.value ?: return null
        val version = diskVersion.value ?: return null
        if (current == saved.value) return null
        return EditorDraft(text = current, baseline = baseline.value, saved = saved.value, diskVersion = version,
            charset = source.charset.name(), bom = source.bom, eol = source.eol,
            missingTrailingNewline = source.missingTrailingNewline, editing = editing.value)
    }

    // -- LivePairBuffer: the agent's edits land here when the file is on screen. --

    override fun currentText(): String? = document?.toString() ?: text.value

    /** Must run on Main: mutating sora Content fires ContentChangeEvent, which syncs text/dirty/draft. */
    override fun replaceRange(oldStart: Int, oldEnd: Int, newStart: Int, newEnd: Int, newText: String): Boolean {
        val doc = document ?: return false
        val start = oldStart.coerceIn(0, doc.length)
        val end = oldEnd.coerceIn(start, doc.length)
        val replacement = newText.substring(newStart.coerceIn(0, newText.length), newEnd.coerceIn(newStart, newText.length))
        doc.replace(start, end, replacement)
        text.value = doc.toString()
        return true
    }

    override fun encode(text: String): ByteArray? = decoded.value?.let { EditorFileCodec.encode(it, text) }

    override fun diskVersion(): String? = diskVersion.value

    override fun writeDisk(workspace: WorkspaceFs, path: String, expectedVersion: String, bytes: ByteArray): String? =
        when (val result = saveEditorFile(workspace, path, expectedVersion, bytes)) {
            is EditorSaveResult.Saved -> result.snapshot.version
            is EditorSaveResult.Conflict -> null
        }

    override fun markSaved(version: String, text: String) {
        diskVersion.value = version
        saved.value = text
        dirty.value = false
        recovered.value = false
    }
}
