package com.androidharness.app.browser

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * A browser that runs real extensions on Android. The in-app preview is an
 * android.webkit.WebView, which has no extension API at all, so the only way to
 * give a page its extensions is to hand the URL to another app.
 *
 * Android's Chrome ships no extensions and never will, so Chrome is deliberately
 * absent. Firefox runs WebExtensions from addons.mozilla.org; Edge, Brave and
 * Lemur package Chromium with the extension flag enabled. Kiwi used to, but was
 * discontinued in January 2025.
 */
internal data class ExtensionBrowser(
    /** Stable id saved in preferences, never shown. */
    val id: String,
    /** Brand name, used when the package manager cannot supply a label. */
    val name: String,
    /** Release package first, then betas that share the same extension support. */
    val packages: List<String>,
)

/** One catalog entry that this device actually has installed. */
internal data class InstalledExtensionBrowser(
    val browser: ExtensionBrowser,
    val packageName: String,
    /** The app's own label, so the UI reads "Firefox Beta" when that is what is installed. */
    val label: String,
)

/**
 * Which installed browsers can run extensions, and which one the user picked.
 *
 * Every package below is also declared in AndroidManifest's `<queries>`, because
 * Android 11+ hides packages the app never asked about and `getPackageInfo` would
 * answer NameNotFoundException for an installed browser without it.
 */
internal object ExtensionBrowsers {
    private const val PREFS = "extension_browser"
    private const val KEY_PREFERRED = "preferred_id"

    /** Order here is the order the settings list shows. */
    val catalog: List<ExtensionBrowser> = listOf(
        ExtensionBrowser("firefox", "Firefox", listOf("org.mozilla.firefox", "org.mozilla.fenix", "org.mozilla.firefox_beta")),
        ExtensionBrowser("edge", "Microsoft Edge", listOf("com.microsoft.emmx")),
        ExtensionBrowser("brave", "Brave", listOf("com.brave.browser", "com.brave.browser_beta", "com.brave.browser_nightly")),
        ExtensionBrowser("lemur", "Lemur", listOf("com.lemurbrowser.exts", "com.lemurbrowser.exts.beta")),
    )

    /** Only the browsers present on this device, in [catalog] order. */
    fun installed(context: Context): List<InstalledExtensionBrowser> = catalog.mapNotNull { browser ->
        val packageName = browser.packages.firstOrNull { installedPackage(context, it) } ?: return@mapNotNull null
        InstalledExtensionBrowser(browser, packageName, labelOf(context, packageName) ?: browser.name)
    }

    private fun installedPackage(context: Context, packageName: String): Boolean =
        runCatching { context.packageManager.getPackageInfo(packageName, 0) }.isSuccess

    private fun labelOf(context: Context, packageName: String): String? = runCatching {
        val info = context.packageManager.getApplicationInfo(packageName, 0)
        context.packageManager.getApplicationLabel(info).toString()
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** The saved choice, or null when the user never picked one. */
    fun preferredId(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PREFERRED, null)

    /** Saving null forgets the choice, so the first installed browser takes over again. */
    fun setPreferredId(context: Context, id: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .apply { if (id == null) remove(KEY_PREFERRED) else putString(KEY_PREFERRED, id) }
            .apply()
    }

    /** The saved browser when it is still installed, otherwise the first installed one. */
    fun preferred(
        context: Context,
        installed: List<InstalledExtensionBrowser> = installed(context),
    ): InstalledExtensionBrowser? = chooseBrowser(installed, preferredId(context))

    /** Hands the URL to one browser only; false means it could not be launched. */
    fun open(context: Context, browser: InstalledExtensionBrowser, url: String): Boolean = runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .setPackage(browser.packageName)
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.isSuccess
}

/**
 * Pure selection rule: the saved browser if it is still installed, otherwise the
 * first installed one. Kept out of [ExtensionBrowsers.preferred] so a unit test
 * can cover it without an Android Context.
 */
internal fun chooseBrowser(
    installed: List<InstalledExtensionBrowser>,
    preferredId: String?,
): InstalledExtensionBrowser? =
    installed.firstOrNull { it.browser.id == preferredId } ?: installed.firstOrNull()

/**
 * Where browser_open_external sends a URL.
 *
 * An extension-capable browser wins whenever one is installed: that is the
 * point of the hand-off, and the system default on most phones is Chrome,
 * which runs no extensions. The system default is only correct when the user
 * picked it (the chooser's own row) or when nothing else is installed.
 */
internal sealed interface ExternalOpenTarget {
    data class ExtensionBrowser(val browser: InstalledExtensionBrowser) : ExternalOpenTarget
    data object SystemDefault : ExternalOpenTarget
}

/** Pure decision behind [ExtensionBrowsers.preferred] for the agent's open. */
internal fun externalOpenTarget(preferred: InstalledExtensionBrowser?): ExternalOpenTarget =
    if (preferred != null) ExternalOpenTarget.ExtensionBrowser(preferred)
    else ExternalOpenTarget.SystemDefault
