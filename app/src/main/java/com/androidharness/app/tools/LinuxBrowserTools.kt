package com.androidharness.app.tools

import com.androidharness.app.browser.linux.LinuxBrowserHost
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Agent tools for the headless Lightpanda browser (Debian trixie + a
 * Lightpanda nightly binary under proot, driven by one-shot CLI fetches).
 * No X server, no display, no extensions, no real screenshots, no CDP:
 * what the user sees is fetched markdown or a text-render PNG dump.
 * Lightpanda is a TEST browser — never for banking or important logins.
 *
 * Every tool refuses clearly while setup is incomplete, telling the user
 * where to run it (Settings → Browser → Lightpanda).
 */
class LinuxBrowserFetchTool(private val host: LinuxBrowserHost) : Tool {
    override val name = "browser_lightpanda_fetch"
    override val description = "Fetch an http/https URL with the headless Lightpanda browser (Debian trixie, running inside the app under proot) and return the page as markdown (or HTML when format=html). Use it to read a page's content. Lightpanda has no extensions, no real screenshots and no CDP — it only fetches pages. This is a TEST browser only — never for banking or important logins."
    override val parametersSchema = Schema.obj(
        mapOf(
            "url" to Schema.string("Absolute http or https URL."),
            "format" to Schema.string("Dump format: 'markdown' (default) or 'html'."),
        ),
        listOf("url"),
    )
    override val isReadOnly = true
    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val url = args["url"]?.jsonPrimitive?.content ?: throw ToolFailure("Missing required argument: url")
        val format = args["format"]?.jsonPrimitive?.content ?: "markdown"
        validateUrl(url)
        require(format in setOf("markdown", "html")) { "format must be 'markdown' or 'html'" }
        return try {
            val text = host.session.fetch(url, format)
            ToolResult(true, text.ifEmpty { "(empty page)" })
        } catch (e: Exception) {
            ToolResult(false, "Lightpanda fetch failed for $url: ${e.message}")
        }
    }
}

class LinuxBrowserDumpPngTool(private val host: LinuxBrowserHost) : Tool {
    override val name = "browser_lightpanda_dump_png"
    override val description = "Dump an http/https URL with the headless Lightpanda browser as a PNG file and show it inline in the chat. Honest limit: this is a TEXT rendering of the page, NOT a pixel screenshot of a real browser — Lightpanda has no real screenshots. Saved to the workspace under .harness/screenshots/."
    override val parametersSchema = Schema.obj(mapOf("url" to Schema.string("Absolute http or https URL.")), listOf("url"))
    override val isReadOnly = true
    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val url = args["url"]?.jsonPrimitive?.content ?: throw ToolFailure("Missing required argument: url")
        validateUrl(url)
        return try {
            val png = host.session.dumpPng(url)
            val filename = "lightpanda-${System.currentTimeMillis()}.png"
            val workspaceRelPath = "${com.androidharness.app.browser.BrowserController.SCREENSHOTS_DIR}/$filename"
            val targetWs = ctx.workspace
            runCatching { targetWs.resolve(workspaceRelPath).writeBytes(png) }
            val imagesDir = host.images?.imagesDir
            if (imagesDir != null) {
                runCatching {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        File(imagesDir, filename).writeBytes(png)
                    }
                }
            }
            ToolResult(
                true,
                "PNG dump captured (${png.size} bytes). Saved to $workspaceRelPath and shown in chat transcript.",
                image = com.androidharness.app.core.ImageRef(filename, "image/png"),
            )
        } catch (e: Exception) {
            ToolResult(false, "Lightpanda PNG dump failed: ${e.message}")
        }
    }
}

/** Shared URL check for the Lightpanda tools. */
private fun validateUrl(url: String) {
    val uri = runCatching { android.net.Uri.parse(url) }.getOrNull()
    require(uri?.scheme?.lowercase() in setOf("http", "https") && !uri?.host.isNullOrBlank()) {
        "Use an absolute http or https URL"
    }
}
