package uk.nktnet.webviewkiosk.data.mutualtls

import android.content.SharedPreferences
import kotlinx.serialization.json.Json
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.data.decodeLegacyPreference
import uk.nktnet.webviewkiosk.data.importLegacyPreference
import uk.nktnet.webviewkiosk.data.isLegacyPreferenceUnreadable
import uk.nktnet.webviewkiosk.data.removeLegacyPreference

internal class MutualTlsAliasStorage(private val database: WebviewKioskDatabase) {
    private val dao = database.mutualTlsAliasDao()

    fun initialise(prefs: SharedPreferences) {
        database.importLegacyPreference(prefs, LEGACY_KEY) {
            val aliases = decodeLegacyPreference {
                prefs.getString(LEGACY_KEY, null)?.let { raw ->
                    Json.decodeFromString<Map<String, String>>(raw)
                }
            }
            aliases.orEmpty().forEach { (site, alias) ->
                dao.put(MutualTlsAliasRow(site, alias))
            }
        }
    }

    fun alias(siteKey: String): String? = dao.alias(siteKey)

    fun remember(siteKey: String, alias: String) =
        dao.put(MutualTlsAliasRow(siteKey, alias))

    fun forget(siteKey: String, alias: String) = dao.deleteIfMatching(siteKey, alias)

    fun clear() = dao.clear()

    fun clearLegacy(prefs: SharedPreferences): Boolean =
        if (
            prefs.contains(LEGACY_KEY) ||
                database.isLegacyPreferenceUnreadable(LEGACY_KEY)
        ) {
            removeLegacyPreference(prefs, LEGACY_KEY)
        } else {
            true
        }

    fun retain(activeSites: Set<String>) {
        database.runInTransaction {
            if (activeSites.isEmpty()) {
                dao.clear()
            } else {
                // Do not depend on SQLite's bind-variable limit for large rule sets.
                dao.siteKeys().filterNot(activeSites::contains).forEach(dao::delete)
            }
        }
    }

    private companion object {
        const val LEGACY_KEY = "mutual_tls_aliases"
    }
}
