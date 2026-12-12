package uk.nktnet.webviewkiosk.ui.components.setting.fields

import android.content.ClipData
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DividerDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.ui.components.setting.bringSearchSettingIntoView
import uk.nktnet.webviewkiosk.ui.theme.warning

@Composable
fun <T> GenericSettingFieldItem(
    settingKey: String?,
    label: String,
    value: T,
    onClick: () -> Unit,
    onLongClick: ((value: T) -> Unit)? = null,
    restricted: Boolean,
    disabledReason: String? = null,
    description: @Composable (T) -> Unit,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .bringSearchSettingIntoView(settingKey)
                .combinedClickable(
                    onClick = { onClick() },
                    onLongClick = {
                        if (onLongClick != null) {
                            onLongClick.invoke(value)
                        } else {
                            scope.launch {
                                val clipData =
                                    ClipData.newPlainText(label, value.toString())
                                clipboard.setClipEntry(clipData.toClipEntry())
                            }
                        }
                    },
                )
                .padding(top = 8.dp, start = 2.dp, end = 2.dp),
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth(0.9f)) {
                Column {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (restricted) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.ui_restricted),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                    if (disabledReason != null) {
                        Text(
                            text = disabledReason,
                            color = MaterialTheme.colorScheme.warning,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                description(value)
            }
            Icon(
                painter =
                    if (restricted || disabledReason != null) {
                        painterResource(R.drawable.baseline_remove_red_eye_24)
                    } else {
                        painterResource(R.drawable.baseline_edit_24)
                    },
                contentDescription =
                    stringResource(
                        if (restricted || disabledReason != null) {
                            R.string.ui_view_setting
                        } else {
                            R.string.ui_edit
                        },
                    ),
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
        HorizontalDivider(
            modifier = Modifier.padding(top = 8.dp),
            thickness = DividerDefaults.Thickness,
            color = DividerDefaults.color,
        )
    }
}
