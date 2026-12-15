package uk.nktnet.webviewkiosk.utils.webview

import android.content.Context
import android.os.Build
import android.webkit.WebView
import android.webkit.WebViewDatabase
import java.util.concurrent.Executor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowWebViewDatabase
import uk.nktnet.webviewkiosk.config.HistoryEntry
import uk.nktnet.webviewkiosk.config.HistoryTestApplication
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.historyIndex
import uk.nktnet.webviewkiosk.config.historyStack
import uk.nktnet.webviewkiosk.config.option.ResetActionOption

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class WebViewSessionResetTest {
    private lateinit var context: Context
    private lateinit var systemSettings: SystemSettings
    private lateinit var webView: WebView

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context
            .getSharedPreferences("system_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        systemSettings = SystemSettings(context)
        systemSettings.historyStack =
            listOf(HistoryEntry(url = "https://example.com/private"))
        systemSettings.historyIndex = 0
        webView = WebView(context)
    }

    @Test
    fun emptySelectionPreservesHistory() = runBlocking {
        clearSelectedResetData(webView, systemSettings, emptyList())
        assertEquals("https://example.com/private", systemSettings.currentUrl)
    }

    @Test
    fun defaultSelectionClearsHistory() = runBlocking {
        clearSelectedResetData(
            webView,
            systemSettings,
            ResetActionOption.defaults(),
        )
        assertTrue(systemSettings.historyStack.isEmpty())
        assertEquals(-1, systemSettings.historyIndex)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M, Build.VERSION_CODES.N])
    fun formCleanupClearsTheLegacyDatabaseFromEitherEntryPoint() = runBlocking {
        WebViewDatabase.getInstance(context)
        val database = ShadowWebViewDatabase()
        database.resetClearFormData()

        assertTrue(clearWebViewFormData(webView))
        assertTrue(shadowOf(webView).wasClearFormDataCalled())
        assertTrue(database.wasClearFormDataCalled())

        database.resetClearFormData()
        clearSelectedResetData(
            webView,
            systemSettings,
            listOf(ResetActionOption.FORM_DATA),
        )
        assertTrue(database.wasClearFormDataCalled())
    }

    @Test
    fun formCleanupReportsAutofillOnNewerAndroid() {
        WebViewDatabase.getInstance(context)
        val database = ShadowWebViewDatabase()
        database.resetClearFormData()

        assertFalse(clearWebViewFormData(webView))
        assertTrue(shadowOf(webView).wasClearFormDataCalled())
        assertFalse(database.wasClearFormDataCalled())
    }

    @Test
    fun cleanupRunsInConfiguredOrder() = runBlocking {
        val calls = mutableListOf<ResetActionOption>()
        val recordingWebView =
            object : WebView(context) {
                override fun clearCache(includeDiskFiles: Boolean) {
                    calls += ResetActionOption.CACHE
                    super.clearCache(includeDiskFiles)
                }

                override fun clearHistory() {
                    calls += ResetActionOption.HISTORY
                    super.clearHistory()
                }
            }

        val selected = listOf(ResetActionOption.CACHE, ResetActionOption.HISTORY)
        clearSelectedResetData(recordingWebView, systemSettings, selected)

        assertEquals(selected, calls)
    }

    @Test
    fun nativeCleanupRunsBeforeWaitingForHistoryToReachDisk() = runBlocking {
        val app = context as HistoryTestApplication
        val previousWorker = app.historyWorker
        val writes = ArrayDeque<Runnable>()
        val calls = mutableListOf<ResetActionOption>()
        val recordingWebView =
            object : WebView(context) {
                override fun clearHistory() {
                    calls += ResetActionOption.HISTORY
                    super.clearHistory()
                }

                override fun clearCache(includeDiskFiles: Boolean) {
                    calls += ResetActionOption.CACHE
                    super.clearCache(includeDiskFiles)
                }
            }
        val actions = listOf(ResetActionOption.HISTORY, ResetActionOption.CACHE)
        app.historyWorker = Executor(writes::addLast)
        val reset =
            launch(start = CoroutineStart.UNDISPATCHED) {
                clearSelectedResetData(recordingWebView, systemSettings, actions)
            }
        try {
            assertFalse(reset.isCompleted)
            assertEquals(actions, calls)
            assertEquals(1, writes.size)
            writes.removeFirst().run()
            reset.join()
        } finally {
            reset.cancel()
            writes.forEach(Runnable::run)
            app.historyWorker = previousWorker
        }
    }

    @Test
    fun recreatingWebViewAloneDoesNotClearHistory() = runBlocking {
        clearSelectedResetData(
            webView,
            systemSettings,
            listOf(ResetActionOption.RECREATE_WEBVIEW),
        )
        assertEquals("https://example.com/private", systemSettings.currentUrl)
    }
}
