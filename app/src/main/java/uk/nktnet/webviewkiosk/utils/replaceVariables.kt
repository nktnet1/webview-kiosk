package uk.nktnet.webviewkiosk.utils

private val variablePattern = "\\$\\{([^}]+)\\}".toRegex()

fun replaceVariables(
    value: String,
    replacementMap: Map<String, String> = emptyMap(),
    trimResult: Boolean = true,
): String = replaceVariables(value, trimResult) { replacementMap[it] }

internal fun replaceVariables(
    value: String,
    trimResult: Boolean = true,
    replacement: (String) -> String?,
): String {
    val result =
        variablePattern.replace(value) { matchResult ->
            replacement(matchResult.groupValues[1]) ?: matchResult.value
        }
    return if (trimResult) {
        result.trim()
    } else {
        result
    }
}
