package uk.nktnet.webviewkiosk.config

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.util.UUID
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import uk.nktnet.webviewkiosk.config.unifiedpush.UnifiedPushEndpoint
import uk.nktnet.webviewkiosk.data.history.HistoryRepository
import uk.nktnet.webviewkiosk.data.mutualtls.MutualTlsAliasRepository
import uk.nktnet.webviewkiosk.data.permissions.SitePermissionRepository

@Serializable
data class HistoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val visitedAt: Long = System.currentTimeMillis(),
)

class SystemSettings(val context: Context) {
    private val stores = SettingsStores.get(context)
    private val store = stores.system

    internal val rollbacks
        get() = store.rollbacks

    var menuOffsetX: Float
        get() = store.snapshot.valueOrNull(MENU_OFFSET_X) ?: -1f
        set(value) = store.edit { it[MENU_OFFSET_X] = value }

    var menuOffsetY: Float
        get() = store.snapshot.valueOrNull(MENU_OFFSET_Y) ?: -1f
        set(value) = store.edit { it[MENU_OFFSET_Y] = value }

    fun setMenuOffset(x: Float, y: Float) {
        store.edit {
            it[MENU_OFFSET_X] = x
            it[MENU_OFFSET_Y] = y
        }
    }

    internal val history by lazy { HistoryRepository.get(context) }

    val currentUrl
        get() = history.state.value.currentUrl

    var isKioskControlPanelSticky: Boolean
        get() = store.snapshot.valueOrNull(IS_KIOSK_CONTROL_PANEL_STICKY) ?: false
        set(value) = store.edit { it[IS_KIOSK_CONTROL_PANEL_STICKY] = value }

    var showLegacyLocalFileLinks: Boolean
        get() = store.snapshot.valueOrNull(SHOW_LEGACY_LOCAL_FILE_LINKS) ?: false
        set(value) = store.edit { it[SHOW_LEGACY_LOCAL_FILE_LINKS] = value }

    val appInstanceId: String
        get() = checkNotNull(store.snapshot[APP_INSTANCE_ID])

    internal val sitePermissions by lazy { SitePermissionRepository.get(context) }

    internal val mutualTlsAliases by lazy { MutualTlsAliasRepository.get(context) }

    var intentUrl: String
        get() = store.snapshot.valueOrNull(INTENT_URL).orEmpty()
        set(value) = store.edit { it[INTENT_URL] = value }

    // Do not open an old link until its removal survives a process restart.
    internal suspend fun prepareLegacyBrowserLink() {
        // A waiting activity can resume as soon as commit releases its writer.
        // Serialize the entire handoff so it cannot see an empty URL before
        // the previous activity has made the cleared link available.
        stores.browserLinkPreparation.withLock {
            val pending = intentUrl.takeIf { it.isNotEmpty() } ?: return
            val cleared =
                store.commit(approved = { intentUrl == pending }) {
                    it -= INTENT_URL
                }
            if (cleared) {
                stores.clearedBrowserLink.set(pending)
            }
        }
    }

    internal fun takeLegacyBrowserLink(): String? =
        stores.clearedBrowserLink.getAndSet(null)

    var unifiedpushEndpoint: UnifiedPushEndpoint?
        get() {
            val json =
                store.snapshot.valueOrNull<String>(UNIFIEDPUSH_ENDPOINT)
                    ?: return null
            return try {
                Json.decodeFromString(UnifiedPushEndpoint.serializer(), json)
            } catch (e: IllegalArgumentException) {
                Log.e(
                    javaClass.simpleName,
                    "Failed to decode unifiedpush endpoint",
                    e,
                )
                store.edit {
                    if (it.valueOrNull(UNIFIEDPUSH_ENDPOINT) == json) {
                        it -= UNIFIEDPUSH_ENDPOINT
                    }
                }
                null
            }
        }
        set(value) {
            store.edit { it.setEndpoint(value) }
        }

    private fun MutablePreferences.setEndpoint(value: UnifiedPushEndpoint?) {
        if (value == null) {
            this -= UNIFIEDPUSH_ENDPOINT
        } else {
            this[UNIFIEDPUSH_ENDPOINT] =
                Json.encodeToString(UnifiedPushEndpoint.serializer(), value)
        }
    }

    internal suspend fun saveEndpoint(
        endpoint: UnifiedPushEndpoint?,
        approved: () -> Boolean,
    ): Boolean = store.commit(approved) { it.setEndpoint(endpoint) }

    // A late poll or confirmation must not delete a newer registration.
    internal suspend fun replaceEndpoint(
        expected: UnifiedPushEndpoint,
        replacement: UnifiedPushEndpoint?,
        preflight: suspend () -> Boolean = { true },
    ): Boolean =
        store.commit(
            approved = { unifiedpushEndpoint == expected },
            preflight = preflight,
        ) {
            it.setEndpoint(replacement)
        }

    var urlBeforeNavigation by mutableStateOf("")
    var urlBeingHandled by mutableStateOf("")

    companion object {
        internal const val PREFS_NAME = "system_settings"
        private val MENU_OFFSET_X = floatPreferencesKey("menu_offset_x")
        private val MENU_OFFSET_Y = floatPreferencesKey("menu_offset_y")
        private val IS_KIOSK_CONTROL_PANEL_STICKY =
            booleanPreferencesKey("is_kiosk_control_panel_sticky")
        private val SHOW_LEGACY_LOCAL_FILE_LINKS =
            booleanPreferencesKey("show_legacy_local_file_links")
        private val APP_INSTANCE_ID = stringPreferencesKey("app_instance_id")
        private val INTENT_URL = stringPreferencesKey("intent_url")
        private val UNIFIEDPUSH_ENDPOINT =
            stringPreferencesKey("unifiedpush_endpoint")

        internal fun hasPersistedIdentity(values: Preferences) =
            !values.valueOrNull(APP_INSTANCE_ID).isNullOrEmpty()

        // Persist a new identity before MQTT or UnifiedPush can advertise it.
        internal fun ensureInstanceId(values: MutablePreferences) {
            if (!hasPersistedIdentity(values)) {
                values[APP_INSTANCE_ID] = UUID.randomUUID().toString()
            }
        }

        // Room imports history, site permissions and client certificate aliases
        // separately from the same legacy file.
        internal val legacyKeys =
            setOf(
                MENU_OFFSET_X.name,
                MENU_OFFSET_Y.name,
                IS_KIOSK_CONTROL_PANEL_STICKY.name,
                SHOW_LEGACY_LOCAL_FILE_LINKS.name,
                APP_INSTANCE_ID.name,
                INTENT_URL.name,
                UNIFIEDPUSH_ENDPOINT.name,
            )
    }

    fun clearHistory() = history.clearAll()
}
