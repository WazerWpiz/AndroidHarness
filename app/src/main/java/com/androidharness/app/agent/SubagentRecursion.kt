package com.androidharness.app.agent

import kotlin.coroutines.CoroutineContext

/**
 * Coroutine-context marker for the current subagent depth: 0 is the
 * main agent, 1 a subagent, 2 a sub-sub-agent. [runSubagent] sets it
 * around its tool calls, so a nested `task` call knows how deep it
 * already is without any parameter threading through the engine.
 */
class SubagentDepth(val depth: Int) : CoroutineContext.Element {
    companion object Key : CoroutineContext.Key<SubagentDepth>

    override val key: CoroutineContext.Key<*> get() = Key
}
/**
 * The recursion policy for the chat agent's `task` tool (P17): pure
 * functions, so the limits can be unit-tested without the engine.
 * The genome never decides these numbers — they are code and
 * Settings, not genome text.
 */
object SubagentRecursion {

    /** Hard cap: root (0) → subagent (1) → sub-sub-agent (2). Never higher. */
    const val MAX_DEPTH_HARD_CAP = 2

    /** Hard cap: most `task` calls one subagent turn may start. */
    const val MAX_SUBCALLS_PER_TURN_HARD_CAP = 8

    /** A sub-call's final answer is cut here before it returns to the parent. */
    const val SUBCALL_OUTPUT_MAX_CHARS = 32_000

    /** The setting, clamped into the hard cap. 1 means subagents cannot spawn. */
    fun effectiveMaxDepth(setting: Int): Int = setting.coerceIn(1, MAX_DEPTH_HARD_CAP)

    /** The setting, clamped into the hard cap. */
    fun effectiveMaxSubcallsPerTurn(setting: Int): Int = setting.coerceIn(1, MAX_SUBCALLS_PER_TURN_HARD_CAP)

    /**
     * Whether the agent at [depth] may spawn a subagent: the toggle
     * must be on, the run must not be a background (read-only) one,
     * and the depth must be below the setting's max.
     */
    fun canSpawn(enabled: Boolean, background: Boolean, depth: Int, maxDepthSetting: Int): Boolean =
        enabled && !background && depth < effectiveMaxDepth(maxDepthSetting)

    /** A failure that smells like provider throttling (429 / rate limit / quota). */
    fun isRateLimitError(output: String): Boolean {
        val lower = output.lowercase()
        return "429" in lower || "rate limit" in lower || "rate-limit" in lower ||
            "too many requests" in lower || "quota" in lower
    }

    /**
     * Jitter-free base backoff for a sub-call that hit a rate limit,
     * following the evolve pattern (1s, 2s, 4s): [attempt] is the
     * 1-based count of consecutive rate-limit failures in this run.
     * Callers add up to 500ms of jitter on top.
     */
    fun backoffMs(attempt: Int): Long =
        (1_000L shl (attempt - 1).coerceIn(0, 2)).coerceAtMost(4_000L)

    /** Cuts a sub-call answer to the cap, saying so when it was cut. */
    fun truncateAnswer(answer: String): String =
        if (answer.length <= SUBCALL_OUTPUT_MAX_CHARS) answer
        else answer.take(SUBCALL_OUTPUT_MAX_CHARS) + "\n[answer truncated to 32,000 characters]"
}
