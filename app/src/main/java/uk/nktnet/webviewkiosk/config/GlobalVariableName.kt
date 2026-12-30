package uk.nktnet.webviewkiosk.config

enum class GlobalVariableName {
    APP_INSTANCE_ID,
    APP_NAME,
    APP_VERSION,
    DEFAULT_USER_AGENT;

    companion object {
        val helpList = entries.joinToString("\n- ") { it.name }
    }
}
