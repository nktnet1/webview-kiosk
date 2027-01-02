package uk.nktnet.webviewkiosk.blocking

import android.content.Context
import androidx.annotation.WorkerThread
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import uk.nktnet.webviewkiosk.adblock.FilterListValidator
import uk.nktnet.webviewkiosk.adblock.FilterSkipReason
import uk.nktnet.webviewkiosk.adblock.FilterSource
import uk.nktnet.webviewkiosk.adblock.KotlinFilterEngine
import uk.nktnet.webviewkiosk.adblock.inspectFilterList
import uk.nktnet.webviewkiosk.config.preferencesStore
import uk.nktnet.webviewkiosk.config.valueOrNull

internal enum class FilterListType {
    FILE,
    URL,
    PRESET,
}

internal class FilterIndexReadException(cause: IOException) :
    IOException("Cannot read the filter list index", cause)

internal data class ImportedFilterList(
    val id: String,
    val name: String,
    val enabled: Boolean,
    /** The original download URL, if this list was imported from a link. */
    val sourceUrl: String? = null,
    val type: FilterListType =
        if (sourceUrl == null) {
            FilterListType.FILE
        } else {
            FilterListType.URL
        },
    /**
     * Last successful source download, including the initial import; absent for
     * local files.
     */
    val lastRefreshedAt: Long? = null,
    /** Set only after a successful download of an approved immutable preset. */
    val trusted: Boolean = false,
)

/** Counts saved entries before deduplication and cross-list rule precedence. */
internal data class FilterListInfo(
    val item: ImportedFilterList,
    val sizeBytes: Long,
    val networkRules: Int,
    val cosmeticRules: Int,
    val unsupportedRules: Int,
    val invalidRules: Int,
    val scriptletRules: Int = 0,
    val skipReasons: Map<FilterSkipReason, Int> = emptyMap(),
    val partialRules: Int = 0,
) {
    val skippedRules: Int
        get() = unsupportedRules + invalidRules

    val totalRules: Int
        get() = networkRules + cosmeticRules + scriptletRules + skippedRules
}

/**
 * Stores only user-imported plain-text lists in private app storage. No built-in
 * rules.
 */
internal class FilterListStore(
    context: Context,
    private val validator: FilterListValidator = KotlinFilterEngine(),
    private val now: () -> Long = System::currentTimeMillis,
    private val preferences: DataStore<Preferences> = indexStore(context),
) {
    private val directory =
        File(context.applicationContext.filesDir, "content-blocking-lists")
    private val cacheDirectory = context.applicationContext.cacheDir

    fun sharesIndexWith(other: FilterListStore): Boolean =
        preferences === other.preferences

    fun <T> withDownloadFile(useFile: (File) -> T): T {
        val file = File.createTempFile("filter-download-", ".tmp", cacheDirectory)
        try {
            return useFile(file)
        } finally {
            file.delete()
        }
    }

    // Keep index reads independent of the monitor held during rule validation.
    @WorkerThread
    fun list(): List<ImportedFilterList> {
        // A damaged legacy key must never crash Settings or activate unknown rules.
        val snapshot =
            try {
                runBlocking { preferences.data.first() }
            } catch (e: IOException) {
                throw FilterIndexReadException(e)
            }
        val json = snapshot.valueOrNull(INDEX_KEY) ?: return emptyList()
        val records = runCatching {
            JSONArray(json)
        }
            .getOrElse {
                return emptyList()
            }
        return (0 until records.length()).mapNotNull { index ->
            val entry = records.optJSONObject(index) ?: return@mapNotNull null
            val id = entry.optString("id")
            if (!UUID_PATTERN.matches(id)) {
                return@mapNotNull null
            }
            ImportedFilterList(
                id = id,
                name = entry.optString("name").take(MAX_NAME_LENGTH),
                enabled = entry.optBoolean("enabled", true),
                sourceUrl = entry.optString("sourceUrl").takeIf { it.isNotBlank() },
                type = readType(entry),
                trusted =
                    entry.optBoolean("trusted", false) &&
                        readType(entry) == FilterListType.PRESET &&
                        entry.optString("sourceUrl") in
                            SuggestedFilterLists.trustedUrls,
                lastRefreshedAt =
                    entry.optLong("lastRefreshedAt", 0).takeIf { it > 0 },
            )
        }
    }

    private fun readType(entry: JSONObject): FilterListType {
        val url = entry.optString("sourceUrl").takeIf { it.isNotBlank() }
        val saved = runCatching {
            FilterListType.valueOf(entry.optString("type"))
        }
            .getOrNull()
        // Existing installations never stored a type. Treat matching presets as
        // presets,
        // and all other downloads as editable URL lists; local files remain local.
        return saved
            ?: when {
                url == null -> FilterListType.FILE
                SuggestedFilterLists.all.any { it.url == url } ->
                    FilterListType.PRESET
                else -> FilterListType.URL
            }
    }

    /**
     * Called on Dispatchers.IO, never from Compose or the request-interception
     * thread.
     */
    @Synchronized
    fun containsSource(sourceUrl: String): Boolean =
        list().any { it.sourceUrl == sourceUrl }

    @Synchronized
    fun containsPreset(sourceUrl: String): Boolean =
        list().any {
            it.type == FilterListType.PRESET && it.sourceUrl == sourceUrl
        }

    @Synchronized
    fun containsUrl(sourceUrl: String): Boolean =
        list().any {
            it.type == FilterListType.URL && it.sourceUrl == sourceUrl
        }

    @Synchronized
    fun importFrom(
        name: String,
        input: InputStream,
        sourceUrl: String? = null,
        type: FilterListType =
            if (sourceUrl == null) {
                FilterListType.FILE
            } else {
                FilterListType.URL
            },
        trusted: Boolean = false,
    ): ImportedFilterList =
        importNew(name, input, sourceUrl, type, enabled = true, trusted = trusted)

    private fun importNew(
        name: String,
        input: InputStream,
        sourceUrl: String?,
        type: FilterListType,
        enabled: Boolean,
        trusted: Boolean = false,
    ): ImportedFilterList {
        require(
            !trusted ||
                type == FilterListType.PRESET &&
                    sourceUrl in SuggestedFilterLists.trustedUrls,
        ) {
            "Only approved uBlock presets may be trusted"
        }
        require((type == FilterListType.FILE) == (sourceUrl == null)) {
            "A file has no download URL; a URL or preset needs one"
        }
        require(
            type != FilterListType.PRESET ||
                SuggestedFilterLists.all.any { it.url == sourceUrl },
        ) {
            "Unknown preset filter list"
        }
        val existing = list()
        require(
            type != FilterListType.PRESET ||
                existing.none {
                    it.type == FilterListType.PRESET && it.sourceUrl == sourceUrl
                },
        ) {
            "This preset has already been added"
        }
        require(
            type != FilterListType.URL ||
                existing.none {
                    it.type == FilterListType.URL && it.sourceUrl == sourceUrl
                },
        ) {
            "A URL list with this address already exists"
        }
        require(existing.size < MAX_LISTS) {
            "At most $MAX_LISTS filter lists are supported"
        }
        val currentBytes = existing.sumOf { fileFor(it.id).length() }
        require(currentBytes < MAX_TOTAL_BYTES) { "Filter-list storage is full" }
        val temporary = writeValidatedTempFile(input, currentBytes, trusted)
        try {
            val item =
                ImportedFilterList(
                    id = UUID.randomUUID().toString(),
                    name = validateName(name),
                    enabled = enabled,
                    sourceUrl = sourceUrl,
                    type = type,
                    trusted = trusted,
                    lastRefreshedAt =
                        if (sourceUrl != null) {
                            now()
                        } else {
                            null
                        },
                )
            val destination = fileFor(item.id)
            if (!temporary.renameTo(destination)) {
                throw IOException("Failed to save imported filter list")
            }
            try {
                save(existing + item)
            } catch (e: Exception) {
                destination.delete()
                throw e
            }
            return item
        } finally {
            temporary.delete()
        }
    }

    private fun validateName(name: String): String =
        name.trim().also { normalized ->
            require(normalized.isNotEmpty()) { "List name cannot be empty" }
            require(normalized.length <= MAX_NAME_LENGTH) {
                "List name must be at most $MAX_NAME_LENGTH characters"
            }
            require(normalized.none { it.isISOControl() }) {
                "List name contains invalid characters"
            }
        }

    /** Preset definitions are immutable. */
    @Synchronized
    fun rename(id: String, name: String) {
        val existing = list()
        val item =
            existing.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("Unknown filter list")
        require(item.type != FilterListType.PRESET) { "Preset lists are read-only" }
        val normalized = validateName(name)
        save(
            existing.map {
                if (it.id == id) {
                    it.copy(name = normalized)
                } else {
                    it
                }
            },
        )
    }

    /**
     * A clone copies the cached rules without network access and starts disabled.
     */
    @Synchronized
    fun cloneList(id: String, name: String? = null): ImportedFilterList {
        val existing = list()
        val item =
            existing.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("Unknown filter list")
        require(item.type == FilterListType.FILE) {
            "${if (item.type == FilterListType.URL) {
"URL"
} else {
"Preset"
}} lists cannot be cloned"
        }
        val file = fileFor(id)
        if (!file.isFile) {
            throw IOException("Original filter list is missing")
        }
        val proposedName =
            name ?: "${item.name.removeSuffix(".txt")} (copy)".take(MAX_NAME_LENGTH)
        return file.inputStream().use { input ->
            importNew(
                proposedName,
                input,
                null,
                FilterListType.FILE,
                enabled = false,
            )
        }
    }

    /**
     * Read small local lists for inline editing; large lists can be replaced from a
     * file.
     */
    @Synchronized
    fun editableFileText(id: String): String? {
        val item =
            list().firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("Unknown filter list")
        require(item.type == FilterListType.FILE) {
            "Only file lists have editable text"
        }
        val file = fileFor(id)
        if (!file.isFile) {
            throw IOException("Original filter list is missing")
        }
        return if (file.length() > MAX_INLINE_EDIT_BYTES) {
            null
        } else {
            file.readText(Charsets.UTF_8)
        }
    }

    /** File edits keep their ID and activation state, including name-only edits. */
    @Synchronized
    fun updateFile(
        id: String,
        name: String,
        input: InputStream? = null,
    ): ImportedFilterList {
        val existing = list()
        val item =
            existing.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("Unknown filter list")
        require(item.type == FilterListType.FILE) {
            "This is not an editable file list"
        }
        val updated = item.copy(name = validateName(name))
        if (input == null) {
            save(
                existing.map {
                    if (it.id == id) {
                        updated
                    } else {
                        it
                    }
                },
            )
            return updated
        }
        return replaceContent(existing, item, updated, input)
    }

    /**
     * Replace a downloaded list in-place; failed downloads cannot damage existing
     * rules.
     */
    @Synchronized
    fun replaceFromSource(
        id: String,
        sourceUrl: String,
        input: InputStream,
        trusted: Boolean = false,
    ): ImportedFilterList {
        val existing = list()
        val item =
            existing.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("Unknown filter list")
        require(item.sourceUrl != null && item.sourceUrl == sourceUrl) {
            "This list does not have the specified download URL"
        }
        require(
            !trusted ||
                item.type == FilterListType.PRESET &&
                    sourceUrl in SuggestedFilterLists.trustedUrls,
        ) {
            "Only approved uBlock presets may be trusted"
        }
        return replaceContent(existing, item, item.copy(trusted = trusted), input)
    }

    /**
     * Apply a changed URL and its downloaded rules as one edit, not two independent
     * saves.
     */
    @Synchronized
    fun updateUrl(
        id: String,
        originalUrl: String,
        url: String,
        name: String,
        input: InputStream,
    ): ImportedFilterList {
        val existing = list()
        val item =
            existing.firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("Unknown filter list")
        require(item.type == FilterListType.URL && item.sourceUrl == originalUrl) {
            "This is not an editable URL list"
        }
        require(
            url == originalUrl ||
                existing.none {
                    it.id != id &&
                        it.type == FilterListType.URL &&
                        it.sourceUrl == url
                },
        ) {
            "A URL list with this address already exists"
        }
        return replaceContent(
            existing,
            item,
            item.copy(name = validateName(name), sourceUrl = url),
            input,
        )
    }

    private fun replaceContent(
        existing: List<ImportedFilterList>,
        item: ImportedFilterList,
        updated: ImportedFilterList,
        input: InputStream,
    ): ImportedFilterList {
        val destination = fileFor(item.id)
        if (!destination.isFile) {
            throw IOException("Original filter list is missing")
        }
        // Exclude the old copy from the quota so full stores can still update a
        // list.
        val otherBytes =
            existing.filterNot { it.id == item.id }.sumOf { fileFor(it.id).length() }
        val temporary = writeValidatedTempFile(input, otherBytes, updated.trusted)
        val refreshed =
            if (updated.sourceUrl != null) {
                updated.copy(lastRefreshedAt = now())
            } else {
                updated
            }
        val backup = File.createTempFile("backup-", ".tmp", directory)
        backup.delete()
        try {
            if (!destination.renameTo(backup)) {
                throw IOException("Failed to back up filter list")
            }
            try {
                if (!temporary.renameTo(destination)) {
                    throw IOException("Failed to update filter list")
                }
                if (item != refreshed) {
                    save(
                        existing.map {
                            if (it.id == item.id) {
                                refreshed
                            } else {
                                it
                            }
                        },
                    )
                }
            } catch (e: Exception) {
                destination.delete()
                if (!backup.renameTo(destination)) {
                    e.addSuppressed(
                        IOException(
                            "Unable to restore original list; backup retained at ${backup.name}",
                        ),
                    )
                }
                throw e
            }
            backup.delete()
            return refreshed
        } finally {
            temporary.delete()
        }
    }

    /**
     * Shared import/refresh validation, writing new bytes before changing the active
     * file.
     */
    private fun writeValidatedTempFile(
        input: InputStream,
        otherBytes: Long,
        trusted: Boolean = false,
    ): File {
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("Cannot create filter-list directory")
        }
        val temporary = File.createTempFile("import-", ".tmp", directory)
        var validated = false
        try {
            var written = 0L
            input.use { source ->
                temporary.outputStream().buffered().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) {
                            break
                        }
                        written += count
                        require(written <= MAX_LIST_BYTES) {
                            "Filter list exceeds $MAX_LIST_MIB MiB"
                        }
                        require(otherBytes + written <= MAX_TOTAL_BYTES) {
                            "Total filter lists exceed $MAX_TOTAL_MIB MiB"
                        }
                        output.write(buffer, 0, count)
                    }
                }
            }
            require(written > 0L) { "Filter list is empty" }
            try {
                // Check encoding and text integrity before rule syntax. Both reads
                // stream from the staged file and preserve the original bytes.
                validator.validateSource(temporary::openFilterListReader, trusted)
            } catch (_: CharacterCodingException) {
                throw IllegalArgumentException("Filter list must be UTF-8 text")
            }
            validated = true
            return temporary
        } catch (error: OutOfMemoryError) {
            throw IOException(
                "Not enough memory to validate this filter list",
                error,
            )
        } finally {
            if (!validated) {
                temporary.delete()
            }
        }
    }

    @Synchronized
    fun setEnabled(id: String, enabled: Boolean) {
        setEnabled(setOf(id), enabled)
    }

    /** Validate the selection before committing one index change. */
    @Synchronized
    fun setEnabled(ids: Set<String>, enabled: Boolean) {
        val existing = list()
        require(existing.map { it.id }.toSet().containsAll(ids)) {
            "Unknown filter list"
        }
        val updated = existing.map {
            if (it.id in ids) {
                it.copy(enabled = enabled)
            } else {
                it
            }
        }
        if (updated != existing) {
            save(updated)
        }
    }

    /** Persist one bulk change; callers queue one engine reload after it commits. */
    @Synchronized
    fun setAllEnabled(enabled: Boolean) {
        setEnabled(list().map { it.id }.toSet(), enabled)
    }

    /** Persist display order and engine input order without touching rule files. */
    @Synchronized
    fun reorder(ids: List<String>) {
        val existing = list()
        require(
            ids.size == existing.size &&
                ids.toSet().size == ids.size &&
                ids.toSet() == existing.map { it.id }.toSet(),
        ) {
            "Reordered lists must contain every saved list exactly once"
        }
        if (ids != existing.map { it.id }) {
            val byId = existing.associateBy { it.id }
            save(ids.map { byId.getValue(it) })
        }
    }

    @Synchronized
    fun remove(id: String) {
        remove(setOf(id))
    }

    /** Commit the remaining index before deleting any selected rule files. */
    @Synchronized
    fun remove(ids: Set<String>) {
        if (ids.isEmpty()) {
            return
        }
        val existing = list()
        require(existing.map { it.id }.toSet().containsAll(ids)) {
            "Unknown filter list"
        }
        save(existing.filterNot { it.id in ids })
        ids.forEach { fileFor(it).delete() }
    }

    @Synchronized fun enabledTexts(): List<String> = enabledSources().map { it.text }

    @Synchronized
    fun enabledSources(): List<FilterSource> =
        list()
            .filter { it.enabled }
            .map { item ->
                val file = fileFor(item.id)
                if (!file.isFile || file.length() > MAX_LIST_BYTES) {
                    throw IOException(
                        "Filter list ${item.name} is missing or too large",
                    )
                }
                FilterSource(file.readText(Charsets.UTF_8), item.trusted)
            }

    /**
     * Inspect one saved list on IO without compiling or replacing the active engine.
     */
    @Synchronized
    fun info(id: String): FilterListInfo {
        val [item, file] = infoFile(id)
        val size = file.length()
        val counts = inspectFilterList(file.readText(Charsets.UTF_8), item.trusted)
        return FilterListInfo(
            item,
            size,
            counts.networkRules,
            counts.cosmeticRules,
            counts.unsupportedRules,
            counts.invalidRules,
            counts.scriptletRules,
            counts.skipReasons,
            counts.partialRules,
        )
    }

    /** Available before the rule scan; does not read or parse the file contents. */
    @Synchronized fun fileSizeBytes(id: String): Long = infoFile(id).second.length()

    private fun infoFile(id: String): Pair<ImportedFilterList, File> {
        val item =
            list().firstOrNull { it.id == id }
                ?: throw IllegalArgumentException("Unknown filter list")
        val file = fileFor(id)
        if (!file.isFile || file.length() > MAX_LIST_BYTES) {
            throw IOException("Filter list ${item.name} is missing or too large")
        }
        return item to file
    }

    private fun fileFor(id: String): File {
        require(UUID_PATTERN.matches(id)) { "Invalid list ID" }
        return File(directory, "$id.txt")
    }

    @WorkerThread
    private fun save(lists: List<ImportedFilterList>) {
        val array = JSONArray()
        lists.forEach { list ->
            val entry =
                JSONObject()
                    .put("id", list.id)
                    .put("name", list.name)
                    .put("enabled", list.enabled)
                    .put("type", list.type.name)
                    .put("trusted", list.trusted)
            list.sourceUrl?.let { entry.put("sourceUrl", it) }
            list.lastRefreshedAt?.let { entry.put("lastRefreshedAt", it) }
            array.put(entry)
        }
        // Wait for the durable edit before deleting a backup or removing files.
        // If it fails DataStore retains the old index and the caller restores the
        // files.
        runBlocking { preferences.edit { it[INDEX_KEY] = array.toString() } }
    }

    companion object {
        private val INDEX_KEY = stringPreferencesKey("imports")

        internal fun indexStore(context: Context): DataStore<Preferences> =
            context.applicationContext.preferencesStore(
                "content_blocking_lists",
                setOf(INDEX_KEY.name),
            )

        private const val MAX_NAME_LENGTH = 100
        internal const val MAX_INLINE_EDIT_BYTES = 128L * 1024
        private const val MAX_LISTS = 16
        internal const val MAX_LIST_MIB = 64L
        private const val MAX_TOTAL_MIB = 256L
        internal const val MAX_LIST_BYTES = MAX_LIST_MIB * 1024 * 1024
        private const val MAX_TOTAL_BYTES = MAX_TOTAL_MIB * 1024 * 1024
        private val UUID_PATTERN = Regex("[0-9a-fA-F-]{36}")

        private var instance: FilterListStore? = null

        // Settings and the loader must use the same monitor for rule files and
        // index writes within this application.
        @Synchronized
        fun get(context: Context): FilterListStore {
            val app = context.applicationContext
            val preferences = indexStore(app)
            val store = instance
            if (store != null && store.preferences === preferences) {
                return store
            }
            return FilterListStore(app, preferences = preferences).also {
                instance = it
            }
        }
    }
}
