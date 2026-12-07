package uk.nktnet.webviewkiosk.data.permissions

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.util.Log
import kotlinx.serialization.json.Json
import uk.nktnet.webviewkiosk.data.LegacyImport
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase

internal class SitePermissionStorage(private val database: WebviewKioskDatabase) {
    private val dao = database.sitePermissionDao()
    private val imports = database.legacyImportDao()

    // KTX edit discards the commit result needed to detect failed legacy cleanup.
    @SuppressLint("UseKtx")
    fun initialise(prefs: SharedPreferences) {
        database.runInTransaction {
            if (!imports.imported(LEGACY_KEY)) {
                val raw = prefs.getString(LEGACY_KEY, null)
                if (raw != null) {
                    // Malformed preferences abort the transaction and remain
                    // available for recovery.
                    val grants = Json.decodeFromString<Map<String, Set<String>>>(raw)
                    grants.forEach { (origin, resources) ->
                        dao.insert(resources.map { SitePermissionRow(origin, it) })
                    }
                }
                imports.markImported(LegacyImport(LEGACY_KEY))
            }
        }
        // The marker prevents stale preferences from restoring revoked grants after
        // a crash.
        if (
            prefs.contains(LEGACY_KEY) && !prefs.edit().remove(LEGACY_KEY).commit()
        ) {
            Log.w("SitePermissionStorage", "Legacy site permissions cleanup failed")
        }
    }

    fun resources(origin: String): Set<String> = dao.resources(origin).toSet()

    fun all(): Map<String, Set<String>> =
        dao.all().groupBy({ it.origin }, { it.resource }).mapValues {
            it.value.toSet()
        }

    fun grant(origin: String, resources: Set<String>) {
        dao.insert(resources.map { SitePermissionRow(origin, it) })
    }

    fun revoke(origin: String, resources: Set<String>) {
        database.runInTransaction {
            resources.forEach { dao.delete(origin, it) }
        }
    }

    fun revokeAll(origin: String) = dao.deleteOrigin(origin)

    private companion object {
        const val LEGACY_KEY = "site_permissions"
    }
}
