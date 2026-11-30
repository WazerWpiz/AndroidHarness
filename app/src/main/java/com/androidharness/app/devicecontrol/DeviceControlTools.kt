package com.androidharness.app.devicecontrol

import com.androidharness.app.tools.Schema
import com.androidharness.app.tools.Tool
import com.androidharness.app.tools.ToolContext
import com.androidharness.app.tools.ToolFailure
import com.androidharness.app.tools.ToolResult
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * P16 tools. They take structured arguments only (element text/id,
 * typed text) — the shell strings are built inside
 * [DeviceControlRunner] from fixed templates, so neither the model
 * nor a genome can smuggle a raw command through them.
 *
 * Availability is the toggle plus "on this Android device": the tools
 * hide while the toggle is off, and never appear on an SSH workspace.
 * Evolve runs never see them — [com.androidharness.app.evolve.EvolutionRunner]
 * calls models directly and never builds a tool registry — so a run
 * cannot trigger a phone-control card.
 */
abstract class DeviceControlTool(protected val host: DeviceControlHost) : Tool {
    override fun isAvailable(ctx: ToolContext): Boolean =
        host.settings.enabled && ctx.workspace !is com.androidharness.app.workspace.SshFs

    protected fun requireEnabled() {
        if (!host.settings.enabled) throw ToolFailure(
            "Device control is off. Turn it on in Settings → Environment → Device control.")
    }

    protected fun result(outcome: DeviceControlOutcome): ToolResult = when (outcome) {
        is DeviceControlOutcome.Ok -> ToolResult(true, outcome.text)
        is DeviceControlOutcome.Failed -> ToolResult(
            false,
            outcome.message + if (outcome.screen.isNotBlank()) "\n\n${outcome.screen}" else "",
        )
    }

    protected fun argText(args: JsonObject, key: String): String? =
        args[key]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
}

class ScreenReadTool(host: DeviceControlHost) : DeviceControlTool(host) {
    override val name = "screen_read"
    override val description = "Read the Android screen as a compact list of clickable elements " +
        "(text, id, bounds). Call it before tapping or typing, and after an action to see what " +
        "changed. Needs Shizuku or Wireless ADB; the phone-control approval card still applies."
    override val parametersSchema = Schema.obj(emptyMap())
    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        requireEnabled()
        return result(host.runner.dump(ctx.sessionId))
    }
}

class ScreenTapTool(host: DeviceControlHost) : DeviceControlTool(host) {
    override val name = "screen_tap"
    override val description = "Tap a clickable element by its text or resource-id (never by " +
        "coordinates — the tap point is computed from the element's bounds). Pass exactly one of " +
        "text or resource_id. After the tap the screen is re-read: when nothing changed the call " +
        "fails with NO_CHANGE, so try another element. Use expect_text for text that must appear " +
        "afterwards, or expect_gone for text that must disappear. At most 30 taps + types per chat."
    override val parametersSchema = Schema.obj(
        mapOf(
            "text" to Schema.string("Exact visible text of the element to tap."),
            "resource_id" to Schema.string("Resource-id of the element (full id or the tail after '/')."),
            "expect_text" to Schema.string("Text that must be on screen after the tap; otherwise NO_CHANGE."),
            "expect_gone" to Schema.string("Text that must be gone from the screen after the tap; otherwise NO_CHANGE."),
        ),
    )
    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        requireEnabled()
        return result(host.runner.tap(ctx.sessionId, argText(args, "text"), argText(args, "resource_id"),
            argText(args, "expect_text"), argText(args, "expect_gone")))
    }
}

class ScreenTypeTool(host: DeviceControlHost) : DeviceControlTool(host) {
    override val name = "screen_type"
    override val description = "Type text into the focused field. Tap the field first with " +
        "screen_tap. After typing the screen is re-read: when the typed text does not appear the " +
        "call fails with NO_CHANGE. A literal %s in the text becomes a space. At most 30 taps + " +
        "types per chat."
    override val parametersSchema = Schema.obj(
        mapOf(
            "text" to Schema.string("Text to type into the focused field."),
            "expect_text" to Schema.string("Text that must be on screen after typing, instead of the typed text itself."),
        ),
        required = listOf("text"),
    )
    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        requireEnabled()
        val text = args["text"]?.jsonPrimitive?.content ?: throw ToolFailure("Missing required argument: text")
        return result(host.runner.type(ctx.sessionId, text, argText(args, "expect_text")))
    }
}

class ScreenWaitTool(host: DeviceControlHost) : DeviceControlTool(host) {
    override val name = "screen_wait"
    override val description = "Wait until a clickable element with the given text or " +
        "resource-id appears on screen (polls the screen about once a second). Pass exactly one " +
        "of text or resource_id. Fails with TIMEOUT when it never appears; the reply then shows " +
        "what is on screen instead."
    override val parametersSchema = Schema.obj(
        mapOf(
            "text" to Schema.string("Exact visible text to wait for."),
            "resource_id" to Schema.string("Resource-id to wait for (full id or the tail after '/')."),
            "timeout_seconds" to Schema.integer("How long to wait; default 10, maximum 60."),
        ),
    )
    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        requireEnabled()
        val timeout = (args["timeout_seconds"]?.jsonPrimitive?.intOrNull ?: 10).coerceIn(1, 60)
        return result(host.runner.waitFor(ctx.sessionId, argText(args, "text"), argText(args, "resource_id"), timeout))
    }
}
