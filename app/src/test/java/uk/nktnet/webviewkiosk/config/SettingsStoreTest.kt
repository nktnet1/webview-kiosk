package uk.nktnet.webviewkiosk.config

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.nktnet.webviewkiosk.config.option.ResetActionOption
import uk.nktnet.webviewkiosk.config.option.ThemeOption
import uk.nktnet.webviewkiosk.config.unifiedpush.UnifiedPushEndpoint

@RunWith(RobolectricTestRunner::class)
class SettingsStoreTest {
    private val app: Context
        get() = RuntimeEnvironment.getApplication()

    private suspend fun restart() {
        ManagedRestrictions.closeForTest(app)
        SettingsStores.closeForTest(app)
        ManagedRestrictions.get(app).awaitReady()
    }

    @Test
    @Config(
        sdk =
            [
                Build.VERSION_CODES.LOLLIPOP,
                Build.VERSION_CODES.M,
                Build.VERSION_CODES.P,
            ],
    )
    fun upgradePreservesTypedValuesTemplatesAndPendingRoomImports() = runBlocking {
        val user = app.getSharedPreferences("user_settings", 0)
        val system = app.getSharedPreferences("system_settings", 0)
        val template = "client-\${APP_INSTANCE_ID}"
        user
            .edit()
            .putString("mqtt.connection.client_id", template)
            .putString("appearance.theme", "DARK")
            .putString(
                "web_lifecycle.reset_actions",
                """["CACHE","HISTORY","CACHE"]""",
            )
            .putBoolean("web_lifecycle.lock_on_launch", true)
            .putInt("device.brightness", -1)
            .commit()
        system
            .edit()
            .putString("app_instance_id", "original")
            .putBoolean("show_legacy_local_file_links", true)
            .putBoolean("is_kiosk_control_panel_sticky", true)
            .putFloat("menu_offset_x", 10.5f)
            .putFloat("menu_offset_y", 12f)
            .putString("site_permissions", "{}")
            .putString("mutual_tls_aliases", "{}")
            .putString("history_stack", "[]")
            .putInt("history_index", 0)
            .commit()
        app.prepareLegacyUpgrade()
        ManagedRestrictions.get(app).awaitReady()

        val settings = UserSettings(app)
        val storage = SystemSettings(app)
        assertEquals("client-original", settings.mqttClientId)
        assertEquals(template, settings.raw().mqttClientId)
        assertEquals(ThemeOption.DARK, settings.theme)
        assertTrue(settings.lockOnLaunch)
        assertEquals(-1, settings.brightness)
        assertEquals(
            listOf(ResetActionOption.CACHE, ResetActionOption.HISTORY),
            settings.resetActions,
        )
        assertEquals(10.5f, storage.menuOffsetX)
        assertEquals(12f, storage.menuOffsetY)
        assertTrue(storage.showLegacyLocalFileLinks)
        assertTrue(storage.isKioskControlPanelSticky)
        assertTrue(user.all.isEmpty())
        assertEquals(
            setOf(
                "site_permissions",
                "mutual_tls_aliases",
                "history_stack",
                "history_index",
            ),
            system.all.keys,
        )

        settings.theme = ThemeOption.LIGHT
        settings.brightness = 45
        storage.setMenuOffset(23.25f, 55f)
        storage.unifiedpushEndpoint = UnifiedPushEndpoint.createRedactEndpoint(false)
        storage.unifiedpushEndpoint = null
        restart()
        assertEquals(ThemeOption.LIGHT, UserSettings(app).theme)
        assertEquals(45, UserSettings(app).brightness)
        assertEquals("original", SystemSettings(app).appInstanceId)
        assertEquals(23.25f, SystemSettings(app).menuOffsetX)
        assertEquals(55f, SystemSettings(app).menuOffsetY)
        assertNull(SystemSettings(app).unifiedpushEndpoint)
        assertFalse(system.contains("menu_offset_x"))
        assertTrue(user.all.isEmpty())
    }

    @Test
    fun malformedLegacyValuesUseDefaultsWithoutLosingOtherSettings() = runBlocking {
        app.getSharedPreferences("user_settings", 0)
            .edit()
            .putString("device.brightness", "invalid")
            .putBoolean("web_content.home_url", false)
            .putString("web_lifecycle.reset_actions", "invalid")
            .putString("device.custom_auth_password", "saved")
            .commit()
        app.getSharedPreferences("system_settings", 0)
            .edit()
            .putString("unifiedpush_endpoint", "{")
            .commit()
        restart()
        val settings = UserSettings(app)
        assertEquals(-1, settings.brightness)
        assertEquals(Constants.WEBSITE_URL, settings.homeUrl)
        assertEquals(ResetActionOption.defaults(), settings.resetActions)
        assertEquals("saved", settings.customAuthPassword)
        assertNull(SystemSettings(app).unifiedpushEndpoint)
        assertFalse(
            stringPreferencesKey("unifiedpush_endpoint") in
                SettingsStores.get(app).system.snapshot,
        )
        settings.brightness = 130
        assertEquals(100, settings.brightness)
    }

    @Test
    fun concurrentCallersShareOnePersistentInstanceId() = runBlocking {
        val ids =
            List(32) {
                    async(Dispatchers.Default) { SystemSettings(app).appInstanceId }
                }
                .awaitAll()
                .distinct()
        assertEquals(1, ids.size)
        restart()
        assertEquals(ids.single(), SystemSettings(app).appInstanceId)
    }

    @Test
    fun importPublishesOneCompleteEditAndDetachesObservers() {
        val settings = UserSettings(app)
        val observed = mutableListOf<Pair<String, Boolean>>()
        val json =
            JSONObject()
                .put(UserSettingsKeys.WebContent.HOME_URL, "https://example.org")
                .put(UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH, true)
        settings
            .observeChanges {
                observed.add(settings.homeUrl to settings.lockOnLaunch)
            }
            .use {
                assertTrue(UserSettings(app).importJson(json.toString()))
                assertFalse(settings.importJson("invalid"))
            }
        settings.lockOnLaunch = false
        assertEquals(listOf("https://example.org" to true), observed)
        assertEquals(
            false,
            app.savedUserSettings()[
                    booleanPreferencesKey(
                        UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH,
                    )],
        )
    }

    @Test
    fun failedWritesRevertOnlyWhenNoNewerEditIsPending() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val file =
            object : DataStore<Preferences> {
                override val data = MutableStateFlow(emptyPreferences())
                var fail = true

                override suspend fun updateData(
                    transform: suspend (t: Preferences) -> Preferences,
                ): Preferences {
                    if (fail) {
                        started.complete(Unit)
                        release.await()
                        fail = false
                        throw IOException("write failed")
                    }
                    data.value = transform(data.value)
                    return data.value
                }
            }
        val store = SettingsStore(file, this)
        store.load()
        val settings = UserSettings(app, store = store)
        settings.homeUrl = "one"
        started.await()
        settings.homeUrl = "two"
        settings.lockOnLaunch = true
        release.complete(Unit)
        store.awaitWrites()
        assertEquals(
            "two",
            file.data.value[
                    stringPreferencesKey(UserSettingsKeys.WebContent.HOME_URL)],
        )
        assertTrue(settings.lockOnLaunch)
        file.fail = true
        settings.homeUrl = "three"
        store.awaitWrites()
        assertEquals("two", settings.homeUrl)
        settings.homeUrl = "four"
        store.awaitWrites()
        assertEquals(
            "four",
            file.data.value[
                    stringPreferencesKey(UserSettingsKeys.WebContent.HOME_URL)],
        )
    }
}
