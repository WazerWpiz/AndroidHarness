package com.androidharness.app.tools

import com.androidharness.app.browser.linux.LinuxBrowserHost
import com.androidharness.app.browser.linux.MarionetteError
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Agent tools for the headless Linux browser (Debian bookworm + Firefox ESR
 * under proot, driven over Marionette). No X server, no display: what the
 * user sees is screenshots. The browser runs with its content sandbox off
 * (it cannot work under proot), so it is a TEST browser — never for
 * banking or important logins.
 *
 * Every tool refuses clearly while setup is incomplete, telling the user
 * where to run it (Settings → Browser → Linux browser).
 */
class LinuxBrowserOpenTool(private val host: LinuxBrowserHost) : Tool {
    override val name = "browser_linux_open"
    override val description = "Open an http/https URL in the headless Linux Firefox (Debian bookworm, running inside the app under proot, no window). Use it to test how a page behaves in real desktop Firefox, or to load a page before installing an extension. The browser's sandbox is off, so this is a TEST browser only — never for banking or important logins. See the result with browser_linux_screenshot."
    override val parametersSchema = Schema.obj(mapOf("url" to Schema.string("Absolute http or https URL.")), listOf("url"))
    override val isReadOnly = false
    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val url = args["url"]?.jsonPrimitive?.content ?: throw ToolFailure("Missing required argument: url")
        val uri = runCatching { android.net.Uri.parse(url) }.getOrNull()
        require(uri?.scheme?.lowercase() in setOf("http", "https") && !uri?.host.isNullOrBlank()) {
            "Use an absolute http or https URL"
        }
        return try {
            val client = host.ensureRunning()
            client.navigate(url)
            val title = runCatching { client.getTitle() }.getOrDefault("")
            ToolResult(true, "Opened $url in the headless Linux Firefox.${if (title.isNotEmpty()) " Title: $title" else ""} Use browser_linux_screenshot to see the page.")
        } catch (e: MarionetteError) {
            ToolResult(false, "Linux Firefox did not open $url: ${e.message}")
        }
    }
}

class LinuxBrowserInstallExtensionTool(private val host: LinuxBrowserHost) : Tool {
    override val name = "browser_linux_install_extension"
    override val description = "Install a Firefox extension (.xpi file) into the headless Linux Firefox. Give the path to a .xpi file in the workspace (or an absolute path). Signed extensions from addons.mozilla.org install permanently; an unsigned local .xpi needs temporary=true (it is removed when Firefox stops). Returns the addon id — verify it with browser_linux_screenshot (the icon shows in the toolbar) or by reading the browser's extensions.json."
    override val parametersSchema = Schema.obj(
        mapOf(
            "path" to Schema.string("Path to the .xpi file: absolute, or relative to the workspace."),
            "temporary" to Schema.boolean("Install temporarily (unsigned .xpi only, removed on shutdown). Default false."),
        ),
        listOf("path"),
    )
    override val isReadOnly = false
    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val path = args["path"]?.jsonPrimitive?.content ?: throw ToolFailure("Missing required argument: path")
        val temporary = args["temporary"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
        return try {
            val xpiBytes = readXpiBytes(path, ctx)
                ?: return ToolResult(false, "No .xpi file found at '$path'. Put the file in the workspace first, or give its absolute path.")
            val client = host.ensureRunning()
            val fileName = File(path).name.ifEmpty { "extension.xpi" }
            val guestDir = File(host.setup.rootfsDir, "root/linux-browser-extensions").apply { mkdirs() }
            val hostCopy = File(guestDir, fileName)
            hostCopy.writeBytes(xpiBytes)
            val guestPath = "${host.setup.guestExtensionsDir}/$fileName"
            val addonId = client.installAddon(guestPath, temporary)
            ToolResult(true, "Installed extension $addonId from $path (temporary=$temporary). Verify it with browser_linux_screenshot.")
        } catch (e: MarionetteError) {
            ToolResult(false, "Installing the extension failed: ${e.message}")
        }
    }

    private fun readXpiBytes(path: String, ctx: ToolContext): ByteArray? {
        val absolute = File(path)
        if (absolute.isFile) return runCatching { absolute.readBytes() }.getOrNull()
        val shellRoot = ctx.workspace.shellRoot
        if (shellRoot != null) {
            val inWorkspace = File(shellRoot, path)
            if (inWorkspace.isFile) return runCatching { inWorkspace.readBytes() }.getOrNull()
        }
        return runCatching {
            ctx.workspace.resolve(path).openInputStream()?.use { it.readBytes() }
        }.getOrNull()
    }
}

class LinuxBrowserScreenshotTool(private val host: LinuxBrowserHost) : Tool {
    override val name = "browser_linux_screenshot"
    override val description = "Capture a screenshot of the current page in the headless Linux Firefox. The image is shown inline in the chat transcript and saved to the workspace under .harness/screenshots/. Use it to see what the Linux browser actually renders — including whether an installed extension's icon or UI shows up."
    override val parametersSchema = Schema.obj(emptyMap())
    override val isReadOnly = true
    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        return try {
            val client = host.ensureRunning()
            val png = client.takeScreenshot()
            val filename = "linux-browser-${System.currentTimeMillis()}.png"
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
                "Screenshot captured (${png.size} bytes). Saved to $workspaceRelPath and shown in chat transcript.",
                image = com.androidharness.app.core.ImageRef(filename, "image/png"),
            )
        } catch (e: MarionetteError) {
            ToolResult(false, "Linux Firefox screenshot failed: ${e.message}")
        }
    }
}
