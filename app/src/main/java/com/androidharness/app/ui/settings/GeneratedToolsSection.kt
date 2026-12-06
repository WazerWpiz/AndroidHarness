package com.androidharness.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidharness.app.AppContainer
import com.androidharness.app.R
import com.androidharness.app.tools.GENERATED_TOOLS_GLOBAL_SCOPE
import com.androidharness.app.tools.GeneratedToolManifest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * Tools the agent wrote for itself. Lists every generated tool with its
 * interpreter, network flag, scope, and creator chat; each row can be
 * switched off or deleted, and expands to show the script it runs.
 */
@Composable
internal fun GeneratedToolsSection(container: AppContainer) {
    val store = container.generatedTools
    val scope = rememberCoroutineScope()
    val current by container.workspace.current.collectAsStateWithLifecycle(initialValue = null)
    val revision by store.revision.collectAsStateWithLifecycle()
    var tools by remember { mutableStateOf<List<GeneratedToolManifest>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var deleting by remember { mutableStateOf<GeneratedToolManifest?>(null) }
    var expanded by remember { mutableStateOf(setOf<String>()) }
    var scripts by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    val projectDir = current?.shellRoot?.resolve(".harness/tools")
    val projectScope = projectDir?.let { runCatching { it.canonicalPath }.getOrNull() }

    LaunchedEffect(store, revision, projectDir) {
        loading = true
        try {
            tools = withContext(Dispatchers.IO) { store.list() }
            error = null
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message }
        finally { loading = false }
    }

    fun refreshScript(record: GeneratedToolManifest) {
        scope.launch {
            val text = withContext(Dispatchers.IO) { store.readScript(record) }
            if (text != null) scripts = scripts + (record.id to text)
        }
    }

    if (loading) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    Text(
        stringResource(R.string.generated_tools_page_desc),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    if (!loading && tools.isEmpty()) {
        Text(stringResource(R.string.generated_tools_empty), style = MaterialTheme.typography.bodyMedium)
    }
    tools.forEach { record ->
        val enabled = record.enabledIn(projectScope)
        val isExpanded = record.id in expanded
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(record.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            record.registryName,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { checked ->
                            scope.launch {
                                runCatching { withContext(Dispatchers.IO) { store.setEnabled(record.id, checked) } }
                                    .onFailure { error = it.message }
                            }
                        },
                    )
                    IconButton(onClick = { deleting = record }) {
                        Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.generated_tools_delete))
                    }
                }
                Text(record.description, style = MaterialTheme.typography.bodyMedium)
                Text(
                    listOf(
                        record.interpreter,
                        if (record.network) stringResource(R.string.generated_tools_network) else null,
                        if (record.readOnly) stringResource(R.string.generated_tools_read_only) else null,
                        if (record.scope == GENERATED_TOOLS_GLOBAL_SCOPE) stringResource(R.string.generated_tools_scope_global)
                        else stringResource(R.string.generated_tools_scope_project),
                    ).filterNotNull().joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(
                        R.string.generated_tools_created,
                        DateFormat.getDateInstance().format(Date(record.createdAt)),
                        record.source.take(8).ifBlank { "—" },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = {
                    expanded = if (isExpanded) expanded - record.id else expanded + record.id
                    if (!isExpanded) refreshScript(record)
                }) {
                    Text(stringResource(if (isExpanded) R.string.generated_tools_hide_script else R.string.generated_tools_show_script))
                }
                if (isExpanded) {
                    val script = scripts[record.id] ?: ""
                    Box(
                        Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    ) {
                        Text(script, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
    deleting?.let { record ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.generated_tools_delete_title)) },
            text = { Text(stringResource(R.string.generated_tools_delete_body, record.name)) },
            confirmButton = {
                TextButton(onClick = {
                    val target = record
                    deleting = null
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { store.delete(target.id) } }
                            .onFailure { error = it.message }
                    }
                }) { Text(stringResource(R.string.generated_tools_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.settings_action_cancel)) }
            },
        )
    }
}
