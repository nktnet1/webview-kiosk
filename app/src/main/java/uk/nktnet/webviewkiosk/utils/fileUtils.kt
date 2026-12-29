package uk.nktnet.webviewkiosk.utils

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.system.Os
import android.text.format.Formatter
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import uk.nktnet.webviewkiosk.config.Constants

val supportedMimeTypesArray =
    arrayOf(
        "text/*",
        "image/*",
        "audio/*",
        "video/*",
        "application/javascript",
        "application/json",
        "application/pdf",
        "application/txt",
        "application/xml",
    )

internal const val MAX_EDITABLE_TEXT_FILE_MIB = 1
private const val MAX_EDITABLE_TEXT_FILE_BYTES =
    MAX_EDITABLE_TEXT_FILE_MIB * 1024 * 1024

internal sealed interface LocalFileContents {
    data class Text(val value: String) : LocalFileContents

    data object TooLarge : LocalFileContents

    data object NotUtf8Text : LocalFileContents

    data object Unreadable : LocalFileContents
}

private fun readFileBytesUpTo(file: File): ByteArray? {
    val maxBytes = MAX_EDITABLE_TEXT_FILE_BYTES
    if (file.length() > maxBytes) {
        return null
    }

    return FileInputStream(file).use { input ->
        val initialCapacity = file.length().coerceAtMost(maxBytes.toLong()).toInt()
        val output = ByteArrayOutputStream(initialCapacity)
        val buffer = ByteArray(8192)
        var totalBytes = 0

        while (true) {
            val bytesRead = input.read(buffer)
            if (bytesRead < 0) {
                break
            }
            totalBytes += bytesRead
            if (totalBytes > maxBytes) {
                return null
            }
            output.write(buffer, 0, bytesRead)
        }

        output.toByteArray()
    }
}

/**
 * Reads editable UTF-8 text or reports why the contents are unavailable.
 *
 * File names and MIME metadata are not trusted. The actual contents are bounded and
 * validated so a binary file cannot become editable just by being renamed.
 */
internal fun readEditableTextFile(file: File): LocalFileContents {
    val bytes =
        try {
            if (!file.isFile) {
                return LocalFileContents.Unreadable
            }
            readFileBytesUpTo(file) ?: return LocalFileContents.TooLarge
        } catch (e: Exception) {
            Log.e(
                Constants.APP_SCHEME,
                "Failed to inspect local file for editing",
                e,
            )
            return LocalFileContents.Unreadable
        }

    if (bytes.any { it == 0.toByte() }) {
        return LocalFileContents.NotUtf8Text
    }

    val text =
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            return LocalFileContents.NotUtf8Text
        }

    val hasBinaryControlCharacters = text.any { character ->
        val code = character.code
        (code in 0x00..0x1F &&
            character != '\t' &&
            character != '\n' &&
            character != '\r') || code == 0x7F
    }
    if (hasBinaryControlCharacters) {
        return LocalFileContents.NotUtf8Text
    }

    return LocalFileContents.Text(text)
}

fun isValidLocalFileName(name: String): Boolean {
    return name.isNotBlank() &&
        name != "." &&
        name != ".." &&
        name.none { it == '/' || it == '\\' || it.isISOControl() }
}

/**
 * Creates a local file or updates an existing one. Null content preserves its bytes.
 */
@Synchronized
fun saveLocalFile(
    filesDir: File,
    file: File?,
    name: String,
    content: String?,
): Boolean {
    val fileToRename = file?.takeIf { it.getDisplayName() != name }
    if ((file == null || fileToRename != null) && !isValidLocalFileName(name)) {
        return false
    }

    val targetFile =
        when {
            fileToRename != null -> File(filesDir, "${fileToRename.getUUID()}|$name")
            file != null -> file
            else -> File(filesDir, generateUuidFileName(name))
        }
    if (
        (file != null && !file.isFile) || (targetFile != file && targetFile.exists())
    ) {
        return false
    }

    if (content == null) {
        return file != null &&
            (fileToRename == null || fileToRename.renameTo(targetFile))
    }

    val bytes = content.toByteArray(Charsets.UTF_8)
    if (bytes.size > MAX_EDITABLE_TEXT_FILE_BYTES) {
        return false
    }

    val tempFile = File(filesDir, ".wk-edit-${UUID.randomUUID()}.tmp")
    var renamedFrom: File? = null

    return try {
        FileOutputStream(tempFile).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        // Stage the new contents before moving the original file.
        if (fileToRename != null) {
            if (!fileToRename.renameTo(targetFile)) {
                return false
            }
            renamedFrom = fileToRename
        }
        Os.rename(tempFile.absolutePath, targetFile.absolutePath)
        true
    } catch (e: Exception) {
        if (renamedFrom != null && !targetFile.renameTo(renamedFrom)) {
            Log.e(
                Constants.APP_SCHEME,
                "Failed to restore the original local file name",
            )
        }
        Log.e(Constants.APP_SCHEME, "Failed to save local file", e)
        false
    } finally {
        tempFile.delete()
    }
}

fun listLocalFiles(dir: File): List<File> {
    return dir.listFiles { file ->
            file.isFile &&
                !(file.name.endsWith(".tmp") &&
                    (file.name.startsWith(".wk-edit-") ||
                        file.name.startsWith(".wk-import-")))
        }
        ?.sortedByDescending { it.lastModified() } ?: emptyList()
}

fun getFileNameFromUri(context: Context, uri: Uri): String {
    val displayName =
        if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
            readOptionalFileMetadata {
                context.contentResolver
                    .query(
                        uri,
                        arrayOf(OpenableColumns.DISPLAY_NAME),
                        null,
                        null,
                        null,
                    )
                    ?.use { cursor ->
                        val index =
                            cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index >= 0 && cursor.moveToFirst()) {
                            cursor.getString(index)
                        } else {
                            null
                        }
                    }
            }
        } else {
            null
        }
    // A document ID in the last URI segment may itself contain a path.
    return displayName?.takeIf(::isValidLocalFileName)
        ?: uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.takeIf(::isValidLocalFileName)
        ?: "uploaded_file"
}

private inline fun <T> readOptionalFileMetadata(read: () -> T?): T? =
    try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (_: RuntimeException) {
        null
    }

fun generateUuidFileName(originalName: String): String {
    return "${UUID.randomUUID()}|$originalName"
}

private fun getFileSizeFromUri(context: Context, uri: Uri): Long? {
    // Direct file URIs need only filesystem metadata, not an opened descriptor.
    if (uri.scheme == ContentResolver.SCHEME_FILE) {
        return readOptionalFileMetadata {
            uri.path?.let(::File)?.takeIf { it.isFile }?.length()
        }
    }

    val contentResolver = context.contentResolver
    val sizeFromMetadata =
        try {
            contentResolver
                .query(
                    uri,
                    arrayOf(OpenableColumns.SIZE),
                    null,
                    null,
                    null,
                )
                ?.use { cursor ->
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (
                        sizeIndex >= 0 &&
                            cursor.moveToFirst() &&
                            !cursor.isNull(sizeIndex)
                    ) {
                        cursor.getLong(sizeIndex).takeIf { it >= 0 }
                    } else {
                        null
                    }
                }
        } catch (_: Exception) {
            null
        }

    if (sizeFromMetadata != null) {
        return sizeFromMetadata
    }

    return try {
        contentResolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
            descriptor.length.takeIf { it >= 0 }
        }
    } catch (_: Exception) {
        null
    }
}

private suspend fun copyInputStreamToFile(
    input: java.io.InputStream,
    targetFile: File,
    totalBytes: Long? = null,
    onProgress: ((Float) -> Unit)? = null,
): File =
    withContext(Dispatchers.IO) {
        var copiedBytes = 0L
        val tempFile =
            File.createTempFile(".wk-import-", ".tmp", targetFile.parentFile)
        try {
            tempFile.outputStream().use { output ->
                val buffer = ByteArray(4 * 1024 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val bytesRead = input.read(buffer)
                    currentCoroutineContext().ensureActive()
                    if (bytesRead < 0) {
                        break
                    }
                    output.write(buffer, 0, bytesRead)
                    copiedBytes += bytesRead
                    if (totalBytes != null && totalBytes > 0) {
                        val progress =
                            (copiedBytes.toDouble() / totalBytes)
                                .coerceIn(0.0, 1.0)
                                .toFloat()
                        onProgress?.invoke(progress)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            Os.rename(tempFile.absolutePath, targetFile.absolutePath)
            targetFile
        } finally {
            tempFile.delete()
        }
    }

private suspend fun importContentFile(
    context: Context,
    uri: Uri,
    targetDir: File,
    onProgress: ((Float) -> Unit)?,
    getOriginalName: () -> String,
): File {
    var copiedFile: File? = null
    try {
        return withContext(Dispatchers.IO) {
            val totalBytes = getFileSizeFromUri(context, uri)
            val input =
                context.contentResolver.openInputStream(uri)
                    ?: throw IllegalArgumentException(
                        "Unable to open InputStream for URI: $uri",
                    )
            input.use {
                val file = File(targetDir, generateUuidFileName(getOriginalName()))
                copiedFile = file
                copyInputStreamToFile(it, file, totalBytes, onProgress)
            }
        }
    } catch (e: Exception) {
        // Also clean up if cancellation occurs after rename, before the result
        // is delivered back to the caller's dispatcher.
        withContext(NonCancellable + Dispatchers.IO) {
            copiedFile?.delete()
        }
        throw e
    }
}

suspend fun uploadFile(
    context: Context,
    uri: Uri,
    targetDir: File,
    onProgress: (Float) -> Unit,
): File =
    importContentFile(context, uri, targetDir, onProgress) {
        getFileNameFromUri(context, uri)
    }

suspend fun saveContentIntentToFile(
    context: Context,
    contentUri: Uri,
    targetDir: File,
    onProgress: ((Float) -> Unit)? = null,
): File =
    importContentFile(context, contentUri, targetDir, onProgress) {
        val name = getFileNameFromUri(context, contentUri)
        val extension =
            if (
                '.' !in name && contentUri.scheme == ContentResolver.SCHEME_CONTENT
            ) {
                readOptionalFileMetadata {
                    context.contentResolver.getType(contentUri)
                }
                    ?.let { mimeType ->
                        MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
                    }
            } else {
                null
            }
        if (extension == null) {
            name
        } else {
            "$name.$extension"
        }
    }

fun getWebContentFilesDir(context: Context): File {
    return File(context.filesDir, Constants.WEB_CONTENT_FILES_DIR).apply {
        if (!exists()) {
            mkdirs()
        }
    }
}

fun humanReadableSize(context: Context, size: Long): String {
    return Formatter.formatFileSize(context, size)
}

fun getMimeType(context: Context, uri: Uri): String? {
    return if (ContentResolver.SCHEME_CONTENT == uri.scheme) {
        context.contentResolver.getType(uri)
    } else {
        val extension = MimeTypeMap.getFileExtensionFromUrl(uri.toString())
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension.lowercase())
    }
}

fun isSupportedFileURLMimeType(mimeType: String?): Boolean {
    return mimeType != null &&
        supportedMimeTypesArray.any { supported ->
            supported == mimeType ||
                (supported.endsWith("/*") &&
                    mimeType.startsWith(supported.substringBefore("/*")))
        }
}

fun File.getUUID(): String {
    return this.name.split("|", limit = 2).getOrElse(0) { "" }
}

fun File.getDisplayName(): String {
    return this.name.split("|", limit = 2).getOrElse(1) { this.name }
}

fun File.getLegacyLocalFileUrl(): String {
    return "file://${Uri.encode(this.absolutePath, "/")}"
}

/** Always use the UUID-prefixed disk name for generated links. */
fun File.getLocalFileLink(): String {
    return Uri.Builder()
        .scheme("https")
        .authority(WebViewAssetLoader.DEFAULT_DOMAIN)
        .appendPath(Constants.WEB_CONTENT_FILES_DIR)
        .appendPath(name)
        .build()
        .toString()
}

// A missing UUID URL must never be silently redirected to another file's alias.
private val uuidFileNamePrefix =
    Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\|",
    )

/** Exact stored names take precedence over aliases, including UUID-based URLs. */
private fun findLocalFilesByName(
    directory: File,
    requestedName: String,
): List<File> {
    if (requestedName.isBlank()) {
        return emptyList()
    }

    return try {
        val canonicalDir = directory.canonicalFile
        val directFile = File(canonicalDir, requestedName).canonicalFile
        if (directFile.parentFile != canonicalDir) {
            return emptyList()
        }
        if (directFile.isFile) {
            return listOf(directFile)
        }
        if (uuidFileNamePrefix.containsMatchIn(requestedName)) {
            return emptyList()
        }

        listLocalFiles(canonicalDir).mapNotNull { file ->
            if (file.getDisplayName() != requestedName) {
                return@mapNotNull null
            }
            file.canonicalFile.takeIf {
                it.parentFile == canonicalDir && it.isFile
            }
        }
    } catch (_: Exception) {
        emptyList()
    }
}

fun Uri.isLocalFileLink(): Boolean {
    return scheme.equals("https", ignoreCase = true) &&
        host.equals(WebViewAssetLoader.DEFAULT_DOMAIN, ignoreCase = true) &&
        pathSegments.size == 2 &&
        pathSegments[0] == Constants.WEB_CONTENT_FILES_DIR
}

/**
 * Returns multiple matches only for a non-UUID alias with duplicate display names.
 */
internal fun Uri.findLocalFileMatches(context: Context): List<File> {
    if (!isLocalFileLink() || port !in listOf(-1, 443) || userInfo != null) {
        return emptyList()
    }

    val fileName =
        pathSegments.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return emptyList()
    return findLocalFilesByName(getWebContentFilesDir(context), fileName)
}

fun Uri.resolveLocalFileLink(context: Context): File? =
    findLocalFileMatches(context).singleOrNull()

fun getDownloadLocation(): String {
    return Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS,
        )
        .absolutePath
        .let {
            if (it.endsWith("/")) {
                it
            } else {
                "$it/"
            }
        }
}

data class RemoteFileInfo(
    val mimeType: String?,
    val contentDisposition: String?,
)

suspend fun fetchRemoteFileInfo(url: String): RemoteFileInfo? {
    return withContext(Dispatchers.IO) {
        try {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = "HEAD"
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.connect()

            val mimeType = connection.contentType

            val contentDisposition = connection.getHeaderField("Content-Disposition")
            RemoteFileInfo(
                mimeType = mimeType,
                contentDisposition = contentDisposition,
            )
        } catch (e: Exception) {
            Log.e(Constants.APP_SCHEME, "Failed to retrieve image details", e)
            null
        }
    }
}

fun extractFileNameFromContentDisposition(contentDisposition: String?): String? {
    if (contentDisposition.isNullOrEmpty()) {
        return null
    }
    Regex("filename\\*=[^']*'[^']*'([^;]+)")
        .find(contentDisposition)
        ?.groups
        ?.get(1)
        ?.value
        ?.let {
            return Uri.decode(it)
        }
    Regex("filename=\"?([^\";]+)\"?")
        .find(contentDisposition)
        ?.groups
        ?.get(1)
        ?.value
        ?.let {
            return it
        }
    return null
}
