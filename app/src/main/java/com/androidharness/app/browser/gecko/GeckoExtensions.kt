package com.androidharness.app.browser.gecko

import android.content.Context
import android.net.Uri
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController

/**
 * A permission prompt Gecko raised while installing an extension.
 *
 * The extension id and permissions are only known after Gecko has unpacked the
 * .xpi, so the user decides here instead of before the download.
 */
internal data class ExtensionInstallPrompt(
    val name: String,
    val permissions: List<String>,
)

/**
 * Installed extensions of the GeckoView browser.
 *
 * Every call returns a [GeckoResult] because Gecko answers on its own thread;
 * the screen collects the answers and never blocks. Installs are user-initiated
 * from the extensions panel, so the prompt delegate always forwards the decision
 * to that screen rather than approving on the user's behalf.
 */
internal object GeckoExtensions {
    private val _installPrompt = MutableStateFlow<ExtensionInstallPrompt?>(null)
    val installPrompt: StateFlow<ExtensionInstallPrompt?> = _installPrompt.asStateFlow()

    private var pendingInstall: GeckoResult<WebExtension.PermissionPromptResponse>? = null

    fun attachTo(runtime: GeckoRuntime) {
        runtime.webExtensionController.promptDelegate = object : WebExtensionController.PromptDelegate {
            override fun onInstallPromptRequest(
                extension: WebExtension,
                permissions: Array<String>,
                origins: Array<String>,
                dataCollectionPermissions: Array<String>,
            ): GeckoResult<WebExtension.PermissionPromptResponse> {
                val answer = GeckoResult<WebExtension.PermissionPromptResponse>()
                pendingInstall = answer
                _installPrompt.value = ExtensionInstallPrompt(
                    name = extension.metaData.name ?: extension.id,
                    permissions = (permissions.toList() + origins.toList()).distinct(),
                )
                return answer
            }

            // Updates keep the permissions the user already approved.
            override fun onUpdatePrompt(
                extension: WebExtension,
                addedPermissions: Array<String>,
                addedOrigins: Array<String>,
                dataCollectionPermissions: Array<String>,
            ): GeckoResult<AllowOrDeny> = GeckoResult.allow()
        }
    }

    /** Answers the prompt Gecko is waiting on; false installs nothing. */
    fun answerInstallPrompt(granted: Boolean) {
        val answer = pendingInstall ?: return
        pendingInstall = null
        _installPrompt.value = null
        answer.complete(WebExtension.PermissionPromptResponse(granted, false, false))
    }

    fun list(context: Context): GeckoResult<List<WebExtension>> = controller(context).list()

    /**
     * Installs a .xpi handed over by the system file picker.
     *
     * Gecko reads the bundle from a path, so the picked document is copied into
     * the app cache first; the picker's content URI is not dereferenceable from
     * Gecko's own process.
     */
    fun installFromFile(context: Context, source: Uri): GeckoResult<WebExtension> = runCatching {
        val directory = File(context.cacheDir, "gecko-extensions").apply { mkdirs() }
        val target = File(directory, "install-${System.currentTimeMillis()}.xpi")
        context.contentResolver.openInputStream(source)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        } ?: error("could not read the picked file")
        controller(context).install(
            Uri.fromFile(target).toString(),
            WebExtensionController.INSTALLATION_METHOD_FROM_FILE,
        )
    }.getOrElse { error -> GeckoResult.fromException(error) }

    /** Installs the .xpi at an https URL, which covers addons.mozilla.org listings. */
    fun installFromUrl(context: Context, url: String): GeckoResult<WebExtension> =
        controller(context).install(url.trim(), WebExtensionController.INSTALLATION_METHOD_RTAMO)

    fun setEnabled(context: Context, extension: WebExtension, enabled: Boolean): GeckoResult<WebExtension> =
        if (enabled) {
            controller(context).enable(extension, WebExtensionController.EnableSource.USER)
        } else {
            controller(context).disable(extension, WebExtensionController.EnableSource.USER)
        }

    private fun controller(context: Context) = GeckoRuntimeHolder.runtime(context).webExtensionController
}
