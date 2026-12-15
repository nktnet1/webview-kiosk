package uk.nktnet.webviewkiosk.ui.components.setting.permissions

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DividerDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.data.permissions.SitePermissionListState
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.ui.components.common.SystemSafeAlertDialog as AlertDialog
import uk.nktnet.webviewkiosk.utils.getPermissionDisplay

@Composable
fun SitePermissionsList(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val userSettings = remember(context) { UserSettings(context) }
    val repository = remember { SystemSettings(context).sitePermissions }
    val permissionsFlow = remember(repository) { repository.observe() }
    val state by
        permissionsFlow.collectAsState(initial = SitePermissionListState.Loading)
    val scope = rememberCoroutineScope()
    val sitePermissions = (state as? SitePermissionListState.Ready)?.grants.orEmpty()

    var activeSite by remember { mutableStateOf<String?>(null) }
    var showEditDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }

    if (state !is SitePermissionListState.Ready) {
        Box(modifier = modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text =
                    stringResource(
                        if (state == SitePermissionListState.Loading) {
                            R.string.ui_loading_site_permissions
                        } else {
                            R.string.ui_site_permission_storage_unavailable
                        },
                    ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        return
    }
    if (sitePermissions.isEmpty()) {
        Box(modifier = modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                text =
                    stringResource(
                        R.string.ui_no_site_permissions_have_been_granted,
                    ),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = modifier.fillMaxWidth(),
            )
        }
    } else {
        LazyColumn(modifier = modifier) {
            items(sitePermissions.toList(), key = { it.first }) { [origin, resources]
                ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = origin,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        resources.forEach { res ->
                            Text(
                                stringResource(
                                    R.string.ui_value,
                                    getPermissionDisplay(res),
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    Box {
                        IconButton(
                            onClick = {
                                activeSite = origin
                                menuExpanded = true
                            },
                        ) {
                            Icon(
                                painter =
                                    painterResource(R.drawable.outline_more_vert_24),
                                contentDescription =
                                    stringResource(R.string.ui_menu),
                                modifier = Modifier.size(32.dp),
                            )
                        }

                        DropdownMenu(
                            expanded = menuExpanded && activeSite == origin,
                            onDismissRequest = { menuExpanded = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.ui_edit)) },
                                onClick = {
                                    showEditDialog = true
                                    menuExpanded = false
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.ui_delete)) },
                                onClick = {
                                    showDeleteDialog = true
                                    menuExpanded = false
                                },
                            )
                        }
                    }
                }

                HorizontalDivider(
                    color = DividerDefaults.color,
                    thickness = DividerDefaults.Thickness,
                )
            }
        }
    }

    if (showEditDialog && activeSite != null) {
        val originalResources =
            remember(activeSite) { sitePermissions[activeSite].orEmpty() }
        var tempResources by
            remember(activeSite) { mutableStateOf(originalResources) }

        AlertDialog(
            onDismissRequest = { showEditDialog = false },
            title = {
                Text(
                    text = activeSite ?: "",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            text = {
                Column {
                    if (tempResources.isEmpty()) {
                        Text(
                            text =
                                stringResource(
                                    R.string.ui_all_permissions_will_be_removed,
                                ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        return@Column
                    }
                    tempResources.forEach { res ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                getPermissionDisplay(res),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = { tempResources = tempResources - res },
                            ) {
                                Icon(
                                    painter =
                                        painterResource(
                                            R.drawable.baseline_clear_24,
                                        ),
                                    contentDescription =
                                        stringResource(
                                            R.string.ui_remove_permission,
                                        ),
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (!AuthenticationManager.canSaveSettings(userSettings)) {
                            return@TextButton
                        }
                        activeSite?.let {
                            repository.enqueueRevoke(
                                it,
                                originalResources - tempResources,
                            )
                        }
                        showEditDialog = false
                    },
                ) {
                    Text(stringResource(R.string.ui_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showEditDialog = false }) {
                    Text(stringResource(R.string.ui_cancel))
                }
            },
        )
    }

    if (showDeleteDialog && activeSite != null) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = {
                Text(
                    text = "$activeSite",
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            text = {
                Text(
                    stringResource(
                        R.string
                            .ui_are_you_sure_you_want_to_remove_all_permissions_for_th,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (!AuthenticationManager.canSaveSettings(userSettings)) {
                            return@TextButton
                        }
                        activeSite?.let {
                            val deletion = repository.revokeAll(it)
                            scope.launch {
                                if (deletion.await()) {
                                    ToastManager.show(
                                        context,
                                        context.getString(
                                            R.string.ui_deleted_value,
                                            it,
                                        ),
                                    )
                                }
                            }
                        }
                        showDeleteDialog = false
                    },
                ) {
                    Text(
                        text = stringResource(R.string.ui_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text(stringResource(R.string.ui_cancel))
                }
            },
        )
    }
}
