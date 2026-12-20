package uk.nktnet.webviewkiosk.utils

fun replaceVariables(
    value: String,
    replacementMap: Map<String, String> = emptyMap(),
    trimResult: Boolean = true,
): String {
    val regex = "\\$\\{([^}]+)\\}".toRegex()
    val result =
        regex.replace(value) { matchResult ->
            val key = matchResult.groupValues[1]
            replacementMap[key] ?: matchResult.value
        }
    return if (trimResult) {
        result.trim()
    } else {
        result
    }
}
