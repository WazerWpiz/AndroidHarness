package com.androidharness.app.browser.linux

import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Runs the headless Lightpanda browser inside the Debian rootfs. There is
 * no long-lived browser process and no CDP port in this phase: every agent
 * action is a one-shot `lightpanda fetch` run through proot (see
 * [ProotRunner.runGuest]).
 *
 * Lightpanda has no extensions, no real screenshots (the PNG dump is a
 * text rendering, not a pixel screenshot) and no CDP here — the tools only
 * fetch pages. This is a TEST browser, never a daily driver.
 */
class LinuxBrowserSession(
    private val setup: LinuxBrowserSetup,
) {
    /**
     * Fetches [url] as [format] ("markdown" or "html") and returns the
     * output text. Throws IOException when setup is incomplete or the
     * fetch fails.
     */
    suspend fun fetch(url: String, format: String): String = withContext(Dispatchers.IO) {
        require(format in setOf("markdown", "html")) { "Unknown dump format: $format" }
        if (!setup.isReady()) {
            throw IOException(
                "Linux browser is not set up yet. Open Settings → Browser → Lightpanda and run setup first.",
            )
        }
        val result = setup.prootRunner().runGuest(
            lightpandaFetchArgv(format, url),
            env = ProotDriver.guestEnv,
            timeoutMs = 180_000,
            outputCapChars = 64_000,
        )
        if (!result.ok) {
            throw IOException("Lightpanda fetch failed (exit ${result.exitCode}): ${result.stderr.takeLast(400)}")
        }
        result.stdout
    }

    /**
     * Dumps [url] as a text-render PNG (NOT a pixel screenshot) and returns
     * the PNG bytes. The guest writes the file; the host reads it back, so
     * no binary data crosses a text stream.
     */
    suspend fun dumpPng(url: String): ByteArray = withContext(Dispatchers.IO) {
        if (!setup.isReady()) {
            throw IOException(
                "Linux browser is not set up yet. Open Settings → Browser → Lightpanda and run setup first.",
            )
        }
        val pngFile = File(setup.rootfsDir, "root/lightpanda-page.png")
        runCatching { pngFile.delete() }
        val result = setup.prootRunner().runGuest(
            lightpandaDumpPngArgv(url, "/root/lightpanda-page.png"),
            env = ProotDriver.guestEnv,
            timeoutMs = 180_000,
        )
        if (!result.ok) {
            throw IOException("Lightpanda PNG dump failed (exit ${result.exitCode}): ${result.stderr.takeLast(400)}")
        }
        if (!pngFile.isFile || pngFile.length() == 0L) {
            throw IOException("Lightpanda produced no PNG for $url.")
        }
        pngFile.readBytes()
    }

    /**
     * No long-lived process exists in this phase, so there is nothing
     * running to report or stop. Kept so the host and Settings card do not
     * need a special case.
     */
    val isRunning: Boolean get() = false

    fun stop() {
        // No-op: each fetch is a one-shot proot run, nothing stays alive.
    }
}

/** argv for `lightpanda fetch --dump <format> <url>` inside the guest. */
internal fun lightpandaFetchArgv(format: String, url: String): List<String> =
    listOf("/root/lightpanda", "fetch", "--dump", format, url)

/**
 * argv for a PNG dump: the guest shell redirects the PNG bytes to
 * [guestPngPath] so the host can read the file back.
 */
internal fun lightpandaDumpPngArgv(url: String, guestPngPath: String): List<String> =
    listOf(
        "/bin/sh", "-c",
        "/root/lightpanda fetch --dump png ${ProotDriver.shellQuote(url)} > ${ProotDriver.shellQuote(guestPngPath)}",
    )
