package com.androidharness.app.ui.gecko

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.androidharness.app.R
import com.androidharness.app.browser.gecko.ExtensionInstallPrompt
import com.androidharness.app.browser.gecko.GeckoExtensions
import com.androidharness.app.browser.gecko.GeckoRuntimeHolder
import com.androidharness.app.browser.gecko.geckoAddressUrl
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension

/**
 * Address bar, history and reload on top of one GeckoView session, plus the
 * extensions panel that installs, lists and toggles Firefox add-ons.
 *
 * One session is deliberate: tabs are not part of this screen yet, and a second
 * session would need its own GeckoView and history stack.
 */
@Composable
internal fun GeckoBrowserScreen(initialUrl: String, onClose: () -> Unit) {
    val context = LocalContext.current
    val runtime = remember(context) { GeckoRuntimeHolder.runtime(context) }

    var address by rememberSaveable { mutableStateOf(initialUrl) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var showExtensions by rememberSaveable { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var linkDialogOpen by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var extensions by remember { mutableStateOf<List<WebExtension>>(emptyList()) }
    var extensionsLoaded by remember { mutableStateOf(false) }
    var pendingExtensionCount by remember { mutableIntStateOf(0) }

    val session = remember {
        GeckoSession().apply {
            navigationDelegate = object : GeckoSession.NavigationDelegate {
                override fun onLocationChange(
                    geckoSession: GeckoSession,
                    url: String?,
                    perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                    hasUserGesture: Boolean,
                ) {
                    // Null means the page has no address yet, e.g. during a data: load.
                    if (url != null) address = url
                }

                override fun onCanGoBack(geckoSession: GeckoSession, value: Boolean) {
                    canGoBack = value
                }

                override fun onCanGoForward(geckoSession: GeckoSession, value: Boolean) {
                    canGoForward = value
                }
            }
            progressDelegate = object : GeckoSession.ProgressDelegate {
                override fun onPageStart(geckoSession: GeckoSession, url: String) {
                    loading = true
                }

                override fun onPageStop(geckoSession: GeckoSession, success: Boolean) {
                    loading = false
                }
            }
        }
    }

    DisposableEffect(session, runtime) {
        session.open(runtime)
        session.loadUri(geckoAddressUrl(initialUrl))
        onDispose { session.close() }
    }

    val goToAddress: () -> Unit = {
        val url = geckoAddressUrl(address)
        address = url
        session.loadUri(url)
    }

    val refreshExtensions: () -> Unit = {
        GeckoExtensions.list(context).accept(
            { installed ->
                extensions = installed.orEmpty().sortedBy { it.metaData.name.orEmpty().lowercase() }
                extensionsLoaded = true
            },
            { message = context.getString(R.string.gecko_browser_list_failed) },
        )
    }

    val pickXpi = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pendingExtensionCount += 1
            GeckoExtensions.installFromFile(context, uri).accept(
                { installed ->
                    pendingExtensionCount -= 1
                    message = context.getString(R.string.gecko_browser_installed, installed?.metaData?.name.orEmpty())
                    refreshExtensions()
                },
                { error ->
                    pendingExtensionCount -= 1
                    message = context.getString(R.string.gecko_browser_install_failed, error?.message.orEmpty())
                },
            )
        }
    }

    val installFromLink: (String) -> Unit = { url ->
        pendingExtensionCount += 1
        GeckoExtensions.installFromUrl(context, url).accept(
            { installed ->
                pendingExtensionCount -= 1
                message = context.getString(R.string.gecko_browser_installed, installed?.metaData?.name.orEmpty())
                refreshExtensions()
            },
            { error ->
                pendingExtensionCount -= 1
                message = context.getString(R.string.gecko_browser_install_failed, error?.message.orEmpty())
            },
        )
    }

    BackHandler(enabled = showExtensions || canGoBack) {
        if (showExtensions) showExtensions = false else session.goBack()
    }

    GeckoExtensions.installPrompt.collectAsState().value?.let { prompt ->
        ExtensionPermissionDialog(prompt)
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        if (showExtensions) {
            ExtensionsPanel(
                extensions = extensions,
                loaded = extensionsLoaded,
                busy = pendingExtensionCount > 0,
                onBack = { showExtensions = false },
                onRefresh = refreshExtensions,
                onInstallFile = { pickXpi.launch(arrayOf("*/*")) },
                onInstallLink = { linkDialogOpen = true },
                onToggle = { extension, enabled ->
                    GeckoExtensions.setEnabled(context, extension, enabled).accept(
                        { refreshExtensions() },
                        { message = context.getString(R.string.gecko_browser_toggle_failed) },
                    )
                },
            )
        } else {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                IconButton(onClick = { session.goBack() }, enabled = canGoBack) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.gecko_browser_back),
                    )
                }
                IconButton(onClick = { session.goForward() }, enabled = canGoForward) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = stringResource(R.string.gecko_browser_forward),
                    )
                }
                IconButton(onClick = { if (loading) session.stop() else session.reload() }) {
                    Icon(
                        if (loading) Icons.Filled.Close else Icons.Filled.Refresh,
                        contentDescription = stringResource(
                            if (loading) R.string.gecko_browser_stop else R.string.gecko_browser_reload,
                        ),
                    )
                }
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium,
                    label = { Text(stringResource(R.string.gecko_browser_address)) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { goToAddress() }),
                )
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.gecko_browser_more))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.gecko_browser_extensions)) },
                        leadingIcon = { Icon(Icons.Outlined.Extension, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            showExtensions = true
                            refreshExtensions()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.gecko_browser_close)) },
                        leadingIcon = { Icon(Icons.Filled.Close, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onClose()
                        },
                    )
                }
            }
            HorizontalDivider()
            message?.let { text ->
                Surface(color = MaterialTheme.colorScheme.errorContainer) {
                    Text(
                        text,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
            AndroidView(
                factory = { viewContext -> GeckoView(viewContext).apply { setSession(session) } },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }

    if (linkDialogOpen) {
        var link by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { linkDialogOpen = false },
            title = { Text(stringResource(R.string.gecko_browser_link_title)) },
            text = {
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = {
                        if (link.isNotBlank()) {
                            linkDialogOpen = false
                            showExtensions = true
                            installFromLink(link)
                        }
                    }),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = link.isNotBlank(),
                    onClick = {
                        linkDialogOpen = false
                        showExtensions = true
                        installFromLink(link)
                    },
                ) { Text(stringResource(R.string.gecko_browser_install)) }
            },
            dismissButton = {
                TextButton(onClick = { linkDialogOpen = false }) {
                    Text(stringResource(R.string.gecko_browser_cancel))
                }
            },
        )
    }
}

/**
 * Gecko will not finish installing without an answer here, so the dialog's
 * dismissal counts as a denial.
 */
@Composable
private fun ExtensionPermissionDialog(prompt: ExtensionInstallPrompt) {
    AlertDialog(
        onDismissRequest = { GeckoExtensions.answerInstallPrompt(false) },
        title = { Text(stringResource(R.string.gecko_browser_permissions_title, prompt.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.gecko_browser_permissions_body))
                prompt.permissions.forEach { permission ->
                    Text(permission, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { GeckoExtensions.answerInstallPrompt(true) }) {
                Text(stringResource(R.string.gecko_browser_allow))
            }
        },
        dismissButton = {
            TextButton(onClick = { GeckoExtensions.answerInstallPrompt(false) }) {
                Text(stringResource(R.string.gecko_browser_deny))
            }
        },
    )
}

@Composable
private fun ExtensionsPanel(
    extensions: List<WebExtension>,
    loaded: Boolean,
    busy: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onInstallFile: () -> Unit,
    onInstallLink: () -> Unit,
    onToggle: (WebExtension, Boolean) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.gecko_browser_back),
                )
            }
            Text(
                stringResource(R.string.gecko_browser_extensions),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onRefresh) {
                Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.gecko_browser_reload))
            }
        }
        HorizontalDivider()

        if (extensions.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(16.dp)) {
                Text(
                    stringResource(R.string.gecko_browser_no_extensions),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(extensions, key = { it.id }) { extension ->
                    ExtensionRow(
                        extension = extension,
                        onToggle = { enabled -> onToggle(extension, enabled) },
                    )
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                }
            }
        }

        HorizontalDivider()
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(onClick = onInstallFile, enabled = !busy) {
                Text(stringResource(R.string.gecko_browser_install_file))
            }
            TextButton(onClick = onInstallLink, enabled = !busy) {
                Text(stringResource(R.string.gecko_browser_install_link))
            }
        }
    }
}

@Composable
private fun ExtensionRow(extension: WebExtension, onToggle: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                extension.metaData.name.orEmpty(),
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                extension.metaData.version,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = extension.metaData.enabled,
            onCheckedChange = onToggle,
        )
    }
}
