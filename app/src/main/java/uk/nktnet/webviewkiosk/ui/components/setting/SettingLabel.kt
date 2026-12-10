package uk.nktnet.webviewkiosk.ui.components.setting

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.utils.navigateToWebViewScreen

const val ICON_OFFSET = 8

@Composable
fun SettingLabel(
    navController: NavController,
    label: String,
    showBackIcon: Boolean = true,
    onBackClick: (() -> Unit)? = null,
    onExitClick: (() -> Unit)? = null,
    endIcon: @Composable (() -> Unit)? = {
        IconButton(
            onClick = {
                if (onExitClick != null) {
                    onExitClick()
                } else {
                    navigateToWebViewScreen(navController)
                }
            },
        ) {
            Icon(
                painter = painterResource(R.drawable.baseline_exit_to_app_24),
                contentDescription = stringResource(R.string.ui_go_to_webview),
            )
        }
    },
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showBackIcon) {
                IconButton(
                    onClick = {
                        if (onBackClick != null) {
                            onBackClick()
                        } else {
                            if (!navController.popBackStack()) {
                                navigateToWebViewScreen(navController)
                            }
                        }
                    },
                    modifier = Modifier.padding(end = 1.dp).offset(-ICON_OFFSET.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.baseline_arrow_back_24),
                        contentDescription = stringResource(R.string.ui_back),
                    )
                }
            }

            Text(
                text = label,
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (endIcon != null) {
            Box(modifier = Modifier.offset(ICON_OFFSET.dp)) {
                endIcon()
            }
        }
    }
}
