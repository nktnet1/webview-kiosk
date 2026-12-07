package uk.nktnet.webviewkiosk.data.mutualtls

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.util.Log
import kotlinx.serialization.json.Json
import uk.nktnet.webviewkiosk.data.LegacyImport
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase

internal class MutualTlsAliasStorage(private val database: WebviewKioskDatabase) {
    private val dao = database.mutualTlsAliasDao()
    private val imports = database.legacyImportDao()

    // Check commit's result rather than using the KTX edit function, which discards
    // it.
    @SuppressLint("UseKtx")
    fun initialise(prefs: SharedPreferences) {
        database.runInTransaction {
            if (!imports.imported(LEGACY_KEY)) {
                prefs.getString(LEGACY_KEY, null)?.let { raw ->
                    // Do not discard malformed legacy data or partially import it.
                    Json.decodeFromString<Map<String, String>>(raw).forEach {
                        (site, alias) ->
                        dao.put(MutualTlsAliasRow(site, alias))
                    }
                }
                imports.markImported(LegacyImport(LEGACY_KEY))
            }
        }
        if (
            prefs.contains(LEGACY_KEY) && !prefs.edit().remove(LEGACY_KEY).commit()
        ) {
            Log.w("MutualTlsAliasStorage", "Legacy certificate alias cleanup failed")
        }
    }

    fun alias(siteKey: String): String? = dao.alias(siteKey)

    fun remember(siteKey: String, alias: String) =
        dao.put(MutualTlsAliasRow(siteKey, alias))

    fun forget(siteKey: String, alias: String) = dao.deleteIfMatching(siteKey, alias)

    fun clear() = dao.clear()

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
