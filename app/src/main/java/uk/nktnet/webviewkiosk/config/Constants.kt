package uk.nktnet.webviewkiosk.config

object Constants {
    const val WEBSITE_URL = "https://webviewkiosk.nktnet.uk"
    const val DOCUMENTATION_URL = "https://webviewkiosk.nktnet.uk/docs"
    const val SOURCE_CODE_URL = "https://github.com/nktnet1/webview-kiosk"
    const val DEFAULT_SEARCH_PROVIDER_URL = "https://duckduckgo.com?q="

    const val MIN_INACTIVITY_TIMEOUT_SECONDS = 10
    const val INACTIVITY_COUNTDOWN_SECONDS = 5
    const val MIN_REFRESH_ON_LOADING_ERROR_INTERVAL_SECONDS = 5
    const val MIN_DESKTOP_WIDTH = 640
    const val DEFAULT_KIOSK_CONTROL_PANEL_TAPS = 10
    const val MIN_KIOSK_CONTROL_PANEL_TAPS = 10
    const val MAX_KIOSK_CONTROL_PANEL_TAPS = 30

    const val WEB_CONTENT_FILES_DIR = "web-content-files"
    const val PDF_JS_ASSETS_DIR = "pdfjs-dist"
    const val PDF_JS_ASSETS_DUMMY_URL = "https://pdf-dummy.webviewkiosk.nktnet.uk"

    const val APP_SCHEME = "webviewkiosk"
    const val GEOLOCATION_RESOURCE = "${APP_SCHEME}.custom-permission.geolocation"
    const val FILE_CAPTURE_CACHE_PATH_NAME = "capture"

    const val INTENT_NAVIGATE_TO_WEBVIEW_SCREEN = "intent_navigate_to_webview_screen"
    const val INTENT_HOME_LAUNCH = "intent_home_launch"
    const val INTENT_ANDROID6_LOCK_TASK = "intent_android6_lock_task"

    const val MQTT_AUTO_RECONNECT_INTERVAL_SECONDS = 3
    const val REQUEST_CODE_LOLLIPOP_DEVICE_CREDENTIAL = 9999

    const val MAX_INT_SETTING = 999_999_999
}
