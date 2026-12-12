package uk.nktnet.webviewkiosk.ui.components.webview

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.ui.components.common.SystemSafeDialog as Dialog
import uk.nktnet.webviewkiosk.utils.boundedBreakableTextPreview
import uk.nktnet.webviewkiosk.utils.handleUserKeyEvent
import uk.nktnet.webviewkiosk.utils.handleUserTouchEvent

private data class Bookmark(
    val url: String,
    val title: String,
)

@Composable
fun BookmarksDialog(
    showBookmarkDialog: Boolean,
    onDismiss: () -> Unit,
    customLoadUrl: (newUrl: String) -> Unit,
) {
    if (!showBookmarkDialog) {
        return
    }

    val context = LocalContext.current
    val userSettings = remember { UserSettings(context) }

    val bookmarks = remember {
        userSettings.websiteBookmarks
            .lines()
            .filter { it.isNotBlank() }
            .map { line ->
                val parts = line.split("|", limit = 2)

                Bookmark(
                    url = parts[0].trim(),
                    title = parts.getOrNull(1)?.trim().orEmpty(),
                )
            }
    }

    val listState = rememberLazyListState()

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier =
                Modifier.handleUserTouchEvent()
                    .handleUserKeyEvent(context, showBookmarkDialog)
                    .fillMaxSize()
                    .padding(vertical = 16.dp),
            color = MaterialTheme.colorScheme.background,
            shape = MaterialTheme.shapes.medium,
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                Text(
                    text = stringResource(R.string.ui_bookmarks),
                    style = MaterialTheme.typography.headlineMedium,
                )

                Spacer(Modifier.height(16.dp))

                if (bookmarks.isEmpty()) {
                    Box(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.ui_no_bookmarks_saved),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        state = listState,
                    ) {
                        itemsIndexed(bookmarks) { index, bookmark ->
                            Card(
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .padding(vertical = 4.dp)
                                        .clickable {
                                            customLoadUrl(bookmark.url)
                                            onDismiss()
                                        },
                            ) {
                                Column(
                                    modifier =
                                        Modifier.fillMaxWidth().padding(16.dp),
                                ) {
                                    Text(
                                        text =
                                            buildAnnotatedString {
                                                withStyle(
                                                    style =
                                                        SpanStyle(
                                                            fontWeight =
                                                                FontWeight.Bold,
                                                        ),
                                                ) {
                                                    append("[$index] ")
                                                }

                                                val displayText =
                                                    bookmark.title.ifEmpty {
                                                        bookmark.url
                                                    }

                                                append(
                                                    boundedBreakableTextPreview(
                                                        displayText,
                                                    ),
                                                )
                                            },
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.ui_close))
                    }
                }
            }
        }
    }
}
