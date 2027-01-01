package uk.nktnet.webviewkiosk.ui.screens

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.ui.components.setting.SettingDivider
import uk.nktnet.webviewkiosk.ui.components.setting.SettingListItem
import uk.nktnet.webviewkiosk.ui.components.setting.SettingsHeaderMenu

private class CompletedSearch(
    val query: String,
    results: List<SettingsSearchResult>,
) {
    val groups = groupSettingsSearchResults(results)
}

@Composable
fun SettingsListScreen(navController: NavController) {
    val context = LocalContext.current
    val configuration = Configuration(LocalConfiguration.current)
    val searchSession =
        remember(context, configuration) {
            SettingsSearchSession {
                val resourceContext =
                    context.createConfigurationContext(configuration)
                SettingsSearchIndex(resourceContext)
            }
        }
    SettingsListScreen(navController, searchSession)
}

@Composable
internal fun SettingsListScreen(
    navController: NavController,
    searchSession: SettingsSearchSession,
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    var query by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    val searchQuery = query
    val searching = searchQuery.isNotBlank()
    // Keep the last list in place across edits. Clearing the field or changing
    // the resource configuration discards it immediately.
    var completed by
        remember(searchSession, searching) {
            mutableStateOf<CompletedSearch?>(null)
        }
    LaunchedEffect(searchSession, searchQuery) {
        if (searching) {
            val matches = searchSession.search(searchQuery)
            if (query != searchQuery) {
                return@LaunchedEffect
            }
            completed = CompletedSearch(searchQuery, matches)
        }
        listState.requestScrollToItem(0)
    }
    val groups = completed?.groups
    val rowsEnabled = !searching || completed?.query == searchQuery
    val homePages = remember { settingsPages.filter { it.showOnHome } }

    Column(
        modifier =
            Modifier.fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 4.dp)
                .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.Top,
    ) {
        SettingsHeaderMenu(navController)
        SettingDivider()

        SettingsSearchField(
            searchQuery,
            onQueryChange = { query = it },
            modifier = Modifier.padding(top = 2.dp),
        )
        Box(
            modifier = Modifier.fillMaxWidth().height(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (searching && groups == null) {
                DelayedSearchProgress()
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            state = listState,
            contentPadding = PaddingValues(bottom = 16.dp),
            verticalArrangement =
                Arrangement.spacedBy(
                    if (groups == null) {
                        8.dp
                    } else {
                        0.dp
                    },
                ),
        ) {
            if (groups == null) {
                items(homePages, key = { it.route }) { page ->
                    SettingListItem(
                        title = stringResource(page.titleRes),
                        description =
                            page.descriptionRes
                                ?.let { stringResource(it) }
                                .orEmpty(),
                        enabled = rowsEnabled,
                        onClick = { navController.navigate(page.route) },
                    )
                }
            } else if (groups.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.settings_search_no_results),
                        modifier = Modifier.padding(vertical = 16.dp),
                    )
                }
            } else {
                groups.forEachIndexed { index, [section, matches] ->
                    val sectionTopPadding =
                        if (index == 0) {
                            12.dp
                        } else {
                            26.dp
                        }
                    item(key = "header:${section.route}") {
                        Column(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(top = sectionTopPadding),
                        ) {
                            if (index > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(bottom = 18.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                )
                            }
                            Text(
                                text = section.breadcrumb(context),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier =
                                    Modifier.padding(start = 16.dp, bottom = 8.dp)
                                        .semantics { heading() },
                            )
                        }
                    }
                    items(
                        matches,
                        key = { "${it.route}:${it.targetId ?: "page"}" },
                    ) { result ->
                        SettingsSearchResultRow(result, enabled = rowsEnabled) {
                            keyboard?.hide()
                            navController.navigateToSearchResult(result)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DelayedSearchProgress() {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(250.milliseconds)
        visible = true
    }
    if (visible) {
        LinearProgressIndicator(
            modifier =
                Modifier.fillMaxWidth()
                    .height(2.dp)
                    .testTag("settings_search_loading"),
        )
    }
}

/**
 * Tonal, pill-shaped search field matching the Android Settings search affordance.
 */
@Composable
private fun SettingsSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    BasicTextField(
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        textStyle =
            MaterialTheme.typography.bodyLarge.copy(
                color = MaterialTheme.colorScheme.onSurface,
            ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        modifier =
            modifier.fillMaxWidth().height(48.dp).testTag("settings_search_field"),
        decorationBox = { innerTextField ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier =
                    Modifier.fillMaxSize()
                        .background(
                            MaterialTheme.colorScheme.surfaceContainerHigh,
                            RoundedCornerShape(28.dp),
                        )
                        .padding(start = 18.dp, end = 8.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.baseline_search_24),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Box(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                    if (query.isEmpty()) {
                        Text(
                            text = stringResource(R.string.settings_search_label),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    innerTextField()
                }
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(
                            painter = painterResource(R.drawable.baseline_clear_24),
                            contentDescription =
                                stringResource(R.string.settings_search_clear),
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun SettingsSearchResultRow(
    result: SettingsSearchResult,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val [iconRes, descriptionRes] =
        when (result.kind) {
            SettingsSearchResultKind.SETTING ->
                R.drawable.baseline_settings_24 to
                    R.string.settings_search_result_setting
            SettingsSearchResultKind.PAGE ->
                R.drawable.baseline_list_alt_24 to
                    R.string.settings_search_result_page
            SettingsSearchResultKind.INFORMATION ->
                R.drawable.baseline_info_24 to
                    R.string.settings_search_result_information
            SettingsSearchResultKind.ACTION ->
                R.drawable.baseline_build_24 to
                    R.string.settings_search_result_action
        }
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = stringResource(descriptionRes),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(result.titleRes),
                style = MaterialTheme.typography.bodyLarge,
            )
            val subtitle = result.settingKey
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
