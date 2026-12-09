package com.androidharness.app.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidharness.app.AppContainer
import com.androidharness.app.R
import com.androidharness.app.tools.mcp.ZwordSetup
import com.androidharness.app.ui.theme.LocalStatusColors
import com.androidharness.app.tools.mcp.ZwordSetupManager
import kotlinx.coroutines.launch

/**
 * Zword setup card (design A: Bionic stdio, no loopback port).
 *
 * Lives in the MCP page. The only install path that works today is a local
 * Bionic build: the user picks the two binaries (`zword-mcp`, then `zword`),
 * the manager checks they are aarch64 ELFs, moves them to `linux/bin/`,
 * rescans the shims and registers the stdio server. "Install from GitHub"
 * checks `releases/latest` and only downloads when the release has a
 * compatible Android asset with a matching `.sha256` — until upstream ships
 * an Android build it honestly reports that there is nothing to download.
 */
@Composable
internal fun ZwordSetupSection(container: AppContainer) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val manager = remember(appContext) {
        ZwordSetupManager(appContext, container.linuxEnv, container.mcp)
    }
    val statuses by container.mcp.statuses.collectAsStateWithLifecycle(initialValue = emptyMap())

    var installed by remember { mutableStateOf<ZwordSetup.Installed?>(null) }
    var binariesPresent by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }
    var update by remember { mutableStateOf<ZwordSetup.ReleaseCheck?>(null) }
    var pendingMcpUri by remember { mutableStateOf<Uri?>(null) }
    var awaitingCliPick by remember { mutableStateOf(false) }

    fun refresh() {
        installed = manager.installedState()
        binariesPresent = manager.isInstalled()
    }

    fun stepText(step: ZwordSetup.InstallStep): String = context.getString(
        when (step) {
            ZwordSetup.InstallStep.COPYING -> R.string.zword_installing
            ZwordSetup.InstallStep.VERIFYING -> R.string.zword_verifying
            ZwordSetup.InstallStep.REGISTERING -> R.string.zword_registering
            ZwordSetup.InstallStep.TESTING -> R.string.zword_testing
        },
    )

    fun finishInstall(result: Result<ZwordSetup.InstallResult>) {
        busy = null
        result.fold(
            onSuccess = { r ->
                refresh()
                update = null
                if (r.testError != null) {
                    message = context.getString(
                        R.string.zword_installed_test_failed,
                        r.version ?: "?",
                        r.testError,
                    )
                    messageIsError = true
                } else {
                    message = context.getString(
                        R.string.zword_installed_ok,
                        r.version ?: "?",
                        (r.toolCount ?: 0).toString(),
                    )
                    messageIsError = false
                }
            },
            onFailure = { e ->
                message = context.getString(
                    R.string.zword_install_failed,
                    e.message ?: "unknown error",
                )
                messageIsError = true
            },
        )
    }

    fun installLocal(mcpUri: Uri, cliUri: Uri) {
        scope.launch {
            busy = context.getString(R.string.zword_installing)
            message = null
            messageIsError = false
            val result = manager.installFromLocalBinaries(
                context.contentResolver,
                mcpUri,
                cliUri,
            ) { step -> busy = stepText(step) }
            finishInstall(result)
        }
    }

    /** Human-readable text for a release check; second value is "is error". */
    fun describe(check: ZwordSetup.ReleaseCheck): Pair<String, Boolean> = when (check) {
        ZwordSetup.ReleaseCheck.NoRelease ->
            context.getString(R.string.zword_no_release) to false
        is ZwordSetup.ReleaseCheck.UpToDate ->
            context.getString(R.string.zword_up_to_date, check.tag) to false
        is ZwordSetup.ReleaseCheck.UpdateAvailable ->
            if (check.sha256 == null) {
                context.getString(R.string.zword_no_checksum, check.tag) to true
            } else {
                context.getString(R.string.zword_update_available, check.tag) to false
            }
        is ZwordSetup.ReleaseCheck.UpdateAvailableNoAsset ->
            context.getString(R.string.zword_no_android_asset, check.tag) to false
        ZwordSetup.ReleaseCheck.RateLimited ->
            context.getString(R.string.zword_rate_limited) to false
        is ZwordSetup.ReleaseCheck.Error -> check.message to true
    }

    fun installFromGitHub() {
        scope.launch {
            busy = context.getString(R.string.zword_checking)
            message = null
            messageIsError = false
            val check = manager.checkUpdate()
            update = check
            if (check !is ZwordSetup.ReleaseCheck.UpdateAvailable || check.sha256 == null) {
                busy = null
                val (text, isError) = describe(check)
                message = text
                messageIsError = isError
                return@launch
            }
            busy = context.getString(R.string.zword_downloading, check.asset.name)
            val result = manager.installFromRelease(check.asset, check.sha256) { step ->
                busy = stepText(step)
            }
            finishInstall(result)
        }
    }

    fun checkForUpdate() {
        scope.launch {
            busy = context.getString(R.string.zword_checking)
            message = null
            messageIsError = false
            val check = manager.checkUpdate()
            busy = null
            update = check
            val (text, isError) = describe(check)
            message = text
            messageIsError = isError
        }
    }

    fun updateNow(check: ZwordSetup.ReleaseCheck.UpdateAvailable) {
        val sha = check.sha256 ?: return
        scope.launch {
            busy = context.getString(R.string.zword_downloading, check.asset.name)
            message = null
            messageIsError = false
            val result = manager.installFromRelease(check.asset, sha) { step ->
                busy = stepText(step)
            }
            finishInstall(result)
        }
    }

    fun remove() {
        scope.launch {
            busy = context.getString(R.string.zword_removing)
            message = null
            messageIsError = false
            manager.remove().fold(
                onSuccess = {
                    busy = null
                    refresh()
                    update = null
                    message = context.getString(R.string.zword_removed)
                },
                onFailure = { e ->
                    busy = null
                    message = context.getString(
                        R.string.zword_install_failed,
                        e.message ?: "unknown error",
                    )
                    messageIsError = true
                },
            )
        }
    }

    val pickCli = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val mcpUri = pendingMcpUri
        pendingMcpUri = null
        if (uri == null || mcpUri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }.onFailure { /* persistable grant is best-effort; the transient grant covers the install */ }
        installLocal(mcpUri, uri)
    }
    val pickMcp = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }.onFailure { /* persistable grant is best-effort; the transient grant covers the install */ }
        pendingMcpUri = uri
        message = context.getString(R.string.zword_pick_cli_now)
        messageIsError = false
        awaitingCliPick = true
    }

    LaunchedEffect(awaitingCliPick) {
        if (awaitingCliPick) {
            awaitingCliPick = false
            pickCli.launch(arrayOf("*/*"))
        }
    }
    LaunchedEffect(Unit) {
        // Repairs installs made before the store/samples dirs were created
        // at install time: without them zword-mcp dies before `initialize`.
        manager.ensureServerDirs()
        refresh()
    }

    val serverStatus = statuses[ZwordSetup.SERVER_NAME]
    val serverRunning = serverStatus?.state == "connected"
    val toolNames = remember(serverStatus) { container.mcp.toolNames(ZwordSetup.SERVER_NAME) }
    val version = installed?.version

    SettingsPanel(Modifier.fillMaxWidth().settingsAnchor(R.string.zword_title)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(9.dp)
                        .background(
                            when {
                                serverRunning -> LocalStatusColors.current.success
                                binariesPresent -> MaterialTheme.colorScheme.outlineVariant
                                else -> MaterialTheme.colorScheme.outlineVariant
                            },
                            CircleShape,
                        ),
                )
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.zword_title), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.zword_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                StatusText(
                    when {
                        serverRunning -> stringResource(R.string.zword_server_running)
                        binariesPresent && version != null ->
                            stringResource(R.string.zword_installed_version, version)
                        binariesPresent -> stringResource(R.string.zword_installed)
                        else -> stringResource(R.string.zword_not_installed)
                    },
                    ok = serverRunning,
                )
            }

            Text(
                when {
                    serverRunning -> stringResource(
                        R.string.ui_connected_tools,
                        (serverStatus.toolCount).toString(),
                    )
                    serverStatus?.state == "failed" -> stringResource(
                        R.string.ui_failed,
                        (serverStatus.error?.take(110) ?: "unknown error"),
                    )
                    binariesPresent -> stringResource(R.string.zword_note)
                    else -> stringResource(R.string.zword_install_hint)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (toolNames.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val shown = toolNames.take(4)
                    shown.forEach { name ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                        ) {
                            Text(
                                name,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                    if (toolNames.size > shown.size) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                        ) {
                            Text(
                                stringResource(
                                    R.string.zword_tools_more,
                                    (toolNames.size - shown.size).toString(),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }

            message?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (messageIsError) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            busy?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!binariesPresent) {
                Button(
                    onClick = { pickMcp.launch(arrayOf("*/*")) },
                    enabled = busy == null,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.zword_install_local)) }
                OutlinedButton(
                    onClick = ::installFromGitHub,
                    enabled = busy == null,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.zword_install_github)) }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = ::checkForUpdate,
                        enabled = busy == null,
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.zword_check_update)) }
                    val pending = update as? ZwordSetup.ReleaseCheck.UpdateAvailable
                    if (pending?.sha256 != null) {
                        Button(
                            onClick = { updateNow(pending) },
                            enabled = busy == null,
                        ) { Text(stringResource(R.string.zword_update_now)) }
                    }
                    TextButton(
                        onClick = ::remove,
                        enabled = busy == null,
                    ) { Text(stringResource(R.string.settings_action_remove)) }
                }
            }
        }
    }
}
