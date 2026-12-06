package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.llm.LlmProvider
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderFactory
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.StreamEvent
import kotlinx.coroutines.flow.Flow

/**
 * A text-only role in a dual/trio run: one plain completion with NO tools.
 * Used by the Writer (and by the Critic, which only reviews text). The same
 * provider path the app's own agent uses, but with an empty tool list, so a
 * model without tool calling can still answer. Thinking is off: a draft is
 * bounded work and should stay cheap.
 *
 * [stream] is injectable so unit tests can feed a fake flow; production
 * passes [ProviderFactory] through. A [StreamEvent.Failure] or an empty
 * reply throws, and the caller reports it to the user instead of guessing.
 */
object DualModelWriter {
    typealias Streamer = (config: ProviderConfig, apiKey: String, system: String,
        messages: List<ChatMessage>, options: RequestOptions) -> Flow<StreamEvent>

    private val defaultStream: Streamer = { config, apiKey, system, messages, options ->
        ProviderFactory.create(config).streamChat(config, apiKey, system, messages, emptyList(), options)
    }

    suspend fun complete(
        config: ProviderConfig,
        apiKey: String,
        system: String,
        messages: List<ChatMessage>,
        maxOutputTokens: Int = 32_768,
        stream: Streamer = defaultStream,
    ): String {
        val out = StringBuilder()
        stream(config, apiKey, system, messages,
            RequestOptions(maxOutputTokens = maxOutputTokens, thinking = ThinkingLevel.OFF)).collect { event ->
            when (event) {
                is StreamEvent.TextDelta -> out.append(event.text)
                is StreamEvent.Failure -> throw IllegalStateException(event.message)
                else -> Unit
            }
        }
        return out.toString()
    }
}
