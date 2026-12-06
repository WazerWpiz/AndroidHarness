package com.androidharness.app.companion

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException

/** What can wake one think cycle. QUOTA_HIT is reserved for a future quota signal source. */
enum class CompanionSignal { SWEEP, RUN_FAILED, RUN_COMPLETED, AUTOMATION_BLOCKED, QUOTA_HIT }

sealed interface ThinkResult {
    /** Master toggle OFF — nothing was read, written or called. No audit trace. */
    data object Disabled : ThinkResult
    /** Thought (or chose not to think) and stayed silent. The reason is in the audit log. */
    data class Silent(val reason: String) : ThinkResult
    /** One proactive message was written to the companion chat. */
    data class Spoke(val message: String) : ThinkResult
}

/**
 * P18 step 2 — the think loop (observe–reflect–decide) plus when-to-speak.
 * One cycle is at most ONE small reflector call, and the final decision is
 * CODE, never the model:
 *
 * 1. Master OFF → stop, with no audit trace at all.
 * 2. Observer score < 5 → audit the observation only, stay silent.
 * 3. Daily cap (6 reflector calls/day) reached → stay silent.
 * 4. Reflector says `speak=false`, or its reply is unusable, or there is
 *    no provider → stay silent.
 * 5. Speak gate — ALL must pass: observer score >= 7 AND reflector
 *    importance >= 7 AND the SEND_MESSAGE permission is granted AND it is
 *    not quiet hours (21:30–06:30 local) AND no companion message in the
 *    last 4 hours. One failure → stay silent, with the reason audited.
 * 6. All pass → write the message to the existing companion chat and
 *    audit KIND_SPEAK + KIND_MESSAGE. A missing session id / chat means
 *    stay silent — this loop never creates a chat ([CompanionHost.wake]
 *    owns that).
 *
 * A think failure never propagates to the caller: [think] catches
 * everything (except cancellation) and audits the failure, so an
 * automation run or a sweep can never break because the companion did.
 */
class CompanionThinkLoop(
    private val deps: CompanionHost.Deps,
    private val audit: CompanionAuditLog,
    private val reflector: CompanionReflector,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val localTime: (Long) -> Pair<Int, Int> = { millis ->
        val t = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault())
        t.hour to t.minute
    },
) {
    companion object {
        /** Sweep every 4h is at most 6/day, plus event-driven cycles. */
        const val MAX_REFLECTOR_CALLS_PER_DAY = 6
        const val SPEAK_IMPORTANCE_THRESHOLD = 7
        /** Do not speak twice within this window, however important. */
        const val SPEAK_SILENCE_MILLIS = 4L * 60 * 60 * 1000

        const val QUIET_START_HOUR = 21
        const val QUIET_START_MINUTE = 30
        const val QUIET_END_HOUR = 6
        const val QUIET_END_MINUTE = 30

        /** Detail prefix of the one decision event written per real reflector call; the daily cap counts these. */
        const val REFLECTOR_CALL_PREFIX = "reflector call:"

        fun isQuietHour(hour: Int, minute: Int): Boolean =
            hour > QUIET_START_HOUR || (hour == QUIET_START_HOUR && minute >= QUIET_START_MINUTE) ||
                hour < QUIET_END_HOUR || (hour == QUIET_END_HOUR && minute < QUIET_END_MINUTE)

        fun startOfTodayMillis(nowMillis: Long): Long {
            val zone = ZoneId.systemDefault()
            return LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), zone)
                .toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        }
    }

    /** Event entry point for [AutomationManager]: never throws (except cancellation). */
    suspend fun onEvent(signal: CompanionSignal) {
        try {
            think(signal)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Think failures must never break the caller; think() already audited it.
        }
    }

    suspend fun think(signal: CompanionSignal): ThinkResult {
        return try {
            thinkOrThrow(signal)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching {
                audit.append(CompanionAuditEvent(clock(), CompanionAuditLog.KIND_DECISION, "think failed: ${e.message}"))
            }
            ThinkResult.Silent("think failed")
        }
    }

    private suspend fun thinkOrThrow(signal: CompanionSignal): ThinkResult {
        val settings = deps.settings()
        if (!settings.companionEnabled) return ThinkResult.Disabled
        val now = clock()
        val snapshot = deps.collectSnapshot()
        val events = audit.readAll()
        val score = CompanionObserver.score(snapshot, events, now)
        val digest = CompanionDigest.build(snapshot)
        audit.append(CompanionAuditEvent(now, CompanionAuditLog.KIND_OBSERVATION,
            "Sinyal ${signal.name}, skor ${score.value} (${score.reason}).\n$digest"))
        if (score.value < CompanionObserver.REFLECT_THRESHOLD) {
            return silent(now, "observer score ${score.value} below ${CompanionObserver.REFLECT_THRESHOLD}")
        }
        val dayStart = startOfTodayMillis(now)
        val callsToday = events.count {
            it.kind == CompanionAuditLog.KIND_DECISION && it.ts >= dayStart &&
                it.detail.startsWith(REFLECTOR_CALL_PREFIX)
        }
        if (callsToday >= MAX_REFLECTOR_CALLS_PER_DAY) {
            return silent(now, "daily reflector cap ($MAX_REFLECTOR_CALLS_PER_DAY) reached")
        }
        val reflections = events.filter { it.kind == CompanionAuditLog.KIND_REFLECTION }
            .takeLast(3).map { it.detail }
        val outcome = reflector.reflect(digest, reflections, snapshot.memorySummary)
        val decision = when (outcome) {
            is ReflectorOutcome.NoProvider ->
                return silent(now, "no provider")
            is ReflectorOutcome.Invalid -> {
                audit.append(CompanionAuditEvent(now, CompanionAuditLog.KIND_DECISION,
                    "$REFLECTOR_CALL_PREFIX invalid response (${outcome.reason})", tokens = outcome.tokens))
                return silent(now, "invalid reflector response")
            }
            is ReflectorOutcome.Decided -> outcome.decision
        }
        audit.append(CompanionAuditEvent(now, CompanionAuditLog.KIND_DECISION,
            "$REFLECTOR_CALL_PREFIX speak=${decision.speak}, importance=${decision.importance}, reason=${decision.reason}",
            tokens = decision.tokens))
        if (!decision.speak) return silent(now, "reflector said not to speak")

        // Speak gate: every condition must pass; the model cannot raise its own importance past it.
        if (score.value < CompanionObserver.SPEAK_SCORE_THRESHOLD) {
            return silent(now, "observer score ${score.value} below ${CompanionObserver.SPEAK_SCORE_THRESHOLD}")
        }
        if (decision.importance < SPEAK_IMPORTANCE_THRESHOLD) {
            return silent(now, "reflector importance ${decision.importance} below $SPEAK_IMPORTANCE_THRESHOLD")
        }
        if (CompanionPermission.SEND_MESSAGE.id !in settings.companionPermissions) {
            return silent(now, "send_message permission not granted")
        }
        val (hour, minute) = localTime(now)
        if (isQuietHour(hour, minute)) {
            return silent(now, "quiet hours")
        }
        val lastSpeak = events.lastOrNull { it.kind == CompanionAuditLog.KIND_SPEAK }
        if (lastSpeak != null && now - lastSpeak.ts < SPEAK_SILENCE_MILLIS) {
            return silent(now, "spoke less than 4 hours ago")
        }
        val sessionId = settings.companionSessionId
        if (sessionId == null || !deps.findSession(sessionId)) {
            return silent(now, "no companion chat")
        }
        deps.addAssistantMessage(sessionId, decision.message)
        audit.append(CompanionAuditEvent(now, CompanionAuditLog.KIND_SPEAK, decision.message))
        audit.append(CompanionAuditEvent(now, CompanionAuditLog.KIND_MESSAGE,
            "Pesan proaktif ditulis ke chat pendamping."))
        return ThinkResult.Spoke(decision.message)
    }

    private fun silent(now: Long, reason: String): ThinkResult {
        audit.append(CompanionAuditEvent(now, CompanionAuditLog.KIND_DECISION, "silent: $reason"))
        return ThinkResult.Silent(reason)
    }
}
