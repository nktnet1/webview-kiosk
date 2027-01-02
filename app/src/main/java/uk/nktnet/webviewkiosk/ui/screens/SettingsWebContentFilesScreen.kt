package uk.nktnet.webviewkiosk.ui.screens

import android.net.Uri
import android.util.Log
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import java.util.concurrent.CancellationException
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.ui.components.setting.SettingDivider
import uk.nktnet.webviewkiosk.ui.components.setting.SettingLabel
import uk.nktnet.webviewkiosk.ui.components.setting.files.LocalFileEditorDialog
import uk.nktnet.webviewkiosk.ui.components.setting.files.LocalFileList
import uk.nktnet.webviewkiosk.utils.getWebContentFilesDir
import uk.nktnet.webviewkiosk.utils.listLocalFiles
import uk.nktnet.webviewkiosk.utils.supportedMimeTypesArray
import uk.nktnet.webviewkiosk.utils.uploadFile

@Composable
fun SettingsWebContentFilesScreen(navController: NavController) {
    val context = LocalContext.current
    val filesDir = getWebContentFilesDir(context)
    val systemSettings = remember(context) { SystemSettings(context) }

    var filesList by remember {
        // A contents-only edit changes file metadata even when the paths are equal.
        mutableStateOf(listLocalFiles(filesDir), neverEqualPolicy())
    }
    var showCreateDialog by remember { mutableStateOf(false) }
    var uploading by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var showLegacyLocalFileLinks by remember {
        mutableStateOf(systemSettings.showLegacyLocalFileLinks)
    }
    LaunchedEffect(systemSettings) {
        systemSettings.rollbacks.collect {
            showLegacyLocalFileLinks = systemSettings.showLegacyLocalFileLinks
        }
    }

    val coroutineScope = rememberCoroutineScope()

    fun refreshFiles() {
        filesList = listLocalFiles(filesDir)
    }

    val startUpload: (Uri) -> Unit = remember {
        { uri ->
            coroutineScope.launch {
                uploading = true
                progress = 0f
                try {
                    uploadFile(context, uri, filesDir) { p ->
                        progress = p
                    }
                    refreshFiles()
                    ToastManager.show(
                        context,
                        context.getString(R.string.ui_file_uploaded),
                    )
                } catch (e: Exception) {
                    if (e is CancellationException) {
                        // Ignore cancellation caused by leaving the UI
                        Log.d(Constants.APP_SCHEME, "File upload cancelled", e)
                    } else {
                        Log.e(Constants.APP_SCHEME, "File upload failed", e)
                        ToastManager.show(
                            context,
                            context.getString(
                                R.string.ui_upload_failed_value,
                                e.message,
                            ),
                        )
                    }
                } finally {
                    uploading = false
                    progress = 0f
                }
            }
        }
    }

    val fileUploadLauncher: ManagedActivityResultLauncher<Array<String>, Uri?> =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
            onResult = { uri: Uri? ->
                if (uri != null) {
                    startUpload(uri)
                }
            },
        )

    Column(
        modifier =
            Modifier.fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 4.dp)
                .padding(horizontal = 16.dp),
    ) {
        SettingLabel(
            navController = navController,
            label = stringResource(R.string.settings_files_title),
        )
        SettingDivider()

        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        try {
                            fileUploadLauncher.launch(supportedMimeTypesArray)
                            AuthenticationManager.bypassAuthForWindow(60_000)
                        } catch (e: Exception) {
                            Log.e(
                                Constants.APP_SCHEME,
                                "File picker failed to launch",
                                e,
                            )
                            ToastManager.show(
                                context,
                                context.getString(
                                    R.string.ui_error_value,
                                    e.message,
                                ),
                            )
                        }
                    },
                    modifier = Modifier.weight(1f),
                    enabled = !uploading,
                ) {
                    Text(stringResource(R.string.ui_upload))
                    Spacer(modifier = Modifier.width(8.dp))
                    Icon(
                        painter = painterResource(R.drawable.outline_upload_file_24),
                        contentDescription = null,
                    )
                }
                OutlinedButton(
                    onClick = { showCreateDialog = true },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.ui_new_file))
                    Spacer(modifier = Modifier.width(8.dp))
                    Icon(
                        painter = painterResource(R.drawable.baseline_add_24),
                        contentDescription = null,
                    )
                }
            }

            if (uploading) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                    color = ProgressIndicatorDefaults.linearColor,
                    trackColor = ProgressIndicatorDefaults.linearTrackColor,
                    strokeCap = ProgressIndicatorDefaults.LinearStrokeCap,
                )
            }
        }

        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(top = 4.dp, start = 4.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.ui_total_value, filesList.size),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.ui_legacy_file),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.width(5.dp))
                Box(
                    modifier = Modifier.width(40.dp).height(28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Switch(
                        checked = showLegacyLocalFileLinks,
                        onCheckedChange = {
                            showLegacyLocalFileLinks = it
                            systemSettings.showLegacyLocalFileLinks = it
                        },
                        modifier = Modifier.scale(0.72f),
                    )
                }
            }
        }

        if (filesList.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().padding(top = 32.dp),
                contentAlignment = Alignment.TopCenter,
            ) {
                Text(
                    text = stringResource(R.string.ui_no_local_files_available),
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LocalFileList(
                navController = navController,
                filesList = filesList,
                filesDir = filesDir,
                showLegacyLocalFileLinks = showLegacyLocalFileLinks,
                modifier = Modifier.padding(top = 8.dp),
                refreshFiles = ::refreshFiles,
            )
        }
    }

    if (showCreateDialog) {
        LocalFileEditorDialog(
            filesDir = filesDir,
            onDismiss = { showCreateDialog = false },
            onSaved = {
                refreshFiles()
                showCreateDialog = false
            },
        )
    }
}
