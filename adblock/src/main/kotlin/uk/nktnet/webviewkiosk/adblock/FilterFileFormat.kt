package uk.nktnet.webviewkiosk.adblock

import java.io.Reader

/**
 * Check text integrity for every candidate before the Kotlin engine validates its
 * rules.
 */
fun validateFilterFileFormat(text: String) {
    val check = FilterFileFormatCheck()
    text.forEach(check::accept)
}

internal fun validateFilterFileFormat(reader: Reader) {
    val check = FilterFileFormatCheck()
    val buffer = CharArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val count = reader.read(buffer)
        if (count < 0) {
            return
        }
        for (index in 0 until count) {
            check.accept(buffer[index])
        }
    }
}

private class FilterFileFormatCheck {
    private var lineNumber = 1

    fun accept(character: Char) {
        require(
            !character.isISOControl() ||
                character == '\t' ||
                character == '\r' ||
                character == '\n',
        ) {
            val code = character.code.toString(16).uppercase().padStart(4, '0')
            "Line $lineNumber: Filter list must be plain text " +
                "(unexpected control character U+$code)."
        }
        if (character == '\n') {
            lineNumber++
        }
    }
}

/** Match String.lineSequence(), including the final line after a line break. */
internal fun Reader.filterLines(): Sequence<String> = sequence {
    val buffer = CharArray(DEFAULT_BUFFER_SIZE)
    val line = StringBuilder()
    var skipLineFeed = false
    while (true) {
        val count = read(buffer)
        if (count < 0) {
            break
        }
        var start = 0
        for (index in 0 until count) {
            val character = buffer[index]
            if (skipLineFeed) {
                skipLineFeed = false
                if (character == '\n') {
                    start = index + 1
                    continue
                }
            }
            if (character == '\r' || character == '\n') {
                line.append(buffer, start, index - start)
                yield(line.toString())
                line.setLength(0)
                start = index + 1
                skipLineFeed = character == '\r'
            }
        }
        line.append(buffer, start, count - start)
    }
    yield(line.toString())
}
