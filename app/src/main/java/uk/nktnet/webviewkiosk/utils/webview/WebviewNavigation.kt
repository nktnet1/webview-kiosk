package uk.nktnet.webviewkiosk.utils.webview

import android.webkit.URLUtil.isValidUrl
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.data.history.HistorySnapshot

object WebViewNavigation {
    private fun backIndex(snapshot: HistorySnapshot): Int =
        if (snapshot.canGoBack) {
            snapshot.index - 1
        } else {
            -1
        }

    private fun forwardIndex(snapshot: HistorySnapshot): Int =
        if (snapshot.canGoForward) {
            snapshot.index + 1
        } else {
            -1
        }

    fun goBack(
        customLoadUrl: (newUrl: String) -> Unit,
        systemSettings: SystemSettings,
        isActive: () -> Boolean = { true },
    ) =
        systemSettings.history.enqueueNavigate(
            ::backIndex,
            isActive = isActive,
            load = customLoadUrl,
        )

    fun goBackAsync(
        customLoadUrl: (newUrl: String) -> Unit,
        systemSettings: SystemSettings,
        isActive: () -> Boolean = { true },
        awaitApproval: (suspend () -> Boolean)? = null,
    ) =
        systemSettings.history.navigate(
            ::backIndex,
            isActive = isActive,
            awaitApproval = awaitApproval,
            load = customLoadUrl,
        )

    fun goForward(
        customLoadUrl: (newUrl: String) -> Unit,
        systemSettings: SystemSettings,
        isActive: () -> Boolean = { true },
    ) =
        systemSettings.history.enqueueNavigate(
            ::forwardIndex,
            isActive = isActive,
            load = customLoadUrl,
        )

    fun goForwardAsync(
        customLoadUrl: (newUrl: String) -> Unit,
        systemSettings: SystemSettings,
        isActive: () -> Boolean = { true },
        awaitApproval: (suspend () -> Boolean)? = null,
    ) =
        systemSettings.history.navigate(
            ::forwardIndex,
            isActive = isActive,
            awaitApproval = awaitApproval,
            load = customLoadUrl,
        )

    fun goHome(
        customLoadUrl: (newUrl: String) -> Unit,
        systemSettings: SystemSettings,
        userSettings: UserSettings,
    ) {
        systemSettings.history.onLoadStarted()
        if (userSettings.clearHistoryOnHome) {
            systemSettings.history.enqueueClearAll()
        }

        if (systemSettings.currentUrl != userSettings.homeUrl) {
            customLoadUrl(userSettings.homeUrl)
        }
    }

    fun refresh(
        customLoadUrl: (newUrl: String) -> Unit,
        systemSettings: SystemSettings,
        userSettings: UserSettings,
    ) {
        if (userSettings.allowRefresh) {
            systemSettings.history.onLoadStarted()
            customLoadUrl(systemSettings.currentUrl)
        }
    }

    fun navigateToIndex(
        customLoadUrl: (newUrl: String) -> Unit,
        systemSettings: SystemSettings,
        index: Int,
        expectedId: String? = null,
        isActive: () -> Boolean = { true },
    ) =
        systemSettings.history.enqueueNavigate(
            index = { index },
            expectedId = expectedId,
            isActive = isActive,
            load = customLoadUrl,
        )

    fun appendWebviewHistory(
        systemSettings: SystemSettings,
        url: String,
        originalUrl: String?,
        shouldReplaceRedirect: Boolean,
        traversalEntryId: String? = null,
    ) {
        val newUrl = normalizedNavigationUrl(url)
        val history = systemSettings.history
        synchronized(history) {
            val currentEntry = history.state.value.current
            val currentUrl = currentEntry?.url?.let(::normalizedNavigationUrl)
            val replace =
                shouldReplaceRedirect &&
                    ((traversalEntryId != null &&
                        traversalEntryId == currentEntry?.id) ||
                        (!originalUrl.isNullOrEmpty() &&
                            isValidUrl(originalUrl) &&
                            !sameNavigationUrl(originalUrl, newUrl) &&
                            !sameNavigationUrl(
                                systemSettings.urlBeforeNavigation,
                                currentUrl,
                            )))
            history.appendOrReplace(newUrl, replace, currentUrl == newUrl)
        }
    }

    fun clearHistory(systemSettings: SystemSettings) =
        systemSettings.history.clearKeepingCurrent()

    fun removeHistoryAtIndex(
        systemSettings: SystemSettings,
        index: Int,
        expectedId: String? = null,
    ) = systemSettings.history.removeAt(index, expectedId)
}
