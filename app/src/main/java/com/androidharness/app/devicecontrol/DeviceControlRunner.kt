package com.androidharness.app.devicecontrol

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay

/**
 * Structured outcome codes the model can act on, instead of guessing
 * from raw shell output. A failed step names what to try next.
 */
enum class DeviceControlError {
    /** No clickable element matches the given text or id. */
    ELEMENT_NOT_FOUND,
    /** More than one element matches; use a resource-id to disambiguate. */
    AMBIGUOUS,
    /** The action ran but the screen did not change (or the expected text never appeared). */
    NO_CHANGE,
    /** The waited-for element never appeared before the timeout. */
    TIMEOUT,
    /** `uiautomator dump` failed or returned no usable tree. */
    DUMP_FAILED,
    /** Shizuku / Wireless ADB is not connected, so no privileged command can run. */
    PRIVILEGED_UNAVAILABLE,
    /** The per-chat cap on mutating steps was reached. */
    STEP_CAP_REACHED,
    /** Device control is off in Settings. */
    DISABLED,
    /** The arguments contradict each other (e.g. text and resource-id together). */
    INVALID_ARGS,
    /** The shell ran but the action itself (`input tap` / `input text`) failed. */
    ACTION_FAILED,
}

sealed class DeviceControlOutcome {
    data class Ok(val text: String) : DeviceControlOutcome()
    data class Failed(val error: DeviceControlError, val message: String, val screen: String = "") : DeviceControlOutcome()
}

private sealed class Dumped {
    data class Nodes(val nodes: List<UiNode>, val compact: String) : Dumped()
    data class Failed(val outcome: DeviceControlOutcome.Failed) : Dumped()
}

/**
 * P16 engine: dump → find → act → verify, over a [DeviceShell].
 * Pure logic over plain data, so every path is unit-testable without
 * Android. Only three command templates ever reach the shell, all
 * built here — the model supplies element text/ids and typed text,
 * never a command string.
 *
 * - `screen_read` returns the compact clickable tree.
 * - `screen_tap` / `screen_type` re-read the screen afterwards and
 *   report NO_CHANGE when nothing moved, so the model tries another
 *   way instead of tapping blind.
 * - Mutating steps (tap, type) are capped at [MAX_STEPS_PER_SESSION]
 *   per chat; starting a new chat resets the count.
 */
class DeviceControlRunner(
    private val shell: DeviceShell,
    private val isEnabled: () -> Boolean,
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
) {
    private val stepsBySession = ConcurrentHashMap<String, Int>()

    /** Mutating steps used in this chat (tap + type). Test and support use. */
    fun stepsUsed(sessionId: String?): Int = stepsBySession[sessionId ?: ""] ?: 0

    /** Resets the step count for one chat. Test use. */
    fun resetSteps(sessionId: String?) {
        stepsBySession.remove(sessionId ?: "")
    }

    /** The exact shell string for a dump, so tests can assert the allow-list. */
    fun dumpCommand(): String =
        "uiautomator dump $DUMP_PATH && cat $DUMP_PATH; rc=\$?; rm -f $DUMP_PATH; exit \$rc"

    fun tapCommand(x: Int, y: Int): String = "input tap $x $y"

    fun typeCommand(text: String): String = "input text ${escapeInputText(text)}"

    /**
     * Escapes typed text for `input text`: `%s` stands for a space,
     * the whole argument is single-quoted so shell metacharacters are
     * inert, and newlines become spaces (`input text` cannot send them).
     * A literal `%s` in the typed text becomes a space — an accepted
     * edge case, documented on the tool.
     */
    fun escapeInputText(text: String): String {
        val flat = text.replace('\n', ' ').replace('\r', ' ')
        val encoded = flat.replace(" ", "%s")
        return "'" + encoded.replace("'", "'\\''") + "'"
    }

    suspend fun dump(sessionId: String?): DeviceControlOutcome {
        if (!isEnabled()) return DeviceControlOutcome.Failed(
            DeviceControlError.DISABLED, "Device control is off. Turn it on in Settings → Environment → Device control.")
        return when (val dumped = dumpNodes(sessionId)) {
            is Dumped.Nodes -> DeviceControlOutcome.Ok(dumped.compact)
            is Dumped.Failed -> dumped.outcome
        }
    }

    suspend fun tap(
        sessionId: String?,
        text: String?,
        resourceId: String?,
        expectText: String?,
        expectGone: String?,
    ): DeviceControlOutcome {
        if (!isEnabled()) return disabled()
        val query = singleQuery(text, resourceId) ?: return invalidArgs()
        val before = when (val dumped = dumpNodes(sessionId)) {
            is Dumped.Nodes -> dumped
            is Dumped.Failed -> return dumped.outcome
        }
        val found = find(before.nodes, query) ?: return notFound(query, before.compact)
        if (found.size > 1) return DeviceControlOutcome.Failed(
            DeviceControlError.AMBIGUOUS,
            "AMBIGUOUS: ${found.size} elements match '$query'. Tap by resource-id instead:\n" +
                found.joinToString("\n") { "- ${it.label} | id=${it.idTail.ifBlank { "(none)" }} | ${it.bounds}" },
            before.compact,
        )
        val node = found.single()
        if (!tryCountStep(sessionId)) return stepCap()
        val tap = shell.run(tapCommand(node.bounds.centerX, node.bounds.centerY), ACTION_TIMEOUT_MS, sessionId)
        if (tap.exitCode == -1 && tap.stdout.isEmpty()) return privilegedUnavailable(tap)
        if (tap.timedOut || tap.exitCode != 0) return DeviceControlOutcome.Failed(
            DeviceControlError.ACTION_FAILED,
            "ACTION_FAILED: 'input tap' failed (exit ${tap.exitCode}${if (tap.timedOut) ", timed out" else ""}). " +
                (tap.stderr.ifBlank { tap.stdout }).take(500),
            before.compact,
        )
        return verifyAfter(sessionId, before, "Tapped '${node.label}' at (${node.bounds.centerX}, ${node.bounds.centerY}).", expectText, expectGone)
    }

    suspend fun type(sessionId: String?, text: String, expectText: String?): DeviceControlOutcome {
        if (!isEnabled()) return disabled()
        if (text.isBlank()) return invalidArgs("type needs non-empty text")
        val before = when (val dumped = dumpNodes(sessionId)) {
            is Dumped.Nodes -> dumped
            is Dumped.Failed -> return dumped.outcome
        }
        if (!tryCountStep(sessionId)) return stepCap()
        val typed = shell.run(typeCommand(text), ACTION_TIMEOUT_MS, sessionId)
        if (typed.exitCode == -1 && typed.stdout.isEmpty()) return privilegedUnavailable(typed)
        if (typed.timedOut || typed.exitCode != 0) return DeviceControlOutcome.Failed(
            DeviceControlError.ACTION_FAILED,
            "ACTION_FAILED: 'input text' failed (exit ${typed.exitCode}${if (typed.timedOut) ", timed out" else ""}). " +
                (typed.stderr.ifBlank { typed.stdout }).take(500),
            before.compact,
        )
        // The typed text should be visible in the focused field afterwards;
        // expect_text overrides that default when the caller knows better.
        val expected = expectText ?: text
        return verifyAfter(sessionId, before, "Typed '$text'.", expected, null)
    }

    suspend fun waitFor(
        sessionId: String?,
        text: String?,
        resourceId: String?,
        timeoutSeconds: Int,
    ): DeviceControlOutcome {
        if (!isEnabled()) return disabled()
        val query = singleQuery(text, resourceId) ?: return invalidArgs()
        val timeout = timeoutSeconds.coerceIn(1, MAX_WAIT_SECONDS)
        val deadline = System.currentTimeMillis() + timeout * 1000L
        var lastCompact = ""
        while (true) {
            val dumped = dumpNodes(sessionId)
            if (dumped is Dumped.Failed) return dumped.outcome
            val nodes = (dumped as Dumped.Nodes).nodes
            lastCompact = dumped.compact
            if (find(nodes, query) != null) {
                val waited = timeout - ((deadline - System.currentTimeMillis()) / 1000L).coerceAtLeast(0)
                return DeviceControlOutcome.Ok("Found '$query' after ${waited}s.")
            }
            if (System.currentTimeMillis() >= deadline) {
                return DeviceControlOutcome.Failed(
                    DeviceControlError.TIMEOUT,
                    "TIMEOUT: '$query' did not appear within ${timeout}s. What is on screen instead:",
                    lastCompact,
                )
            }
            sleeper(POLL_INTERVAL_MS)
        }
    }

    // --- internals ----------------------------------------------------------

    private fun tryCountStep(sessionId: String?): Boolean {
        val key = sessionId ?: ""
        val next = (stepsBySession[key] ?: 0) + 1
        if (next > MAX_STEPS_PER_SESSION) return false
        stepsBySession[key] = next
        return true
    }

    private fun stepCap(): DeviceControlOutcome.Failed = DeviceControlOutcome.Failed(
        DeviceControlError.STEP_CAP_REACHED,
        "STEP_CAP_REACHED: $MAX_STEPS_PER_SESSION mutating steps already used in this chat. " +
            "Start a new chat to continue controlling the phone.",
    )

    private fun disabled(): DeviceControlOutcome.Failed = DeviceControlOutcome.Failed(
        DeviceControlError.DISABLED,
        "DISABLED: device control is off. Turn it on in Settings → Environment → Device control.",
    )

    private fun invalidArgs(detail: String = "pass exactly one of text or resource_id"): DeviceControlOutcome.Failed =
        DeviceControlOutcome.Failed(DeviceControlError.INVALID_ARGS, "INVALID_ARGS: $detail.")

    private fun singleQuery(text: String?, resourceId: String?): String? {
        val t = text?.takeIf { it.isNotBlank() }
        val r = resourceId?.takeIf { it.isNotBlank() }
        return if ((t == null) == (r == null)) null else t ?: r
    }

    /** Exact match on text / content-desc / full id / id tail; null when nothing matches. */
    private fun find(nodes: List<UiNode>, query: String): List<UiNode>? {
        val found = nodes.filter { it.matches(query) }
        return found.ifEmpty { null }
    }

    private fun notFound(query: String, compact: String): DeviceControlOutcome.Failed =
        DeviceControlOutcome.Failed(
            DeviceControlError.ELEMENT_NOT_FOUND,
            "ELEMENT_NOT_FOUND: no clickable element matches '$query'. Pick another element from the screen below.",
            compact,
        )

    private fun privilegedUnavailable(result: DeviceShellResult): DeviceControlOutcome.Failed =
        DeviceControlOutcome.Failed(
            DeviceControlError.PRIVILEGED_UNAVAILABLE,
            "PRIVILEGED_UNAVAILABLE: Shizuku / Wireless ADB is not connected, so the phone cannot be controlled. " +
                (result.stderr.ifBlank { result.stdout }).take(500),
        )

    private suspend fun dumpNodes(sessionId: String?): Dumped {
        val result = shell.run(dumpCommand(), DUMP_TIMEOUT_MS, sessionId)
        if (result.exitCode == -1 && result.stdout.isEmpty()) return Dumped.Failed(privilegedUnavailable(result))
        if (result.timedOut || result.exitCode != 0) return Dumped.Failed(
            DeviceControlOutcome.Failed(
                DeviceControlError.DUMP_FAILED,
                "DUMP_FAILED: 'uiautomator dump' failed (exit ${result.exitCode}${if (result.timedOut) ", timed out" else ""}). " +
                    (result.stderr.ifBlank { result.stdout }).take(500),
            ),
        )
        val nodes = UiTreeParser.parse(result.stdout)
        if (nodes.isEmpty() && !result.stdout.contains("<hierarchy")) return Dumped.Failed(
            DeviceControlOutcome.Failed(
                DeviceControlError.DUMP_FAILED,
                "DUMP_FAILED: the dump did not contain a usable UI tree. " + result.stdout.take(500),
            ),
        )
        return Dumped.Nodes(nodes, UiTreeParser.compact(nodes))
    }

    /**
     * Re-reads the screen after an action. With an explicit expectation
     * ([expectText] must appear / [expectGone] must disappear) that
     * decides; otherwise any change to the compact tree counts, and an
     * identical tree is NO_CHANGE.
     */
    private suspend fun verifyAfter(
        sessionId: String?,
        before: Dumped.Nodes,
        done: String,
        expectText: String?,
        expectGone: String?,
    ): DeviceControlOutcome {
        val after = when (val dumped = dumpNodes(sessionId)) {
            is Dumped.Nodes -> dumped
            is Dumped.Failed -> return dumped.outcome
        }
        val missing = expectText?.takeIf { expected -> after.nodes.none { it.matches(expected) } }
        if (missing != null) return DeviceControlOutcome.Failed(
            DeviceControlError.NO_CHANGE,
            "NO_CHANGE: after the action, '$missing' is not on screen. Try another way.",
            after.compact,
        )
        val lingering = expectGone?.takeIf { gone -> after.nodes.any { it.matches(gone) } }
        if (lingering != null) return DeviceControlOutcome.Failed(
            DeviceControlError.NO_CHANGE,
            "NO_CHANGE: after the action, '$lingering' is still on screen. Try another way.",
            after.compact,
        )
        if (expectText == null && expectGone == null && after.compact == before.compact) {
            return DeviceControlOutcome.Failed(
                DeviceControlError.NO_CHANGE,
                "NO_CHANGE: the screen did not change after the action. Try another element, or pass expect_text for what should appear.",
                after.compact,
            )
        }
        return DeviceControlOutcome.Ok("$done Screen now:\n${after.compact}")
    }

    companion object {
        /** Mutating steps (tap + type) allowed per chat. */
        const val MAX_STEPS_PER_SESSION = 30

        /** Where the dump file lives between `uiautomator dump` and `cat`; world-writable for the shell uid. */
        const val DUMP_PATH = "/data/local/tmp/harness_uiautomator.xml"

        const val DUMP_TIMEOUT_MS = 30_000
        const val ACTION_TIMEOUT_MS = 10_000
        const val MAX_WAIT_SECONDS = 60
        const val POLL_INTERVAL_MS = 1_000L
    }
}
