package uk.nktnet.webviewkiosk.blocking

import java.io.File
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction

internal fun File.openFilterListReader(): InputStreamReader =
    InputStreamReader(
        inputStream(),
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT),
    )
