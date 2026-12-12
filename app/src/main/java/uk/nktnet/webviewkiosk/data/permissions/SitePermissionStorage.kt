package uk.nktnet.webviewkiosk.data.permissions

import android.content.SharedPreferences
import kotlinx.serialization.json.Json
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.data.decodeLegacyPreference
import uk.nktnet.webviewkiosk.data.importLegacyPreference

internal class SitePermissionStorage(private val database: WebviewKioskDatabase) {
    private val dao = database.sitePermissionDao()

    fun initialise(prefs: SharedPreferences) {
        database.importLegacyPreference(prefs, LEGACY_KEY) {
            val grants = decodeLegacyPreference {
                prefs.getString(LEGACY_KEY, null)?.let { raw ->
                    Json.decodeFromString<Map<String, Set<String>>>(raw)
                }
            }
            grants.orEmpty().forEach { [origin, resources] ->
                dao.insert(resources.map { SitePermissionRow(origin, it) })
            }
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
