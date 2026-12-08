package uk.nktnet.webviewkiosk.ui.components.webview

import android.content.Context
import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.HistoryEntry
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.data.history.HistoryPreview
import uk.nktnet.webviewkiosk.ui.components.common.SystemSafeDialog as Dialog
import uk.nktnet.webviewkiosk.utils.boundedBreakableTextPreview
import uk.nktnet.webviewkiosk.utils.handleUserKeyEvent
import uk.nktnet.webviewkiosk.utils.handleUserTouchEvent
import uk.nktnet.webviewkiosk.utils.webview.WebViewNavigation

private fun formatDatetime(context: Context, timestamp: Long): String {
    val now = System.currentTimeMillis()
    val diff = now - timestamp
    val timeAgo =
        when {
            diff < TimeUnit.MINUTES.toMillis(1) ->
                context.getString(R.string.ui_just_now)
            diff < TimeUnit.HOURS.toMillis(1) ->
                context.getString(
                    R.string.ui_value_min_ago,
                    TimeUnit.MILLISECONDS.toMinutes(diff).toString(),
                )
            diff < TimeUnit.DAYS.toMillis(1) ->
                context.getString(
                    R.string.ui_value_h_ago,
                    TimeUnit.MILLISECONDS.toHours(diff).toString(),
                )
            else ->
                context.getString(
                    R.string.ui_value_d_ago,
                    TimeUnit.MILLISECONDS.toDays(diff).toString(),
                )
        }

    val dateTime =
        DateFormat.getMediumDateFormat(context).format(Date(timestamp)) +
            " " +
            DateFormat.getTimeFormat(context).format(Date(timestamp))

    return context.getString(R.string.ui_value_value_4, timeAgo, dateTime)
}

@Composable
fun HistoryDialog(
    showHistoryDialog: Boolean,
    onDismiss: () -> Unit,
    onItemClick: (item: HistoryEntry, index: Int) -> Unit,
    disableCurrent: Boolean = true,
    highlightCurrent: Boolean = true,
) {
    if (!showHistoryDialog) {
        return
    }

    val context = LocalContext.current
    val systemSettings = remember { SystemSettings(context) }
    val repository = systemSettings.history
    val historyState by repository.state.collectAsState()
    var isUpdating by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val listState =
        rememberLazyListState(
            initialFirstVisibleItemIndex = historyState.index.coerceAtLeast(0)
        )
    val pageSize = 50
    val pageStart by remember {
        derivedStateOf {
            ((listState.firstVisibleItemIndex / pageSize) - 1).coerceAtLeast(0) *
                pageSize
        }
    }
    data class Page(
        val start: Int,
        val revision: Long,
        val rows: List<HistoryPreview>,
    )
    var page by remember { mutableStateOf(Page(0, -1, emptyList())) }

    // Keep one three-page window around the viewport, not the full navigation stack.
    LaunchedEffect(historyState.ready, historyState.revision, pageStart) {
        val revision = historyState.revision
        val request = repository.page(pageStart, pageSize * 3, revision)
        try {
            page = Page(pageStart, revision, request.await())
        } finally {
            request.cancel()
        }
    }

    fun updateHistory(action: suspend () -> Unit) {
        if (isUpdating) {
            return
        }
        isUpdating = true
        scope.launch {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The repository has already reported the storage failure.
            } finally {
                isUpdating = false
            }
        }
    }

    fun displayUrl(url: String): String {
        val prefix = "file://"
        val dir = Constants.WEB_CONTENT_FILES_DIR
        return if (
            url.startsWith(prefix) && url.contains(Constants.WEB_CONTENT_FILES_DIR)
        ) {
            val start = url.indexOf(prefix) + prefix.length
            val end = url.indexOf(dir) + dir.length
            url.take(start) + "..." + url.substring(end)
        } else {
            url
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier =
                Modifier.handleUserTouchEvent()
                    .handleUserKeyEvent(context, showHistoryDialog)
                    .fillMaxSize()
                    .padding(vertical = 16.dp),
            color = MaterialTheme.colorScheme.background,
            shape = MaterialTheme.shapes.medium,
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                Text(
                    stringResource(R.string.ui_history),
                    style = MaterialTheme.typography.headlineMedium,
                )
                Spacer(Modifier.height(16.dp))
                if (!historyState.available) {
                    Text(stringResource(R.string.ui_history_storage_unavailable))
                }

                LazyColumn(
                    modifier = Modifier.weight(1f),
                    state = listState,
                ) {
                    items(historyState.count) { index ->
                        val snapshot = historyState
                        val preview =
                            page.rows.getOrNull(index - page.start)?.takeIf {
                                page.revision == snapshot.revision
                            }
                        val fallback =
                            snapshot.current?.takeIf {
                                !snapshot.available && index == snapshot.index
                            }
                        val urlPrefix = preview?.urlPrefix ?: fallback?.url
                        if (urlPrefix == null) {
                            // Preserve the scroll range while this window loads.
                            Spacer(Modifier.fillMaxWidth().height(72.dp))
                            return@items
                        }
                        val visitedAt =
                            preview?.visitedAt ?: checkNotNull(fallback).visitedAt
                        val isCurrent = index == snapshot.index
                        Card(
                            modifier =
                                Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        ) {
                            Row(
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .clickable(
                                            enabled =
                                                !isUpdating &&
                                                    (!disableCurrent || !isCurrent),
                                            onClick = {
                                                val revision = snapshot.revision
                                                updateHistory {
                                                    val item =
                                                        if (preview != null) {
                                                            repository
                                                                .entry(
                                                                    preview,
                                                                    revision,
                                                                )
                                                                .await()
                                                        } else {
                                                            fallback?.entry()
                                                        }
                                                    if (
                                                        item != null &&
                                                            repository.state.value
                                                                .revision == revision
                                                    ) {
                                                        onItemClick(item, index)
                                                        onDismiss()
                                                    }
                                                }
                                            },
                                        )
                                        .padding(
                                            start = 12.dp,
                                            top = 12.dp,
                                            bottom = 12.dp,
                                        ),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text =
                                            buildAnnotatedString {
                                                withStyle(
                                                    style =
                                                        SpanStyle(
                                                            fontWeight =
                                                                FontWeight.Bold
                                                        )
                                                ) {
                                                    append("[$index] ")
                                                }
                                                append(
                                                    boundedBreakableTextPreview(
                                                        displayUrl(urlPrefix)
                                                    )
                                                )
                                            },
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                        style =
                                            if (isCurrent && highlightCurrent) {
                                                MaterialTheme.typography.bodyMedium
                                                    .copy(
                                                        color =
                                                            MaterialTheme.colorScheme
                                                                .primary
                                                    )
                                            } else {
                                                MaterialTheme.typography.bodyMedium
                                            },
                                    )
                                    Text(
                                        text = formatDatetime(context, visitedAt),
                                        fontStyle = FontStyle.Italic,
                                        modifier = Modifier.padding(top = 2.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color =
                                            MaterialTheme.colorScheme
                                                .onSurfaceVariant,
                                    )
                                }
                                IconButton(
                                    enabled =
                                        !isUpdating && !isCurrent && preview != null,
                                    onClick = {
                                        if (preview != null) {
                                            updateHistory {
                                                WebViewNavigation
                                                    .removeHistoryAtIndex(
                                                        systemSettings,
                                                        index,
                                                        expectedId = preview.id,
                                                    )
                                                    .await()
                                            }
                                        }
                                    },
                                ) {
                                    Icon(
                                        painter =
                                            painterResource(
                                                R.drawable.baseline_clear_24
                                            ),
                                        contentDescription =
                                            stringResource(R.string.ui_delete),
                                        tint =
                                            if (
                                                !isUpdating &&
                                                    !isCurrent &&
                                                    preview != null
                                            ) {
                                                MaterialTheme.colorScheme.error
                                            } else {
                                                LocalContentColor.current
                                            },
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(
                        enabled =
                            !isUpdating &&
                                historyState.available &&
                                historyState.count >
                                    (if (historyState.index >= 0) {
                                        1
                                    } else {
                                        0
                                    }),
                        onClick = {
                            updateHistory {
                                WebViewNavigation.clearHistory(systemSettings)
                                    .await()
                            }
                        },
                    ) {
                        Text(stringResource(R.string.ui_clear_all))
                    }
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.ui_close))
                    }
                }
            }
        }
    }
}
