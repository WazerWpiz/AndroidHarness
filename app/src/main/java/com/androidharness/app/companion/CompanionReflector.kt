package com.androidharness.app.companion

import com.androidharness.app.AppContainer
import com.androidharness.app.agent.ThinkingLevel
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.llm.HarnessProvider
import com.androidharness.app.llm.ProviderFactory
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.StreamEvent
import com.androidharness.app.llm.effectiveApiKey
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * P18 step 2 — the reflector: exactly ONE small model call per think
 * cycle, following the [AutomationAiPlanner] pattern (execution model when
 * planning models are enabled, else the active model; max 2.048 output
 * tokens; [ThinkingLevel.LOW]). Input is the digest (<= 2.000 chars) +
 * the last 3 reflections from the audit log + GLOBAL memory.
 *
 * Output is strict JSON: `{speak, message, reason, action, importance}`.
 * `action` is ALWAYS null in step 2 — the companion only speaks or stays
 * silent; it takes no action. A non-null action, an invalid JSON, or an
 * empty reply is treated as "do not speak". A missing provider or missing
 * credentials fails silently ([ReflectorOutcome.NoProvider]): no crash,
 * no message, just an audit decision.
 *
 * The reflector never decides whether to speak — it only advises. The
 * final decision is code in [CompanionThinkLoop].
 */
data class ReflectorDecision(
    val speak: Boolean,
    val message: String,
    val reason: String,
    /** 1-10, as judged by the model. The think loop never trusts this alone. */
    val importance: Int,
    /** Input + output tokens the provider reported for this call (0 when unknown). */
    val tokens: Long,
)

sealed interface ReflectorOutcome {
    data class Decided(val decision: ReflectorDecision) : ReflectorOutcome
    /** No provider configured, or its credentials are missing. Silent, not an error. */
    data class NoProvider(val reason: String) : ReflectorOutcome
    /** The call failed, or the reply was empty / not the strict JSON. Silent. */
    data class Invalid(val reason: String, val tokens: Long = 0L) : ReflectorOutcome
}

/** Thrown by the real caller when there is no provider or no credentials to call with. */
class NoProviderException(message: String) : Exception(message)

data class ReflectorCallResult(val text: String, val tokens: Long)

/** One model call. Separated out so unit tests can answer without a provider. */
fun interface ReflectorCaller {
    suspend fun call(systemPrompt: String, userText: String): ReflectorCallResult
}

class CompanionReflector(private val caller: ReflectorCaller) {

    suspend fun reflect(
        digest: String,
        recentReflections: List<String>,
        memory: String?,
    ): ReflectorOutcome {
        val userText = buildString {
            append("Current state:\n").append(digest).append("\n\n")
            val known = memory?.trim().orEmpty()
            append("What is known about the user (GLOBAL memory):\n")
            append(if (known.isBlank()) "nothing yet." else known.take(5_000)).append("\n\n")
            append("Last reflections:\n")
            if (recentReflections.isEmpty()) append("none yet.") else append(recentReflections.joinToString("\n---\n"))
        }
        val raw = try {
            caller.call(SYSTEM_PROMPT, userText)
        } catch (e: NoProviderException) {
            return ReflectorOutcome.NoProvider(e.message ?: "no provider")
        } catch (e: Exception) {
            return ReflectorOutcome.Invalid("reflector call failed: ${e.message}")
        }
        if (raw.text.isBlank()) return ReflectorOutcome.Invalid("empty response", raw.tokens)
        return parse(raw.text, raw.tokens)
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        const val SYSTEM_PROMPT = """
            You are the thinking part of a quiet on-device companion inside AndroidHarness.
            You speak ONLY when something genuinely matters to the user. When in doubt, stay silent.
            Reply with ONLY one JSON object, no markdown and no text outside JSON:
            {"speak": true/false, "message": "short message in Bahasa Indonesia, one thing only", "reason": "one short sentence why", "action": null, "importance": 1-10}
            Rules: "action" is ALWAYS null — you never act, you only speak or stay silent.
            "importance" is 1-10; reserve 7+ for failures, blocked work, or the first quota hit of the day.
            "message" is empty when "speak" is false. Never invent facts that are not in the state above.
        """.trimIndent()

        /** Strict parse of one reflector reply. Anything off-spec is [ReflectorOutcome.Invalid]. */
        fun parse(raw: String, tokens: Long): ReflectorOutcome {
            val clean = raw.trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val start = clean.indexOf('{')
            val end = clean.lastIndexOf('}')
            if (start < 0 || end <= start) return ReflectorOutcome.Invalid("no JSON object", tokens)
            val obj = runCatching { json.parseToJsonElement(clean.substring(start, end + 1)).jsonObject }
                .getOrElse { return ReflectorOutcome.Invalid("invalid JSON", tokens) }
            val action = obj["action"]
            if (action != null && action.toString() != "null") {
                return ReflectorOutcome.Invalid("action must be null in step 2", tokens)
            }
            val speak = obj["speak"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
                ?: return ReflectorOutcome.Invalid("missing speak flag", tokens)
            val message = obj["message"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            if (speak && message.isBlank()) {
                return ReflectorOutcome.Invalid("speak is true but message is empty", tokens)
            }
            val reason = obj["reason"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val importance = obj["importance"]?.jsonPrimitive?.intOrNull
                ?: return ReflectorOutcome.Invalid("missing importance", tokens)
            if (importance !in 1..10) return ReflectorOutcome.Invalid("importance out of range", tokens)
            return ReflectorOutcome.Decided(
                ReflectorDecision(speak, message, reason, importance, tokens)
            )
        }

        /** The real caller: the user's already-configured provider, no new credentials. */
        fun fromContainer(c: AppContainer): CompanionReflector =
            CompanionReflector(ReflectorCaller { systemPrompt, userText -> realCall(c, systemPrompt, userText) })

        private suspend fun realCall(c: AppContainer, systemPrompt: String, userText: String): ReflectorCallResult {
            val settings = c.settings.settings.first()
            val providerId = if (settings.planningModelsEnabled) {
                settings.executionProviderId ?: settings.activeProviderId
            } else {
                settings.activeProviderId
            }
            val provider = c.providers.providers.first().firstOrNull { it.id == providerId }
                ?: throw NoProviderException("no provider configured")
            val requestedModel = (if (settings.planningModelsEnabled) settings.executionModel else settings.activeModel)
                ?.takeIf { it.isNotBlank() } ?: provider.model
            val model = c.providers.resolveHarnessConfig(provider.copy(model = requestedModel)).model
            val apiKey = if (provider.id == HarnessProvider.ID) c.providers.harnessApiKey()
            else provider.effectiveApiKey(c.providers.apiKey(provider.id))
                .takeIf { it.isNotBlank() } ?: throw NoProviderException("provider credentials are missing")

            if (provider.id == HarnessProvider.ID) {
                if (c.providers.wire(model) == null && !HarnessProvider.isPooled(model)) {
                    HarnessProvider.probeWire(model, apiKey)?.let { c.providers.pinWire(model, it.name) }
                }
                HarnessProvider.pins = c.providers.harnessWires.first()
            }

            val output = StringBuilder()
            var tokens = 0L
            ProviderFactory.create(provider).streamChat(
                provider.copy(model = model),
                apiKey,
                systemPrompt,
                listOf(ChatMessage(role = Role.USER, text = userText)),
                emptyList(),
                RequestOptions(maxOutputTokens = 2_048, thinking = ThinkingLevel.LOW),
            ).collect { event ->
                when (event) {
                    is StreamEvent.TextDelta -> output.append(event.text)
                    is StreamEvent.Usage -> tokens = (event.inputTokens + event.outputTokens).toLong()
                    is StreamEvent.Batch -> event.events.forEach { nested ->
                        if (nested is StreamEvent.TextDelta) output.append(nested.text)
                        if (nested is StreamEvent.Usage) tokens = (nested.inputTokens + nested.outputTokens).toLong()
                        if (nested is StreamEvent.Failure) error(nested.message)
                    }
                    is StreamEvent.Failure -> error(event.message)
                    else -> Unit
                }
            }
            check(output.isNotBlank()) { "reflector returned an empty response" }
            return ReflectorCallResult(output.toString(), tokens)
        }
    }
}
