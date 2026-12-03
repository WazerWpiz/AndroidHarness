package com.androidharness.app.tools

import com.androidharness.app.browser.BrowserController
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

class BrowserOpenExternalTool(private val controller: BrowserController) : Tool {
    override val name = "browser_open_external"
    override val description = "Open an http/https URL in the user's preferred extension-capable browser (the saved choice from Settings → Browser, otherwise the first installed one: Firefox, Edge, Brave or Lemur). Falls back to the system default browser only when no extension browser is installed. Use this tool for opening a browser — never a shell `am start`, never a bare browser intent. Keep Harness visible when opening it."
    override val parametersSchema = Schema.obj(mapOf("url" to Schema.string("Absolute http or https URL, including localhost URLs.")), listOf("url"))
    override val isReadOnly = false
    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val url = args["url"]?.jsonPrimitive?.content ?: throw ToolFailure("Missing required argument: url")
        val destination = controller.openExternal(url)
        return ToolResult(true, "Opened $url in $destination. This confirms the request was dispatched; browser loading was not verified.")
    }
}
