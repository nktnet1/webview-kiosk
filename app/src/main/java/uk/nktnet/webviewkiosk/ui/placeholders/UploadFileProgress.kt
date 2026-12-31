package uk.nktnet.webviewkiosk.ui.placeholders

import android.net.Uri
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.utils.getWebContentFilesDir
import uk.nktnet.webviewkiosk.utils.saveContentIntentToFile

@Composable
fun UploadFileProgress(
    context: AppCompatActivity,
    uri: Uri,
    onProgress: (Float) -> Unit,
    onComplete: (File) -> Unit,
    onFailed: () -> Unit,
) {
    var progress by remember(uri) { mutableFloatStateOf(0f) }

    LaunchedEffect(uri) {
        try {
            val targetDir =
                withContext(Dispatchers.IO) { getWebContentFilesDir(context) }
            val file =
                saveContentIntentToFile(context, uri, targetDir) { p ->
                    progress = p
                    onProgress(p)
                }
            onComplete(file)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onFailed()
            ToastManager.show(
                context,
                context.getString(R.string.ui_upload_failed_value, e.message),
            )
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.ui_uploading_file),
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(16.dp))
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth(0.7f),
            color = ProgressIndicatorDefaults.linearColor,
            trackColor = ProgressIndicatorDefaults.linearTrackColor,
            strokeCap = ProgressIndicatorDefaults.LinearStrokeCap,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.ui_value_3, (progress * 100).toInt()),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
