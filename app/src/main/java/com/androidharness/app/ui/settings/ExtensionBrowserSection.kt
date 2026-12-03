package com.androidharness.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.androidharness.app.R
import com.androidharness.app.browser.ExtensionBrowsers
import com.androidharness.app.browser.InstalledExtensionBrowser

/**
 * Picks the browser that receives a page from the preview sheet.
 *
 * Only browsers that are actually installed are listed: a saved choice for an
 * uninstalled app would silently do nothing, so the choice is by app id and the
 * list is rebuilt from the package manager every time the page opens.
 */
@Composable
internal fun ExtensionBrowserSection() {
    val context = LocalContext.current
    val installed = remember { ExtensionBrowsers.installed(context) }
    var preferredId by remember { mutableStateOf(ExtensionBrowsers.preferredId(context)) }
    val selectedId = preferredId ?: installed.firstOrNull()?.browser?.id

    SettingsPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.browser_ext_extension_browsers), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(R.string.browser_ext_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (installed.isEmpty()) {
            Text(
                stringResource(R.string.browser_ext_none),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            )
        } else {
            installed.forEachIndexed { index, browser ->
                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                ExtensionBrowserRow(
                    browser = browser,
                    selected = browser.browser.id == selectedId,
                    onSelect = {
                        preferredId = browser.browser.id
                        ExtensionBrowsers.setPreferredId(context, browser.browser.id)
                    },
                )
            }
        }
    }
}

@Composable
private fun ExtensionBrowserRow(
    browser: InstalledExtensionBrowser,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(browser.label, style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(R.string.browser_ext_supports),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
