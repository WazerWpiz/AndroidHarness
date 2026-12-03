package com.androidharness.app.browser.gecko

import android.content.Context
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings

/**
 * The single GeckoRuntime of the process.
 *
 * Gecko keeps its profile, installed extensions and child processes inside the
 * runtime, so a second instance would start a second engine and a second copy of
 * the extension store. Gating it here keeps the browser screen cheap to reopen.
 *
 * This is separate from the in-app preview: nothing in this package is reachable
 * from BrowserController or the browser_* tools, so the agent keeps driving the
 * WebView it has always driven.
 */
internal object GeckoRuntimeHolder {
    @Volatile private var runtime: GeckoRuntime? = null

    /** Must be called on the main thread, like every GeckoView entry point. */
    fun runtime(context: Context): GeckoRuntime {
        runtime?.let { return it }
        return synchronized(this) {
            runtime ?: GeckoRuntime.create(
                context.applicationContext,
                GeckoRuntimeSettings.Builder()
                    // No debugging surface and no console plumbing: this screen is
                    // for the user, and the agent never sees it.
                    .consoleOutput(false)
                    .remoteDebuggingEnabled(false)
                    .build(),
            ).also { created ->
                GeckoExtensions.attachTo(created)
                runtime = created
            }
        }
    }
}
