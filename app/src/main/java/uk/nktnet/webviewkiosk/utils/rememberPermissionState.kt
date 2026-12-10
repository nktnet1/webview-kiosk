package uk.nktnet.webviewkiosk.utils

import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

data class PermissionState(
    val granted: Boolean,
    val shouldShowRationale: Boolean,
)

@Composable
fun rememberPermissionState(
    permission: String,
    customOpenAction: (context: Context) -> Unit = ::openAppDetailsSettings,
): Pair<PermissionState, () -> Unit> {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var granted by
        remember(context, permission) {
            mutableStateOf(
                ContextCompat.checkSelfPermission(context, permission) ==
                    PackageManager.PERMISSION_GRANTED,
            )
        }
    var shouldShowRationale by
        remember(activity, permission) {
            mutableStateOf(
                activity?.let {
                    ActivityCompat.shouldShowRequestPermissionRationale(
                        it,
                        permission,
                    )
                } ?: false,
            )
        }

    val launcher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { isGranted ->
            granted = isGranted
            shouldShowRationale =
                activity?.let {
                    ActivityCompat.shouldShowRequestPermissionRationale(
                        it,
                        permission,
                    )
                } ?: false
        }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                granted =
                    ContextCompat.checkSelfPermission(
                        context,
                        permission,
                    ) == PackageManager.PERMISSION_GRANTED
                shouldShowRationale =
                    activity?.let {
                        ActivityCompat.shouldShowRequestPermissionRationale(
                            it,
                            permission,
                        )
                    } ?: false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val requestPermission: () -> Unit = {
        if (!granted && !shouldShowRationale) {
            launcher.launch(permission)
        } else {
            customOpenAction(context)
        }
    }

    return PermissionState(granted, shouldShowRationale) to requestPermission
}
