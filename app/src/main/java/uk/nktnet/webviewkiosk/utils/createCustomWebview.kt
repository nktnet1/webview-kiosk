package uk.nktnet.webviewkiosk.utils

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ClientCertRequest
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.webkit.WebResourceErrorCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.blocking.ContentBlockingService
import uk.nktnet.webviewkiosk.blocking.ServiceWorkerBlocker
import uk.nktnet.webviewkiosk.blocking.WebViewBlocker
import uk.nktnet.webviewkiosk.blocking.WebViewCosmetics
import uk.nktnet.webviewkiosk.blocking.WebViewRequests
import uk.nktnet.webviewkiosk.blocking.WebViewScriptlets
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.data.WebViewCreation
import uk.nktnet.webviewkiosk.config.option.OverrideUrlLoadingBlockActionOption
import uk.nktnet.webviewkiosk.config.option.SslErrorModeOption
import uk.nktnet.webviewkiosk.config.option.ThemeOption
import uk.nktnet.webviewkiosk.managers.PdfJsManager
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.utils.webview.ActionModeSafeWebView
import uk.nktnet.webviewkiosk.utils.webview.BackgroundMediaFullscreenContainer
import uk.nktnet.webviewkiosk.utils.webview.BackgroundMediaPlaybackController
import uk.nktnet.webviewkiosk.utils.webview.BackgroundMediaWindowVisibility
import uk.nktnet.webviewkiosk.utils.webview.HttpAuthRequest
import uk.nktnet.webviewkiosk.utils.webview.LegacyWebViewClient
import uk.nktnet.webviewkiosk.utils.webview.NativeGpsBridge
import uk.nktnet.webviewkiosk.utils.webview.NfcBridgeManager
import uk.nktnet.webviewkiosk.utils.webview.SchemeType
import uk.nktnet.webviewkiosk.utils.webview.WebViewDialogController
import uk.nktnet.webviewkiosk.utils.webview.WebViewLifetime
import uk.nktnet.webviewkiosk.utils.webview.WebViewNavigation
import uk.nktnet.webviewkiosk.utils.webview.WebViewNavigationSession
import uk.nktnet.webviewkiosk.utils.webview.blockedPageHtml
import uk.nktnet.webviewkiosk.utils.webview.blockedPageResponse
import uk.nktnet.webviewkiosk.utils.webview.getBlockInfo
import uk.nktnet.webviewkiosk.utils.webview.handleMutualTlsRequest
import uk.nktnet.webviewkiosk.utils.webview.handlers.PDF_SIGN_IN_EVENT
import uk.nktnet.webviewkiosk.utils.webview.handlers.cancelPdfSourceRequests
import uk.nktnet.webviewkiosk.utils.webview.handlers.handleDownloadPrompt
import uk.nktnet.webviewkiosk.utils.webview.handlers.handleGeolocationRequest
import uk.nktnet.webviewkiosk.utils.webview.handlers.handlePdfSourceRequest
import uk.nktnet.webviewkiosk.utils.webview.handlers.handlePermissionRequest
import uk.nktnet.webviewkiosk.utils.webview.handlers.handleSslErrorPromptRequest
import uk.nktnet.webviewkiosk.utils.webview.handlers.isPdfSourceNavigation
import uk.nktnet.webviewkiosk.utils.webview.html.BlockCause
import uk.nktnet.webviewkiosk.utils.webview.html.generateLocalFileSelectionHtml
import uk.nktnet.webviewkiosk.utils.webview.interfaces.BatteryInterface
import uk.nktnet.webviewkiosk.utils.webview.interfaces.BlobInterface
import uk.nktnet.webviewkiosk.utils.webview.interfaces.BrightnessInterface
import uk.nktnet.webviewkiosk.utils.webview.interfaces.NfcInterface
import uk.nktnet.webviewkiosk.utils.webview.isCustomBlockPageUrl
import uk.nktnet.webviewkiosk.utils.webview.isInvalidNavigationUrl
import uk.nktnet.webviewkiosk.utils.webview.isPdfViewerUrl
import uk.nktnet.webviewkiosk.utils.webview.loadBlockedPage
import uk.nktnet.webviewkiosk.utils.webview.parseFileChooserResult
import uk.nktnet.webviewkiosk.utils.webview.parseMutualTlsRules
import uk.nktnet.webviewkiosk.utils.webview.resolveBlockPageTarget
import uk.nktnet.webviewkiosk.utils.webview.resolveBlockPageUrl
import uk.nktnet.webviewkiosk.utils.webview.sameNavigationUrl
import uk.nktnet.webviewkiosk.utils.webview.scripts.generateDarkReaderScript
import uk.nktnet.webviewkiosk.utils.webview.scripts.generateDesktopViewportScript
import uk.nktnet.webviewkiosk.utils.webview.scripts.generateDisableVibrationApiScript
import uk.nktnet.webviewkiosk.utils.webview.scripts.generateErudaConsoleScript
import uk.nktnet.webviewkiosk.utils.webview.scripts.generatePrefersColorSchemeOverrideScript
import uk.nktnet.webviewkiosk.utils.webview.withOptionalWebViewFeature
import uk.nktnet.webviewkiosk.utils.webview.wrapJsInIIFE

private const val LOCAL_NETWORK_PERMISSION_ERROR =
    "ERR_LOCAL_NETWORK_PERMISSION_MISSING"

/** WebViewAssetLoader assumes a hierarchical HTTP(S) URI with a host and path. */
internal fun interceptAssetRequest(
    uri: Uri,
    localFileAssetLoader: WebViewAssetLoader?,
    pdfAssetLoader: WebViewAssetLoader?,
    localFilesContext: Context? = null,
    localFileBlockCause: (String) -> BlockCause? = { null },
    blockedLocalFileHtml: (BlockCause) -> String? = { null },
): WebResourceResponse? {
    if (
        !uri.isHierarchical ||
            (uri.scheme != "http" && uri.scheme != "https") ||
            uri.host.isNullOrEmpty() ||
            uri.path == null
    ) {
        return null
    }
    fun blockedResponse(cause: BlockCause): WebResourceResponse {
        val html = blockedLocalFileHtml(cause)
        val mimeType =
            if (html == null) {
                "text/plain"
            } else {
                "text/html"
            }
        return WebResourceResponse(
            mimeType,
            "UTF-8",
            403,
            "Forbidden",
            mapOf("Cache-Control" to "no-store"),
            (html ?: "Local file is blocked").byteInputStream(Charsets.UTF_8),
        )
    }

    var localUri = uri
    if (localFileAssetLoader != null && localFilesContext != null) {
        val matches = uri.findLocalFileMatches(localFilesContext)
        if (
            matches.isNotEmpty() && matches.none { it.name == uri.lastPathSegment }
        ) {
            // An alias must satisfy the same policy as each stored URL it exposes.
            localFileBlockCause(uri.toString())?.let {
                return blockedResponse(it)
            }
            val checked = matches.map {
                it to localFileBlockCause(it.getLocalFileLink())
            }
            val allowed = checked.filter { it.second == null }.map { it.first }
            if (allowed.isEmpty()) {
                return blockedResponse(requireNotNull(checked.first().second))
            }
            if (matches.size > 1) {
                val html =
                    generateLocalFileSelectionHtml(
                        localFilesContext,
                        uri.pathSegments[1],
                        allowed,
                    )
                return WebResourceResponse(
                    "text/html",
                    "UTF-8",
                    200,
                    "OK",
                    mapOf("Cache-Control" to "no-store"),
                    html.byteInputStream(Charsets.UTF_8),
                )
            }
            localUri = allowed.single().getLocalFileLink().toUri()
        }
    }
    val localResponse = localFileAssetLoader?.shouldInterceptRequest(localUri)
    if (localUri != uri && localResponse != null) {
        localResponse.responseHeaders =
            localResponse.responseHeaders.orEmpty() + ("Cache-Control" to "no-store")
    }
    return localResponse ?: pdfAssetLoader?.shouldInterceptRequest(uri)
}

/** Only read a compat error description after both the OS and WebView allow it. */
internal fun matchesLocalNetworkPermissionError(
    sdkInt: Int,
    supportsDescription: () -> Boolean,
    getDescription: () -> CharSequence?,
): Boolean {
    return sdkInt >= Build.VERSION_CODES.CINNAMON_BUN &&
        supportsDescription() &&
        getDescription()?.contains(LOCAL_NETWORK_PERMISSION_ERROR) == true
}

private fun isLocalNetworkPermissionError(error: WebResourceErrorCompat?): Boolean =
    matchesLocalNetworkPermissionError(
        sdkInt = Build.VERSION.SDK_INT,
        supportsDescription = {
            WebViewFeature.isFeatureSupported(
                WebViewFeature.WEB_RESOURCE_ERROR_GET_DESCRIPTION,
            )
        },
        // Keep the capability check at the getter itself too: compat access
        // must remain safe even if the outer predicate is refactored.
        getDescription = {
            if (
                WebViewFeature.isFeatureSupported(
                    WebViewFeature.WEB_RESOURCE_ERROR_GET_DESCRIPTION,
                )
            ) {
                error?.description
            } else {
                null
            }
        },
    )

/**
 * WebView 67-72 can crash in the compat HTTP-error bridge when a response has no
 * reason phrase. Use a framework client on API 24+, where request-aware navigation
 * is available. On API 21-23 keep the compat client to preserve iframe navigation.
 * Those devices retain the original crash risk if their provider is vulnerable.
 */
internal fun needsFrameworkWebViewClient(
    sdkInt: Int,
    webViewVersion: String?,
): Boolean {
    if (sdkInt < Build.VERSION_CODES.N) {
        return false
    }
    val majorVersion = webViewVersion?.substringBefore('.')?.trim()?.toIntOrNull()
    return majorVersion in 67..72
}

private fun needsFrameworkWebViewClient(context: Context): Boolean {
    val version =
        try {
            WebViewCompat.getCurrentWebViewPackage(context)?.versionName
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
    return needsFrameworkWebViewClient(Build.VERSION.SDK_INT, version)
}

private fun isWebPdf(
    url: String,
    contentDisposition: String?,
    mimeType: String?,
): Boolean {
    val uri = runCatching { url.toUri() }.getOrNull() ?: return false
    if (uri.scheme != "http" && uri.scheme != "https") {
        return false
    }

    val normalizedMimeType = mimeType?.substringBefore(';')?.trim()

    return normalizedMimeType.equals("application/pdf", ignoreCase = true) ||
        URLUtil.guessFileName(
                url,
                contentDisposition,
                mimeType,
            )
            .endsWith(".pdf", ignoreCase = true)
}

data class WebViewConfig(
    val systemSettings: SystemSettings,
    val userSettings: UserSettings,
    val blacklistRegexes: List<String>,
    val whitelistRegexes: List<String>,
    val isActive: () -> Boolean,
    val onNavigationStarted: (url: String) -> Unit,
    val setLastErrorUrl: (errorUrl: String) -> Unit,
    val onLocalNetworkPermissionMissing: () -> Unit,
    val finishSwipeRefresh: (WebView) -> Unit,
    val onProgressChanged: (newProgress: Int) -> Unit,
    val onLoadingStateChanged: (isLoading: Boolean) -> Unit,
    val updateAddressBarAndHistory: (url: String, originalUrl: String?) -> Unit,
    val onHttpAuthRequest: (request: HttpAuthRequest?) -> Unit,
    val onLinkLongClick: (url: String) -> Unit,
    val onImageLongClick: (url: String) -> Unit,
    val onPdfUrlRequested: (webView: WebView, url: String) -> Unit,
    val onPdfSignInStarted: (url: String) -> Unit,
    val isPdfSignInActive: () -> Boolean,
    val onRenderProcessGone: () -> Unit,
    val onMainFrameLoadFinished: (webView: WebView) -> Unit = {},
    val canRecordHistory: () -> Boolean = { true },
)

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun createCustomWebview(
    context: Context,
    config: WebViewConfig,
    recreationKey: Int = 0,
): WebViewCreation {
    val systemSettings = config.systemSettings
    val userSettings = config.userSettings
    val scope = rememberCoroutineScope()
    val contentBlocker =
        remember(context.applicationContext) {
            ContentBlockingService.get(context.applicationContext)
        }
    LaunchedEffect(contentBlocker) { contentBlocker.start() }

    var pendingFileChooserCallback by remember {
        mutableStateOf<ValueCallback<Array<Uri>>?>(null)
    }
    var pendingCaptureUri by remember { mutableStateOf<Uri?>(null) }
    var pendingFileChooserOwner by remember { mutableStateOf<WebView?>(null) }
    var pendingFileChooserInFlight by rememberSaveable { mutableStateOf(false) }

    fun respondFileChooser(callback: ValueCallback<Array<Uri>>?, uris: Array<Uri>?) {
        try {
            callback?.onReceiveValue(uris)
        } catch (e: Exception) {
            Log.w(
                Constants.APP_SCHEME,
                "Unable to complete WebView file chooser request",
                e,
            )
        }
    }

    fun completeFileChooser(uris: Array<Uri>?, owner: WebView? = null) {
        if (owner != null && pendingFileChooserOwner !== owner) {
            return
        }
        val callback = pendingFileChooserCallback
        pendingFileChooserCallback = null
        pendingCaptureUri = null
        pendingFileChooserOwner = null
        // An abandoned launch stays busy until its result arrives, so it cannot
        // reach a new page.
        respondFileChooser(callback, uris)
    }

    val filePickerLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            pendingFileChooserInFlight = false
            completeFileChooser(
                if (pendingFileChooserCallback != null) {
                    parseFileChooserResult(context, result.resultCode, result.data)
                } else {
                    null
                },
            )
        }

    val captureLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { result ->
            pendingFileChooserInFlight = false
            completeFileChooser(
                if (pendingFileChooserCallback != null) {
                    parseFileChooserResult(
                        context,
                        result.resultCode,
                        result.data,
                        pendingCaptureUri,
                    )
                } else {
                    null
                },
            )
        }

    fun launchFilePicker(fileChooserParams: WebChromeClient.FileChooserParams) {
        runCatching {
            val intent = fileChooserParams.createIntent()
            if (
                fileChooserParams.mode ==
                    WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
            ) {
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            pendingFileChooserInFlight = true
            filePickerLauncher.launch(intent)
        }
            .onFailure {
                pendingFileChooserInFlight = false
                Log.e(Constants.APP_SCHEME, "Failed to launch file picker", it)
                completeFileChooser(null)
                ToastManager.show(
                    context,
                    context.getString(R.string.ui_unable_to_open_file_picker),
                )
            }
    }

    fun customLaunchCapture(action: String, fileSuffix: String): Boolean {
        runCatching {
            val captureDir =
                File(
                        context.cacheDir,
                        Constants.FILE_CAPTURE_CACHE_PATH_NAME,
                    )
                    .apply {
                        mkdirs()
                    }
            val outputFile =
                File.createTempFile(
                    "${Constants.FILE_CAPTURE_CACHE_PATH_NAME}_",
                    fileSuffix,
                    captureDir,
                )
            val outputUri =
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.provider",
                    outputFile,
                )
            pendingCaptureUri = outputUri
            val captureIntent =
                Intent(action).apply {
                    putExtra(MediaStore.EXTRA_OUTPUT, outputUri)
                    addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }
            if (captureIntent.resolveActivity(context.packageManager) != null) {
                pendingFileChooserInFlight = true
                captureLauncher.launch(captureIntent)
                return true
            } else {
                Log.w(
                    Constants.APP_SCHEME,
                    "No activity available for capture action: $action",
                )
            }
        }
            .onFailure {
                pendingFileChooserInFlight = false
                Log.e(
                    Constants.APP_SCHEME,
                    "Failed to launch capture action: $action",
                    it,
                )
            }
        // Keep the callback pending so the file picker fallback can complete the
        // upload.
        pendingCaptureUri = null
        return false
    }

    fun buildWebView(
        dialogs: WebViewDialogController,
        navigation: WebViewNavigationSession,
        certificateScope: CoroutineScope,
    ): WebViewCreation.Success {
        val blobInterface =
            if (userSettings.allowFileDownload) {
                BlobInterface(context)
            } else {
                null
            }
        var hideFullscreen: () -> Unit = {}
        var releaseFullscreenMediaVisibility: () -> Unit = {}
        val lifetime = WebViewLifetime()
        // Only a main-frame start can reopen progress after completion.
        // WebChromeClient also reports later iframe activity.
        var trackLoadingProgress = false

        fun startLoadingProgress() {
            trackLoadingProgress = true
            config.onProgressChanged(0)
            config.onLoadingStateChanged(true)
        }

        fun finishLoadingProgress() {
            trackLoadingProgress = false
            config.onProgressChanged(100)
            config.onLoadingStateChanged(false)
        }

        var cosmetics: WebViewCosmetics? = null
        var scriptlets: WebViewScriptlets? = null
        var requests: WebViewRequests? = null
        var backgroundPlayback: BackgroundMediaPlaybackController? = null
        var nativeGps: NativeGpsBridge? = null

        fun releaseWebView(view: WebView, rendererGone: Boolean): Boolean {
            val wasActive = navigation.isActive()
            val released =
                lifetime.release(view, rendererGone) {
                    navigation.dispose()
                    certificateScope.cancel()
                    (view as? ActionModeSafeWebView)?.disposeActionModes()
                    if (rendererGone && wasActive) {
                        finishLoadingProgress()
                    }
                    hideFullscreen()
                    cancelPdfSourceRequests(
                        view.getTag(R.id.pdf_source_token) as? String,
                    )
                    completeFileChooser(null, view)
                    if (wasActive) {
                        config.onHttpAuthRequest(null)
                    }
                    dialogs.dispose()
                    // Always cancel local work and deactivate JS bridges. The
                    // bindings skip WebView calls if its renderer has died.
                    cosmetics?.dispose(rendererGone)
                    scriptlets?.dispose(rendererGone)
                    requests?.dispose(rendererGone)
                    blobInterface?.dispose()
                    nativeGps?.dispose(rendererGone)
                    view.setTag(R.id.native_gps_bridge, null)
                    backgroundPlayback?.dispose(rendererGone)
                    view.setTag(R.id.background_media_playback_controller, null)
                    NfcBridgeManager.detachWebView(view)
                }
            return released && wasActive
        }

        fun beginLoad(url: String) {
            // javascript: executes in the current document without navigating.
            // It must not leave a loading spinner waiting for a page callback.
            if (url.startsWith("javascript:", ignoreCase = true)) {
                return
            }
            scriptlets?.refresh()
            systemSettings.history.onLoadStarted()
            val currentEntry = systemSettings.history.state.value.current
            navigation.beginLoad(
                url,
                currentEntry?.id,
                currentEntry?.url,
                resolveBlockPageUrl(
                    url,
                    config.blacklistRegexes,
                    config.whitelistRegexes,
                    userSettings,
                ) ?: url,
            )
            // Supersede a previous error before the asynchronous page-start
            // callback.
            config.onNavigationStarted(url)
            // Give every accepted main-frame load immediate feedback.
            startLoadingProgress()
        }

        fun updateAddressBarAndHistory(url: String, originalUrl: String?) {
            if (!config.canRecordHistory()) {
                return
            }
            WebViewNavigation.appendWebviewHistory(
                systemSettings,
                url,
                originalUrl,
                userSettings.replaceHistoryUrlOnRedirect &&
                    !navigation.isSameDocumentNavigation(),
                navigation.traversalEntryId(),
            )
            if (navigation.isSameDocumentNavigation()) {
                systemSettings.urlBeforeNavigation = ""
            }
            config.updateAddressBarAndHistory(url, originalUrl)
        }

        ServiceWorkerBlocker.install(contentBlocker)
        val mediaWindowVisibility = BackgroundMediaWindowVisibility()
        val webView =
            object :
                    ActionModeSafeWebView(
                        context,
                        isHostActive = {
                            navigation.isActive() && dialogs.isActive()
                        },
                    ) {
                    var awaitingPdfPageStart = false

                    override fun onWindowVisibilityChanged(visibility: Int) {
                        // The raw host window state is distinct from an
                        // ancestor hiding this WebView for fullscreen video.
                        backgroundPlayback?.onHostBackgroundChanged(
                            windowVisibility != VISIBLE,
                        )
                        val deferred =
                            mediaWindowVisibility.dispatch(
                                visibility,
                                backgroundPlayback?.shouldRetainWindowVisibility() ==
                                    true,
                            ) { updated ->
                                super.onWindowVisibilityChanged(updated)
                            }
                        if (
                            visibility != VISIBLE &&
                                userSettings.backgroundMediaPlayback
                        ) {
                            Log.d(
                                "BackgroundMediaPlayback",
                                if (deferred) {
                                    "Deferred hidden WebView window during media playback"
                                } else {
                                    "WebView window hidden without active background media session"
                                },
                            )
                        }
                    }

                    fun releaseMediaWindowVisibility() {
                        if (
                            mediaWindowVisibility.release { updated ->
                                super.onWindowVisibilityChanged(updated)
                            }
                        ) {
                            Log.d(
                                "BackgroundMediaPlayback",
                                "Restored WebView window visibility after media stopped",
                            )
                        }
                    }

                    fun clearPdfNavigation() {
                        awaitingPdfPageStart = false
                        cancelPdfSourceRequests(
                            getTag(R.id.pdf_source_token) as? String,
                        )
                        setTag(R.id.pdf_source_token, null)
                    }

                    fun blockDocument(url: String, method: String = "GET"): Boolean {
                        if (
                            !WebViewBlocker.shouldBlockDocument(
                                url,
                                method,
                                contentBlocker,
                            )
                        ) {
                            return false
                        }
                        loadBlockedPage(
                            this,
                            userSettings,
                            url,
                            BlockCause.CONTENT_BLOCKING,
                        )
                        return true
                    }

                    override fun loadUrl(url: String) {
                        if (!navigation.isActive()) {
                            return
                        }
                        val target =
                            WebViewBlocker.documentUrl(url, "GET", contentBlocker)
                        if (blockDocument(target)) {
                            return
                        }
                        beginLoad(target)
                        clearPdfNavigation()
                        super.loadUrl(target)
                    }

                    override fun loadUrl(
                        url: String,
                        additionalHttpHeaders: Map<String, String>,
                    ) {
                        if (!navigation.isActive()) {
                            return
                        }
                        val target =
                            WebViewBlocker.documentUrl(url, "GET", contentBlocker)
                        if (blockDocument(target)) {
                            return
                        }
                        beginLoad(target)
                        clearPdfNavigation()
                        super.loadUrl(target, additionalHttpHeaders)
                    }

                    override fun postUrl(url: String, postData: ByteArray) {
                        if (!navigation.isActive() || blockDocument(url, "POST")) {
                            return
                        }
                        beginLoad(url)
                        clearPdfNavigation()
                        super.postUrl(url, postData)
                    }

                    override fun reload() {
                        if (!navigation.isActive()) {
                            return
                        }
                        // Interception checks the actual method, including a
                        // reloaded POST. WebView does not expose it here.
                        url?.let { beginLoad(it) }
                        super.reload()
                    }

                    override fun stopLoading() {
                        if (navigation.isActive()) {
                            navigation.cancelCertificateRequests()
                            finishLoadingProgress()
                        }
                        super.stopLoading()
                    }

                    override fun loadDataWithBaseURL(
                        baseUrl: String?,
                        data: String,
                        mimeType: String?,
                        encoding: String?,
                        historyUrl: String?,
                    ) {
                        if (!navigation.isActive()) {
                            return
                        }
                        beginLoad(baseUrl ?: "about:blank")
                        awaitingPdfPageStart =
                            baseUrl != null &&
                                isPdfViewerUrl(baseUrl.toUri()) &&
                                isPdfSourceNavigation(
                                    getTag(R.id.pdf_source_token) as? String,
                                    baseUrl,
                                )
                        if (!awaitingPdfPageStart) {
                            clearPdfNavigation()
                        }
                        super.loadDataWithBaseURL(
                            baseUrl,
                            data,
                            mimeType,
                            encoding,
                            historyUrl,
                        )
                    }
                }
                .apply {
                    layoutParams =
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )

                    val localFileAssetLoader =
                        if (userSettings.allowLocalFiles) {
                            WebViewAssetLoader.Builder()
                                .addPathHandler(
                                    "/${Constants.WEB_CONTENT_FILES_DIR}/",
                                    WebViewAssetLoader.InternalStoragePathHandler(
                                        context,
                                        getWebContentFilesDir(context),
                                    ),
                                )
                                .build()
                        } else {
                            null
                        }

                    val pdfAssetLoader =
                        if (userSettings.supportPdfRendering) {
                            WebViewAssetLoader.Builder()
                                .setDomain(
                                    Constants.PDF_JS_ASSETS_DUMMY_URL.toUri().host
                                        ?: "",
                                )
                                .addPathHandler(
                                    "/pdfjs_local/",
                                    WebViewAssetLoader.InternalStoragePathHandler(
                                        context,
                                        File(
                                            context.filesDir,
                                            Constants.PDF_JS_ASSETS_DIR,
                                        ),
                                    ),
                                )
                                .build()
                        } else {
                            null
                        }

                    settings.apply {
                        javaScriptEnabled = userSettings.enableJavaScript
                        domStorageEnabled = userSettings.enableDomStorage
                        cacheMode = userSettings.cacheMode.mode
                        userAgentString =
                            userSettings.userAgent.takeIf { it.isNotBlank() }
                                ?: settings.userAgentString
                        layoutAlgorithm = userSettings.layoutAlgorithm.algorithm
                        useWideViewPort = userSettings.useWideViewport
                        loadWithOverviewMode = userSettings.loadWithOverviewMode

                        setGeolocationEnabled(userSettings.allowLocation)
                        setInitialScale(userSettings.initialScale)
                        setSupportZoom(userSettings.supportZoom)

                        builtInZoomControls = userSettings.builtInZoomControls
                        displayZoomControls = userSettings.displayZoomControls

                        allowFileAccess = userSettings.allowLocalFiles
                        @Suppress("DEPRECATION")
                        allowFileAccessFromFileURLs =
                            userSettings.allowFileAccessFromFileURLs
                        @Suppress("DEPRECATION")
                        allowUniversalAccessFromFileURLs =
                            userSettings.allowUniversalAccessFromFileURLs
                        mediaPlaybackRequiresUserGesture =
                            userSettings.mediaPlaybackRequiresUserGesture

                        mixedContentMode = userSettings.mixedContentMode.mode
                        overScrollMode = userSettings.overScrollMode.mode
                    }

                    cosmetics = WebViewCosmetics.attach(this, contentBlocker, scope)
                    requests = WebViewRequests.attach(this, contentBlocker)
                    scriptlets =
                        WebViewScriptlets.attach(this, contentBlocker, scope)

                    nativeGps = NativeGpsBridge.attach(this, userSettings)
                    setTag(R.id.native_gps_bridge, nativeGps)

                    if (userSettings.enableBatteryApi) {
                        addJavascriptInterface(
                            BatteryInterface(context),
                            BatteryInterface.NAME,
                        )
                    }
                    if (userSettings.enableBrightnessApi) {
                        addJavascriptInterface(
                            BrightnessInterface(context),
                            BrightnessInterface.NAME,
                        )
                    }
                    if (userSettings.allowNfc) {
                        addJavascriptInterface(
                            NfcInterface(context),
                            NfcInterface.NAME,
                        )
                        NfcBridgeManager.attachWebView(this)
                        withOptionalWebViewFeature(
                            WebViewFeature.DOCUMENT_START_SCRIPT,
                        ) {
                            if (
                                WebViewFeature.isFeatureSupported(
                                    WebViewFeature.DOCUMENT_START_SCRIPT,
                                )
                            ) {
                                val _ = runCatching {
                                    WebViewCompat.addDocumentStartJavaScript(
                                        this,
                                        NfcInterface.JS_WEB_NFC_HOOK,
                                        setOf("*"),
                                    )
                                }
                            }
                        }
                    }
                    if (!userSettings.enableVibrationApi) {
                        withOptionalWebViewFeature(
                            WebViewFeature.DOCUMENT_START_SCRIPT,
                        ) {
                            if (
                                WebViewFeature.isFeatureSupported(
                                    WebViewFeature.DOCUMENT_START_SCRIPT,
                                )
                            ) {
                                val _ = runCatching {
                                    WebViewCompat.addDocumentStartJavaScript(
                                        this,
                                        generateDisableVibrationApiScript(),
                                        setOf("*"),
                                    )
                                }
                            }
                        }
                    }
                    blobInterface?.let {
                        addJavascriptInterface(it, BlobInterface.NAME)
                    }

                    val requestUserAgent = settings.userAgentString
                    fun isCurrentPdfSource(token: String): Boolean =
                        navigation.isActive() &&
                            getTag(R.id.pdf_source_token) == token

                    val compatClient =
                        object : WebViewClientCompat() {
                            override fun onReceivedClientCertRequest(
                                view: WebView?,
                                request: ClientCertRequest?,
                            ) {
                                if (request == null) {
                                    return
                                }
                                if (!navigation.isActive()) {
                                    request.ignore()
                                    return
                                }
                                handleMutualTlsRequest(
                                    activity = context as? Activity,
                                    context = context,
                                    request = request,
                                    siteRules = {
                                        parseMutualTlsRules(userSettings.mutualTls)
                                            .orEmpty()
                                    },
                                    systemSettings = systemSettings,
                                    scope =
                                        navigation.documentCertificateScope(
                                            certificateScope,
                                        ),
                                    isActive = {
                                        navigation.isActive() && dialogs.isActive()
                                    },
                                )
                            }

                            override fun onPageStarted(
                                view: WebView?,
                                url: String?,
                                favicon: Bitmap?,
                            ) {
                                if (!navigation.acceptsPageStart(url)) {
                                    return
                                }
                                // Some redirects and POST loads bypass
                                // shouldOverrideUrlLoading.
                                if (url != null && isInvalidNavigationUrl(url)) {
                                    view?.stopLoading()
                                    loadBlockedPage(
                                        view,
                                        userSettings,
                                        url,
                                        BlockCause.INVALID_URL,
                                    )
                                    return
                                }
                                val pdfToken =
                                    getTag(R.id.pdf_source_token) as? String
                                val isCurrentPdfNavigation =
                                    isPdfSourceNavigation(pdfToken, url)
                                if (
                                    (awaitingPdfPageStart ||
                                        (url != null &&
                                            isPdfViewerUrl(url.toUri()))) &&
                                        !isCurrentPdfNavigation
                                ) {
                                    // An older ordinary page or viewer may start
                                    // after the new PDF
                                    // load was requested. It must not clear the new
                                    // viewer's state.
                                    return
                                }
                                if (url != null && navigation.pageStarted(url)) {
                                    systemSettings.history.onLoadStarted()
                                }
                                startLoadingProgress()
                                backgroundPlayback?.onNavigationStarted()
                                nativeGps?.onNavigationStarted(url)
                                awaitingPdfPageStart = false
                                url?.let(config.onNavigationStarted)
                                config.onHttpAuthRequest(null)
                                view?.let { completeFileChooser(null, it) }
                                if (!isCurrentPdfNavigation) {
                                    cancelPdfSourceRequests(pdfToken)
                                    setTag(R.id.pdf_source_token, null)
                                }
                                blobInterface?.abortAllDownloads()
                                NfcBridgeManager.resetSession()
                                if (userSettings.requestFocusOnPageStart) {
                                    val _ = runCatching {
                                        view?.requestFocus()
                                    }
                                }
                                if (
                                    userSettings.applyAppTheme &&
                                        userSettings.theme != ThemeOption.SYSTEM
                                ) {
                                    evaluateJavascript(
                                        generatePrefersColorSchemeOverrideScript(
                                            userSettings.theme,
                                        ),
                                        null,
                                    )
                                }
                                if (userSettings.allowFileDownload) {
                                    view?.evaluateJavascript(
                                        BlobInterface.JS_BLOB_HOOK,
                                        null,
                                    )
                                }
                                if (
                                    userSettings.customScriptOnPageStart.isNotBlank()
                                ) {
                                    view?.evaluateJavascript(
                                        wrapJsInIIFE(
                                            userSettings.customScriptOnPageStart,
                                        ),
                                        null,
                                    )
                                }
                                if (userSettings.allowNfc) {
                                    view?.evaluateJavascript(
                                        NfcInterface.JS_WEB_NFC_HOOK,
                                        null,
                                    )
                                }
                                if (!userSettings.enableVibrationApi) {
                                    view?.evaluateJavascript(
                                        generateDisableVibrationApiScript(),
                                        null,
                                    )
                                }
                                super.onPageStarted(view, url, favicon)
                            }

                            override fun onPageFinished(
                                view: WebView?,
                                url: String?,
                            ) {
                                val completedLoad =
                                    navigation.acceptedCompletionToken(
                                        url,
                                        this@apply.url,
                                    ) ?: return
                                finishLoadingProgress()
                                config.finishSwipeRefresh(this@apply)
                                // Document-start injection handles normal page
                                // loads.
                                // Also install on the completed document as a
                                // fallback
                                // for WebViews without document-start support.
                                if (userSettings.allowNfc) {
                                    view?.evaluateJavascript(
                                        NfcInterface.JS_WEB_NFC_HOOK,
                                        null,
                                    )
                                }
                                if (cosmetics == null) {
                                    cosmetics =
                                        WebViewCosmetics.attach(
                                            this@apply,
                                            contentBlocker,
                                            scope,
                                        )
                                }
                                cosmetics?.onPageFinished()
                                backgroundPlayback?.onPageFinished()

                                url?.let {
                                    /*
                                     * [URL_BEFORE_NAVIGATION] reset when loaded - must check
                                     * progress = 100 due to webview bug where onPageFinished
                                     * gets called multiple times.
                                     * https://issuetracker.google.com/issues/36983315
                                     */
                                    if (
                                        progress == 100 &&
                                            navigation.finishLoad(completedLoad)
                                    ) {
                                        if (
                                            userSettings.applyDesktopViewportWidth >=
                                                Constants.MIN_DESKTOP_WIDTH
                                        ) {
                                            view?.evaluateJavascript(
                                                generateDesktopViewportScript(
                                                    userSettings
                                                        .applyDesktopViewportWidth,
                                                ),
                                                null,
                                            )
                                        }
                                        if (userSettings.enableDarkReader) {
                                            view?.evaluateJavascript(
                                                generateDarkReaderScript(
                                                    context.getString(
                                                        R.string.app_name,
                                                    ),
                                                ),
                                                null,
                                            )
                                        }
                                        if (userSettings.enableErudaConsole) {
                                            view?.evaluateJavascript(
                                                generateErudaConsoleScript(
                                                    context.getString(
                                                        R.string.app_name,
                                                    ),
                                                ),
                                                null,
                                            )
                                        }
                                        if (
                                            userSettings.customScriptOnPageFinish
                                                .isNotBlank()
                                        ) {
                                            view?.evaluateJavascript(
                                                wrapJsInIIFE(
                                                    userSettings
                                                        .customScriptOnPageFinish,
                                                ),
                                                null,
                                            )
                                        }
                                        systemSettings.urlBeforeNavigation = ""
                                        config.onMainFrameLoadFinished(this@apply)
                                    }
                                }
                            }

                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): WebResourceResponse? {
                                if (request != null) {
                                    handlePdfSourceRequest(
                                            context,
                                            request,
                                            requestUserAgent,
                                            userSettings,
                                            config.blacklistRegexes,
                                            config.whitelistRegexes,
                                            isDocumentBlocked = {
                                                WebViewBlocker.shouldBlockDocument(
                                                    it,
                                                    "GET",
                                                    contentBlocker,
                                                )
                                            },
                                            documentUrl = {
                                                WebViewBlocker.documentUrl(
                                                    it,
                                                    "GET",
                                                    contentBlocker,
                                                )
                                            },
                                            onAuthenticationRequired = {
                                                token,
                                                _,
                                                authRequest ->
                                                if (
                                                    !post {
                                                        if (
                                                            isCurrentPdfSource(token)
                                                        ) {
                                                            config.onHttpAuthRequest(
                                                                authRequest,
                                                            )
                                                        } else {
                                                            authRequest.cancel()
                                                        }
                                                    }
                                                ) {
                                                    authRequest.cancel()
                                                }
                                            },
                                            onAuthenticated = { token, sourceUrl ->
                                                post {
                                                    if (isCurrentPdfSource(token)) {
                                                        config.onPdfUrlRequested(
                                                            this@apply,
                                                            sourceUrl,
                                                        )
                                                    }
                                                }
                                            },
                                            onViewerEvent = { token, sourceUrl, event
                                                ->
                                                post {
                                                    if (isCurrentPdfSource(token)) {
                                                        val targetUrl =
                                                            sourceUrl.ifEmpty {
                                                                systemSettings
                                                                    .currentUrl
                                                            }
                                                        when (event) {
                                                            "error" ->
                                                                config
                                                                    .setLastErrorUrl(
                                                                        targetUrl,
                                                                    )
                                                            "loaded",
                                                            "authentication" ->
                                                                config
                                                                    .setLastErrorUrl(
                                                                        "",
                                                                    )
                                                            "retry" ->
                                                                config
                                                                    .onPdfUrlRequested(
                                                                        this@apply,
                                                                        targetUrl,
                                                                    )
                                                            PDF_SIGN_IN_EVENT -> {
                                                                if (
                                                                    isPdfSourceNavigation(
                                                                        token,
                                                                        this@apply
                                                                            .url,
                                                                    )
                                                                ) {
                                                                    handleUrlLoading(
                                                                        view =
                                                                            this@apply,
                                                                        requestUrl =
                                                                            sourceUrl,
                                                                        isMainFrame =
                                                                            true,
                                                                        method =
                                                                            "GET",
                                                                        openPdfSignIn =
                                                                            true,
                                                                    )
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            },
                                            onClientCertificateRequired = {
                                                token,
                                                _,
                                                certRequest ->
                                                if (
                                                    !post {
                                                        if (
                                                            isCurrentPdfSource(
                                                                token,
                                                            ) && dialogs.isActive()
                                                        ) {
                                                            handleMutualTlsRequest(
                                                                context as? Activity,
                                                                context,
                                                                certRequest,
                                                                {
                                                                    parseMutualTlsRules(
                                                                            userSettings
                                                                                .mutualTls,
                                                                        )
                                                                        .orEmpty()
                                                                },
                                                                systemSettings,
                                                                certificateScope,
                                                                isActive = {
                                                                    isCurrentPdfSource(
                                                                        token,
                                                                    ) &&
                                                                        dialogs
                                                                            .isActive()
                                                                },
                                                            )
                                                        } else {
                                                            certRequest.ignore()
                                                        }
                                                    }
                                                ) {
                                                    certRequest.ignore()
                                                }
                                            },
                                            onSslError = { token, _, sslRequest ->
                                                if (
                                                    !post {
                                                        if (
                                                            isCurrentPdfSource(token)
                                                        ) {
                                                            handleSslErrorPromptRequest(
                                                                context,
                                                                sslRequest,
                                                                dialogs,
                                                            )
                                                        } else {
                                                            sslRequest.cancel()
                                                        }
                                                    }
                                                ) {
                                                    sslRequest.cancel()
                                                }
                                            },
                                        )
                                        ?.let {
                                            return it
                                        }

                                    interceptAssetRequest(
                                            request.url,
                                            localFileAssetLoader,
                                            pdfAssetLoader,
                                            context,
                                            localFileBlockCause = { url ->
                                                getBlockInfo(
                                                        url,
                                                        config.blacklistRegexes,
                                                        config.whitelistRegexes,
                                                        userSettings,
                                                    )
                                                    .second
                                                    ?: BlockCause.CONTENT_BLOCKING
                                                        .takeIf {
                                                            request.isForMainFrame &&
                                                                WebViewBlocker
                                                                    .shouldBlockDocument(
                                                                        url,
                                                                        request
                                                                            .method,
                                                                        contentBlocker,
                                                                    )
                                                        }
                                            },
                                            blockedLocalFileHtml = { cause ->
                                                if (request.isForMainFrame) {
                                                    blockedPageHtml(
                                                        userSettings,
                                                        request.url.toString(),
                                                        cause,
                                                    )
                                                } else {
                                                    null
                                                }
                                            },
                                        )
                                        ?.let {
                                            return it
                                        }

                                    // Preserve PDF and local-file handling before
                                    // checking web requests. POST navigations
                                    // can reach interception without an override.
                                    interceptBlockedNavigation(request)?.let {
                                        return it
                                    }

                                    WebViewBlocker.intercept(
                                            request,
                                            contentBlocker,
                                            blockedDocumentHtml = {
                                                blockedPageHtml(
                                                    userSettings,
                                                    it,
                                                    BlockCause.CONTENT_BLOCKING,
                                                )
                                            },
                                        )
                                        ?.let {
                                            return it
                                        }
                                }
                                return super.shouldInterceptRequest(view, request)
                            }

                            private fun interceptBlockedNavigation(
                                request: WebResourceRequest,
                            ): WebResourceResponse? {
                                val uri = request.url
                                if (
                                    !request.isForMainFrame ||
                                        (!uri.scheme.equals("http", true) &&
                                            !uri.scheme.equals("https", true))
                                ) {
                                    return null
                                }
                                val url = uri.toString()
                                val cause =
                                    getBlockInfo(
                                            url,
                                            config.blacklistRegexes,
                                            config.whitelistRegexes,
                                            userSettings,
                                        )
                                        .second ?: return null
                                return blockedPageResponse(
                                    blockedPageHtml(userSettings, url, cause),
                                )
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView,
                                request: WebResourceRequest,
                            ): Boolean {
                                return handleUrlLoading(
                                    view,
                                    request.url.toString(),
                                    request.isForMainFrame,
                                    if (
                                        Build.VERSION.SDK_INT >=
                                            Build.VERSION_CODES.N
                                    ) {
                                        request.isRedirect
                                    } else {
                                        null
                                    },
                                    request.method,
                                    request.requestHeaders.orEmpty(),
                                )
                            }

                            @Deprecated("For API < 24")
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                url: String?,
                            ): Boolean {
                                // Preserve the legacy URL policy. Document filters
                                // wait for interception: this callback cannot
                                // distinguish a main frame from an HTTP iframe.
                                val isMainFrame =
                                    url?.toUri()?.scheme?.lowercase() in
                                        setOf("http", "https")
                                return handleUrlLoading(view, url, isMainFrame)
                            }

                            private fun handleUrlLoading(
                                view: WebView?,
                                requestUrl: String?,
                                isMainFrame: Boolean,
                                isRedirect: Boolean? = null,
                                method: String? = null,
                                requestHeaders: Map<String, String> = emptyMap(),
                                openPdfSignIn: Boolean = false,
                            ): Boolean {
                                if (!navigation.isActive()) {
                                    return true
                                }
                                if (requestUrl.isNullOrEmpty()) {
                                    return false
                                }
                                val resolved =
                                    resolveBlockPageTarget(
                                        requestUrl,
                                        config.blacklistRegexes,
                                        config.whitelistRegexes,
                                        userSettings,
                                    ) ?: return true
                                val resolvedUrl = resolved.url
                                val originalPolicy = resolved.blockCause
                                val navigationUrl =
                                    if (
                                        isMainFrame &&
                                            method != null &&
                                            originalPolicy == null
                                    ) {
                                        WebViewBlocker.documentUrl(
                                            resolvedUrl,
                                            method,
                                            contentBlocker,
                                        )
                                    } else {
                                        resolvedUrl
                                    }
                                if (isMainFrame) {
                                    systemSettings.urlBeingHandled = navigationUrl
                                    if (
                                        systemSettings.urlBeforeNavigation.isEmpty()
                                    ) {
                                        // [URL_BEFORE_NAVIGATION] first to run for
                                        // native navigation (non-SPA)
                                        systemSettings.urlBeforeNavigation =
                                            systemSettings.currentUrl
                                    }
                                }

                                val [schemeType, policyBlockCause] =
                                    if (navigationUrl == resolvedUrl) {
                                        resolved.schemeType to resolved.blockCause
                                    } else {
                                        getBlockInfo(
                                            url = navigationUrl,
                                            blacklistRegexes =
                                                config.blacklistRegexes,
                                            whitelistRegexes =
                                                config.whitelistRegexes,
                                            userSettings = userSettings,
                                        )
                                    }
                                val blockCause =
                                    originalPolicy
                                        ?: policyBlockCause
                                        ?: if (
                                            isMainFrame &&
                                                method != null &&
                                                WebViewBlocker.shouldBlockDocument(
                                                    navigationUrl,
                                                    method,
                                                    contentBlocker,
                                                )
                                        ) {
                                            BlockCause.CONTENT_BLOCKING
                                        } else {
                                            null
                                        }
                                if (blockCause != null) {
                                    when (
                                        userSettings.overrideUrlLoadingBlockAction
                                    ) {
                                        OverrideUrlLoadingBlockActionOption
                                            .SHOW_BLOCK_PAGE -> {
                                            if (isMainFrame) {
                                                loadBlockedPage(
                                                    view,
                                                    userSettings,
                                                    navigationUrl,
                                                    blockCause,
                                                )
                                            }
                                        }

                                        OverrideUrlLoadingBlockActionOption
                                            .SHOW_TOAST -> {
                                            ToastManager.show(
                                                context,
                                                userSettings.blockedMessage,
                                            )
                                        }

                                        else -> Unit
                                    }
                                    return true
                                }

                                if (openPdfSignIn) {
                                    if (schemeType == SchemeType.WEB) {
                                        config.onPdfSignInStarted(navigationUrl)
                                        loadUrl(navigationUrl)
                                    }
                                    return true
                                }

                                if (schemeType == SchemeType.OTHER) {
                                    if (userSettings.allowOtherUrlSchemes) {
                                        handleExternalSchemeUrl(
                                            context,
                                            navigationUrl,
                                        )
                                    }
                                    return true
                                }

                                if (
                                    isMainFrame &&
                                        view != null &&
                                        !config.isPdfSignInActive() &&
                                        userSettings.supportPdfRendering &&
                                        PdfJsManager.areAssetsReady(context) &&
                                        isWebPdf(navigationUrl, null, null) &&
                                        navigationUrl
                                            .toUri()
                                            .findLocalFileMatches(context)
                                            .size <= 1
                                ) {
                                    config.onPdfUrlRequested(view, navigationUrl)
                                    return true
                                }
                                if (navigationUrl != requestUrl) {
                                    if (isMainFrame) {
                                        loadUrl(navigationUrl, requestHeaders)
                                    }
                                    return true
                                }
                                if (isMainFrame) {
                                    if (isRedirect != true) {
                                        systemSettings.history.onLoadStarted()
                                    }
                                    navigation.mainFrameNavigation(
                                        requestUrl,
                                        isRedirect,
                                    )
                                    clearPdfNavigation()
                                    // Without frame metadata, onPageStarted is
                                    // responsible for progress and retry state.
                                    // Fragment-only changes do not load a document.
                                    val currentUrl = view?.url
                                    if (
                                        method != null &&
                                            (currentUrl == null ||
                                                requestUrl == currentUrl ||
                                                requestUrl.substringBefore('#') !=
                                                    currentUrl.substringBefore('#'))
                                    ) {
                                        config.onNavigationStarted(requestUrl)
                                        startLoadingProgress()
                                    }
                                }
                                return false
                            }

                            override fun doUpdateVisitedHistory(
                                view: WebView?,
                                url: String?,
                                isReload: Boolean,
                            ) {
                                if (
                                    !navigation.acceptsHistory(
                                        url,
                                        originalUrl,
                                        this@apply.url,
                                    ) || url == null
                                ) {
                                    return
                                }
                                if (isInvalidNavigationUrl(url)) {
                                    view?.stopLoading()
                                    loadBlockedPage(
                                        view,
                                        userSettings,
                                        url,
                                        BlockCause.INVALID_URL,
                                    )
                                    return
                                }
                                val nativeHistory = copyBackForwardList()
                                val nativeIndex =
                                    nativeHistory.currentItem
                                        ?.url
                                        ?.takeIf { sameNavigationUrl(it, url) }
                                        ?.let { nativeHistory.currentIndex }
                                navigation.historyCommitted(
                                    url,
                                    originalUrl,
                                    nativeIndex,
                                )
                                val isPdfViewer = isPdfViewerUrl(url.toUri())
                                val navigationUrl =
                                    if (isPdfViewer) {
                                        resolveBlockPageUrl(
                                            url,
                                            config.blacklistRegexes,
                                            config.whitelistRegexes,
                                            userSettings,
                                        ) ?: return
                                    } else {
                                        url
                                    }
                                val historyOriginalUrl =
                                    if (isPdfViewer) {
                                        navigationUrl
                                    } else {
                                        originalUrl
                                    }
                                if (
                                    !isPdfViewer &&
                                        sameNavigationUrl(
                                            systemSettings.urlBeingHandled,
                                            navigationUrl,
                                        )
                                ) {
                                    updateAddressBarAndHistory(
                                        navigationUrl,
                                        historyOriginalUrl,
                                    )
                                    return
                                }

                                /**
                                 * This section of the code is only ever reached if
                                 * either customLoadUrl or shouldOverrideUrlLoading
                                 * was not triggered, e.g. during JS navigation in
                                 * Single Page Applications (e.g. a React SPA).
                                 */
                                if (systemSettings.urlBeforeNavigation.isEmpty()) {
                                    systemSettings.urlBeforeNavigation =
                                        systemSettings.currentUrl
                                }

                                systemSettings.urlBeingHandled = navigationUrl

                                val [schemeType, blockCause] =
                                    getBlockInfo(
                                        url = navigationUrl,
                                        blacklistRegexes = config.blacklistRegexes,
                                        whitelistRegexes = config.whitelistRegexes,
                                        userSettings = userSettings,
                                    )

                                val uri = navigationUrl.toUri()
                                if (isCustomBlockPageUrl(schemeType, uri)) {
                                    // Already on custom block page.
                                    val blockUrl = uri.getQueryParameter("url")
                                    blockUrl?.let {
                                        updateAddressBarAndHistory(
                                            blockUrl,
                                            historyOriginalUrl,
                                        )
                                    }
                                    return
                                }

                                if (blockCause != null) {
                                    loadBlockedPage(
                                        view,
                                        userSettings,
                                        navigationUrl,
                                        blockCause,
                                    )
                                    updateAddressBarAndHistory(
                                        navigationUrl,
                                        historyOriginalUrl,
                                    )
                                    return
                                }
                                if (schemeType == SchemeType.OTHER) {
                                    return
                                }
                                updateAddressBarAndHistory(
                                    navigationUrl,
                                    historyOriginalUrl,
                                )
                            }

                            override fun onReceivedHttpAuthRequest(
                                view: WebView?,
                                handler: HttpAuthHandler?,
                                host: String?,
                                realm: String?,
                            ) {
                                if (handler == null) {
                                    return
                                }
                                if (!navigation.isActive()) {
                                    handler.cancel()
                                    return
                                }
                                config.onHttpAuthRequest(
                                    HttpAuthRequest(
                                        host,
                                        realm,
                                        onSubmit = { username, password ->
                                            handler.proceed(username, password)
                                        },
                                        onCancel = { handler.cancel() },
                                    ),
                                )
                            }

                            override fun onReceivedHttpError(
                                view: WebView,
                                request: WebResourceRequest,
                                errorResponse: WebResourceResponse,
                            ) {
                                val failingUrl = request.url.toString()
                                if (
                                    errorResponse.statusCode !in 500..599 ||
                                        !navigation.acceptsError(
                                            failingUrl,
                                            this@apply.url,
                                            request.isForMainFrame,
                                        )
                                ) {
                                    return
                                }
                                finishLoadingProgress()
                                config.setLastErrorUrl(failingUrl)
                            }

                            override fun onReceivedError(
                                view: WebView,
                                request: WebResourceRequest,
                                error: WebResourceErrorCompat,
                            ) {
                                val failingUrl = request.url.toString()
                                if (
                                    !navigation.acceptsError(
                                        failingUrl,
                                        this@apply.url,
                                        request.isForMainFrame,
                                    )
                                ) {
                                    return
                                }
                                finishLoadingProgress()
                                if (isLocalNetworkPermissionError(error)) {
                                    config.onLocalNetworkPermissionMissing()
                                }
                                config.setLastErrorUrl(failingUrl)
                            }

                            @Deprecated("For API < 23")
                            override fun onReceivedError(
                                view: WebView?,
                                errorCode: Int,
                                description: String?,
                                failingUrl: String?,
                            ) {
                                if (
                                    Build.VERSION.SDK_INT < Build.VERSION_CODES.M &&
                                        navigation.acceptsError(
                                            failingUrl,
                                            this@apply.url,
                                            isMainFrame = true,
                                        ) &&
                                        !failingUrl.isNullOrEmpty()
                                ) {
                                    finishLoadingProgress()
                                    config.setLastErrorUrl(failingUrl)
                                }
                            }

                            @SuppressLint("WebViewClientOnReceivedSslError")
                            override fun onReceivedSslError(
                                view: WebView?,
                                handler: SslErrorHandler?,
                                error: SslError?,
                            ) {
                                if (!navigation.isActive()) {
                                    handler?.cancel()
                                    return
                                }
                                when (userSettings.sslErrorMode) {
                                    SslErrorModeOption.BLOCK -> handler?.cancel()
                                    SslErrorModeOption.PROMPT ->
                                        handleSslErrorPromptRequest(
                                            context,
                                            handler,
                                            error,
                                            dialogs,
                                        )

                                    SslErrorModeOption.PROCEED -> handler?.proceed()
                                }
                            }

                            // Framework invokes this callback only from API 26
                            // onward.
                            @RequiresApi(Build.VERSION_CODES.O)
                            override fun onRenderProcessGone(
                                view: WebView,
                                detail: RenderProcessGoneDetail,
                            ): Boolean {
                                Log.e(
                                    Constants.APP_SCHEME,
                                    "WebView renderer gone. crashed=${detail.didCrash()}, " +
                                        "priority=${detail.rendererPriorityAtExit()}",
                                )
                                if (releaseWebView(view, rendererGone = true)) {
                                    config.onRenderProcessGone()
                                }
                                return true
                            }
                        }
                    webViewClient =
                        if (needsFrameworkWebViewClient(context)) {
                            LegacyWebViewClient(compatClient)
                        } else {
                            compatClient
                        }

                    webChromeClient =
                        object : WebChromeClient() {
                            private var customView: View? = null
                            private var customViewCallback: CustomViewCallback? =
                                null
                            private var fullScreenContainer: FrameLayout? = null

                            init {
                                hideFullscreen = ::onHideCustomView
                            }

                            override fun onProgressChanged(
                                view: WebView?,
                                newProgress: Int,
                            ) {
                                if (navigation.isActive() && trackLoadingProgress) {
                                    if (newProgress >= 100) {
                                        trackLoadingProgress = false
                                    }
                                    config.onProgressChanged(
                                        newProgress.coerceIn(0, 100),
                                    )
                                }
                            }

                            override fun onPermissionRequest(
                                request: PermissionRequest,
                            ) {
                                if (!navigation.isActive()) {
                                    request.deny()
                                    return
                                }
                                handlePermissionRequest(
                                    context,
                                    request,
                                    systemSettings,
                                    userSettings,
                                    dialogs,
                                )
                            }

                            override fun onPermissionRequestCanceled(
                                request: PermissionRequest,
                            ) {
                                dialogs.dismiss(request, resolveRequest = false)
                            }

                            override fun onGeolocationPermissionsShowPrompt(
                                origin: String?,
                                callback: GeolocationPermissions.Callback?,
                            ) {
                                if (!navigation.isActive()) {
                                    callback?.invoke(origin, false, false)
                                    return
                                }
                                origin?.let {
                                    handleGeolocationRequest(
                                        context,
                                        it.trimEnd('/'),
                                        nativeGps?.permissionCallback(it, callback)
                                            ?: callback,
                                        systemSettings,
                                        userSettings,
                                        dialogs,
                                    )
                                }
                            }

                            override fun onGeolocationPermissionsHidePrompt() {
                                dialogs.dismiss(
                                    WebViewDialogController.GEOLOCATION_PROMPT,
                                    resolveRequest = false,
                                )
                            }

                            override fun onShowCustomView(
                                view: View,
                                callback: CustomViewCallback,
                            ) {
                                if (!navigation.isActive() || customView != null) {
                                    callback.onCustomViewHidden()
                                    return
                                }

                                val activity = context as? Activity
                                if (activity == null) {
                                    callback.onCustomViewHidden()
                                    return
                                }
                                // Fullscreen video is hosted outside the WebView.
                                // Guard both views while the same media session is
                                // active.
                                val mediaContainer =
                                    BackgroundMediaFullscreenContainer(activity) {
                                            backgroundPlayback
                                                ?.shouldRetainWindowVisibility() ==
                                                true
                                        }
                                        .apply {
                                            addView(
                                                view,
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                            )
                                        }
                                fullScreenContainer = mediaContainer
                                releaseFullscreenMediaVisibility =
                                    mediaContainer::releaseMediaWindowVisibility

                                customView = view
                                customViewCallback = callback

                                activity.addContentView(
                                    fullScreenContainer,
                                    ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                    ),
                                )

                                enterImmersiveMode(activity)

                                visibility = View.GONE
                                fullScreenContainer?.visibility = View.VISIBLE
                            }

                            override fun onHideCustomView() {
                                val activity = context as? Activity
                                val container = fullScreenContainer
                                val callback = customViewCallback
                                val view = customView
                                if (
                                    container == null &&
                                        callback == null &&
                                        view == null
                                ) {
                                    return
                                }
                                fullScreenContainer = null
                                customView = null
                                customViewCallback = null
                                releaseFullscreenMediaVisibility()
                                releaseFullscreenMediaVisibility = {}

                                container?.removeView(view)
                                (container?.parent as? ViewGroup)?.removeView(
                                    container,
                                )
                                visibility = View.VISIBLE

                                activity?.let {
                                    val shouldExit =
                                        config.isActive() &&
                                            !shouldBeImmersed(activity, userSettings)
                                    if (shouldExit) {
                                        exitImmersiveMode(it)
                                    }
                                }
                                try {
                                    callback?.onCustomViewHidden()
                                } catch (e: Exception) {
                                    Log.w(
                                        Constants.APP_SCHEME,
                                        "Unable to complete fullscreen cleanup",
                                        e,
                                    )
                                }
                            }

                            override fun onShowFileChooser(
                                webView: WebView,
                                filePathCallback: ValueCallback<Array<Uri>>,
                                fileChooserParams: FileChooserParams,
                            ): Boolean {
                                if (
                                    !navigation.isActive() ||
                                        pendingFileChooserInFlight ||
                                        pendingFileChooserCallback != null
                                ) {
                                    respondFileChooser(filePathCallback, null)
                                    return true
                                }
                                if (!config.userSettings.allowFilePicker) {
                                    ToastManager.show(
                                        context,
                                        context.getString(
                                            R.string
                                                .ui_file_picker_is_disabled_in_value_s_web_engine_settings,
                                            context.getString(R.string.app_name),
                                        ),
                                    )
                                    respondFileChooser(filePathCallback, null)
                                    return true
                                }

                                pendingFileChooserCallback = filePathCallback
                                pendingFileChooserOwner = webView

                                val acceptTypes =
                                    fileChooserParams.acceptTypes.filter {
                                        it.isNotBlank()
                                    }
                                val wantsImage = acceptTypes.any {
                                    it.startsWith("image/")
                                }
                                val wantsVideo = acceptTypes.any {
                                    it.startsWith("video/")
                                }
                                val wantsAudio = acceptTypes.any {
                                    it.startsWith("audio/")
                                }

                                val hasCameraPermission =
                                    ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.CAMERA,
                                    ) == PackageManager.PERMISSION_GRANTED

                                val hasAudioPermission =
                                    ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.RECORD_AUDIO,
                                    ) == PackageManager.PERMISSION_GRANTED

                                Log.d(
                                    Constants.APP_SCHEME,
                                    "File chooser request: mode=${fileChooserParams.mode}, " +
                                        "capture=${fileChooserParams.isCaptureEnabled}, acceptTypes=$acceptTypes, " +
                                        "allowCamera=${config.userSettings.allowCamera}, cameraPermission=$hasCameraPermission, " +
                                        "allowMicrophone=${config.userSettings.allowMicrophone}, audioPermission=$hasAudioPermission",
                                )

                                val captureRequest =
                                    when {
                                        !fileChooserParams.isCaptureEnabled -> null
                                        (wantsImage &&
                                            config.userSettings.allowCamera &&
                                            hasCameraPermission) -> {
                                            MediaStore.ACTION_IMAGE_CAPTURE to ".jpg"
                                        }
                                        (wantsVideo &&
                                            config.userSettings.allowCamera &&
                                            hasCameraPermission) -> {
                                            MediaStore.ACTION_VIDEO_CAPTURE to ".mp4"
                                        }
                                        (wantsAudio &&
                                            config.userSettings.allowMicrophone &&
                                            hasAudioPermission) -> {
                                            MediaStore.Audio.Media
                                                .RECORD_SOUND_ACTION to ".m4a"
                                        }
                                        else -> {
                                            null
                                        }
                                    }

                                val captureHandled =
                                    (captureRequest != null &&
                                        customLaunchCapture(
                                            captureRequest.first,
                                            captureRequest.second,
                                        ))

                                if (!captureHandled) {
                                    launchFilePicker(fileChooserParams)
                                }
                                return true
                            }
                        }

                    setOnLongClickListener {
                        if (!navigation.isActive()) {
                            return@setOnLongClickListener true
                        }
                        val result = hitTestResult
                        if (
                            userSettings.allowLinkLongPressContextMenu &&
                                (result.type == WebView.HitTestResult.IMAGE_TYPE ||
                                    result.type ==
                                        WebView.HitTestResult
                                            .SRC_IMAGE_ANCHOR_TYPE ||
                                    result.type ==
                                        WebView.HitTestResult.SRC_ANCHOR_TYPE)
                        ) {
                            when (result.type) {
                                WebView.HitTestResult.IMAGE_TYPE,
                                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                                    result.extra?.let { imageUrl ->
                                        config.onImageLongClick(imageUrl)
                                    }
                                    return@setOnLongClickListener true
                                }
                                WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                                    result.extra?.let { link ->
                                        config.onLinkLongClick(link)
                                    }
                                    return@setOnLongClickListener true
                                }
                            }
                        }
                        !userSettings.allowDefaultLongPress
                    }

                    setDownloadListener {
                        url,
                        userAgent,
                        contentDisposition,
                        mimeType,
                        _ ->
                        if (!navigation.isActive()) {
                            return@setDownloadListener
                        }
                        if (
                            userSettings.supportPdfRendering &&
                                PdfJsManager.areAssetsReady(context) &&
                                isWebPdf(url, contentDisposition, mimeType)
                        ) {
                            config.onPdfUrlRequested(this, url)
                        } else {
                            handleDownloadPrompt(
                                context = context,
                                webView = this,
                                url = url,
                                userAgent = userAgent,
                                contentDisposition = contentDisposition,
                                mimeType = mimeType,
                                dialogs = dialogs,
                            )
                        }
                    }
                }

        if (userSettings.backgroundMediaPlayback && userSettings.enableJavaScript) {
            backgroundPlayback =
                BackgroundMediaPlaybackController(webView, config.isActive) {
                    webView.releaseMediaWindowVisibility()
                    releaseFullscreenMediaVisibility()
                }
            webView.setTag(
                R.id.background_media_playback_controller,
                backgroundPlayback,
            )
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(userSettings.acceptCookies)
            setAcceptThirdPartyCookies(webView, userSettings.acceptThirdPartyCookies)
        }

        return WebViewCreation.Success(webView) {
            releaseWebView(webView, rendererGone = false)
        }
    }

    val webViewCreationResult =
        remember(recreationKey) {
            val navigation = WebViewNavigationSession(config.isActive)
            // Pending permission lookups must also belong to the active WebView,
            // not just to a live Activity.
            val dialogs = WebViewDialogController(context, navigation::isActive)
            val certificateScope =
                CoroutineScope(
                    scope.coroutineContext +
                        SupervisorJob(scope.coroutineContext[Job]),
                )
            try {
                buildWebView(dialogs, navigation, certificateScope)
            } catch (e: Exception) {
                certificateScope.cancel()
                dialogs.dispose()
                Log.e(Constants.APP_SCHEME, "Failed to create WebView", e)
                WebViewCreation.Failure(e)
            }
        }

    return webViewCreationResult
}
