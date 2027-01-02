package uk.nktnet.webviewkiosk.config

import android.content.Context
import android.os.Build
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import uk.nktnet.webviewkiosk.ui.components.setting.fields.SettingSave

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
        val template = $$"client-${APP_INSTANCE_ID}"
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
    @Config(sdk = [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.P])
    fun leftoverSystemXmlCannotRestoreAnUnregisteredEndpoint() = runBlocking {
        val legacy = app.getSharedPreferences("system_settings", 0)
        val endpoint =
            """{"pubKeySet":null,"url":"https://push.example/old","temporary":false,"redacted":false}"""
        legacy
            .edit()
            .putString("app_instance_id", "original")
            .putString("unifiedpush_endpoint", endpoint)
            .putString("intent_url", "")
            .putBoolean("show_legacy_local_file_links", false)
            .putBoolean("is_kiosk_control_panel_sticky", false)
            .putFloat("menu_offset_x", 10f)
            .putFloat("menu_offset_y", 20f)
            .putString("history_stack", "[]")
            .commit()
        app.prepareLegacyUpgrade()
        ManagedRestrictions.get(app).awaitReady()
        assertEquals(
            "https://push.example/old",
            SystemSettings(app).unifiedpushEndpoint?.url,
        )

        // A process can stop between the DataStore write and XML cleanup.
        // Retry cleanup even with a complete set of target keys.
        legacy.edit().putString("unifiedpush_endpoint", endpoint).commit()
        restart()
        assertEquals(setOf("history_stack"), legacy.all.keys)

        SystemSettings(app).unifiedpushEndpoint = null
        SettingsStores.get(app).system.awaitWrites()
        legacy
            .edit()
            .putString("app_instance_id", "stale")
            .putString("unifiedpush_endpoint", endpoint)
            .commit()
        restart()
        assertNull(SystemSettings(app).unifiedpushEndpoint)
        assertEquals("original", SystemSettings(app).appInstanceId)
        assertEquals(mapOf("history_stack" to "[]"), legacy.all)
    }

    @Test
    fun failedSystemEditsRevertWithoutReplayingALegacyLinkOnRecreation() =
        runBlocking {
            val system = SystemSettings(app)
            val link = "https://example.org/once"
            system.intentUrl = link
            system.setMenuOffset(12f, 42f)
            val store = SettingsStores.get(app).system
            store.awaitWrites()

            val file = app.preferencesDataStoreFile(SystemSettings.PREFS_NAME)
            val backup = file.resolveSibling("saved-system-settings")
            check(file.renameTo(backup))
            try {
                check(file.mkdir())
                val before = system.rollbacks.value
                system.showLegacyLocalFileLinks = true
                system.isKioskControlPanelSticky = true
                system.setMenuOffset(3f, 5f)
                store.awaitWrites()
                assertTrue(
                    runCatching { system.prepareLegacyBrowserLink() }
                        .exceptionOrNull() is IOException,
                )
                assertNull(system.takeLegacyBrowserLink())
                assertTrue(system.rollbacks.value > before)
                assertFalse(system.isKioskControlPanelSticky)
                assertFalse(system.showLegacyLocalFileLinks)
                assertEquals(12f, system.menuOffsetX, 0f)
                assertEquals(42f, system.menuOffsetY, 0f)
                assertEquals(link, system.intentUrl)
            } finally {
                check(file.delete())
                check(backup.renameTo(file))
            }

            system.prepareLegacyBrowserLink()
            // A replacement activity can take over after the durable clear.
            val recreated = SystemSettings(app)
            recreated.prepareLegacyBrowserLink()
            assertEquals(link, recreated.takeLegacyBrowserLink())
            assertNull(system.takeLegacyBrowserLink())
            restart()
            assertEquals("", SystemSettings(app).intentUrl)
        }

    @Test
    fun failedLegacyLinkClearCannotReplayAfterAProcessRestart() = runBlocking {
        val link = "https://example.org/once"
        val first = SystemSettings(app)
        first.intentUrl = link
        SettingsStores.get(app).system.awaitWrites()

        val file = app.preferencesDataStoreFile(SystemSettings.PREFS_NAME)
        val backup = file.resolveSibling("pending-link")
        check(file.renameTo(backup))
        try {
            check(file.mkdir())
            val failure = runCatching {
                first.prepareLegacyBrowserLink()
            }
                .exceptionOrNull()
            assertTrue(failure is IOException)
            assertNull(first.takeLegacyBrowserLink())
            assertEquals(link, first.intentUrl)
        } finally {
            check(file.delete())
            check(backup.renameTo(file))
        }

        restart()
        val next = SystemSettings(app)
        next.prepareLegacyBrowserLink()
        assertEquals(link, next.takeLegacyBrowserLink())
        restart()
        val last = SystemSettings(app)
        last.prepareLegacyBrowserLink()
        assertNull(last.takeLegacyBrowserLink())
    }

    @Test
    fun delayedRemovalOrRedactionCannotOverwriteANewerEndpoint() = runBlocking {
        val system = SystemSettings(app)
        val previous =
            UnifiedPushEndpoint(
                pubKeySet = null,
                url = "https://example.org/old",
                temporary = false,
                redacted = false,
            )
        val next = previous.copy(url = "https://example.org/new")
        val redacted = UnifiedPushEndpoint.createRedactEndpoint(false)
        assertTrue(system.saveEndpoint(next) { true })
        assertFalse(system.replaceEndpoint(previous, null))
        assertFalse(system.replaceEndpoint(previous, redacted))
        assertEquals(next, system.unifiedpushEndpoint)
        assertTrue(system.replaceEndpoint(next, redacted))
        restart()
        assertEquals(redacted, SystemSettings(app).unifiedpushEndpoint)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.P])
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
        app.prepareLegacyUpgrade()
        ManagedRestrictions.get(app).awaitReady()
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
    fun importPublishesOneCompleteEditAndDetachesObservers() = runBlocking {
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
        val lockOnLaunch =
            booleanPreferencesKey(UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH)
        assertEquals(false, app.savedUserSettings().valueOrNull(lockOnLaunch))
    }

    private class DelayedStore : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var failure: Exception? = null
        var updates = 0

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences {
            updates++
            started.complete(Unit)
            release.await()
            failure?.let {
                failure = null
                throw it
            }
            data.value = transform(data.value)
            return data.value
        }
    }

    @Test
    fun editorWaitsForDiskAndIgnoresDuplicateSubmissions() = runBlocking {
        val file = DelayedStore()
        val store = SettingsStore(file, this)
        store.load()
        val settings = UserSettings(app, store)
        val editor = SettingSave(store, this)
        val confirmed = CompletableDeferred<Unit>()
        editor.submit({ settings.homeUrl = "first" }) { confirmed.complete(Unit) }
        file.started.await()
        assertEquals("first", settings.homeUrl)
        assertTrue(editor.saving)
        assertFalse(confirmed.isCompleted)
        editor.submit({ settings.homeUrl = "duplicate" }) { error("duplicate") }
        file.release.complete(Unit)
        withTimeout(5.seconds) { confirmed.await() }
        assertFalse(editor.saving)
        val key = stringPreferencesKey(UserSettingsKeys.WebContent.HOME_URL)
        assertEquals("first", file.data.value.valueOrNull(key))
    }

    @Test
    fun rolledBackEditorSaveIsNotConfirmedAndCanBeRetried(): Unit = runBlocking {
        val file = DelayedStore()
        file.release.complete(Unit)
        val store = SettingsStore(file, this)
        store.load()
        val settings = UserSettings(app, store)
        val original = settings.homeUrl
        file.failure = IOException("disk full")
        assertFalse(store.saveEdit { settings.homeUrl = "new" })
        assertEquals(original, settings.homeUrl)
        assertTrue(store.saveEdit { settings.homeUrl = "retry" })
        assertEquals("retry", settings.homeUrl)
        assertEquals(store.snapshot, file.data.value)
    }

    @Test
    fun leavingTheEditorDoesNotCancelAnAcceptedEdit(): Unit = runBlocking {
        val file = DelayedStore()
        val store = SettingsStore(file, this)
        store.load()
        val settings = UserSettings(app, store)
        val edit = async { store.saveEdit { settings.homeUrl = "saved" } }
        file.started.await()
        edit.cancel()
        file.release.complete(Unit)
        store.awaitWrites()
        assertTrue(edit.isCancelled)
        assertEquals("saved", settings.homeUrl)
        assertEquals(store.snapshot, file.data.value)
    }

    @Test
    fun damagedSettingsAreReportedWithoutOpeningTheKioskOrErasingData() =
        runBlocking {
            ManagedRestrictions.closeForTest(app)
            SettingsStores.closeForTest(app)
            val file = app.preferencesDataStoreFile(UserSettingsKeys.PREFS_NAME)
            file.parentFile!!.mkdirs()
            val invalid = byteArrayOf(0x0a, 0x10, 0x01)
            file.writeBytes(invalid)
            val stores = SettingsStores.get(app)
            val result = runCatching { stores.load() }
            assertTrue(result.exceptionOrNull() is CorruptionException)
            assertEquals(
                SettingsStores.LoadFailure.CORRUPT,
                stores.loadFailure.value,
            )
            assertTrue(runCatching { stores.user.snapshot }.isFailure)
            assertTrue(file.readBytes().contentEquals(invalid))
        }

    @Test
    fun failedMqttDisableDoesNotNotifyTheServiceAndCanRetry() = runBlocking {
        val file = DelayedStore()
        file.release.complete(Unit)
        val store = SettingsStore(file, this)
        store.load()
        val settings = UserSettings(app, store)
        val key = booleanPreferencesKey(UserSettingsKeys.Mqtt.ENABLED)
        settings.mqttEnabled = true
        store.awaitWrites()
        var notifications = 0
        settings
            .observeChanges(key) { notifications++ }
            .use {
                file.failure = IOException("out of space")
                val result = runCatching {
                    settings.commitSetting(key, false) { true }
                }
                assertTrue(result.exceptionOrNull() is IOException)
                assertTrue(settings.mqttEnabled)
                assertEquals(0, notifications)
                assertTrue(settings.commitSetting(key, false) { true })
                assertFalse(settings.mqttEnabled)
                assertEquals(1, notifications)
            }
    }

    @Test
    fun queuedSaveCannotOverwriteANewerPasswordAndIsPrivateUntilSaved() =
        runBlocking {
            val file = DelayedStore()
            val store = SettingsStore(file, this)
            store.load()
            val settings = UserSettings(app, store)
            val key =
                stringPreferencesKey(UserSettingsKeys.Device.CUSTOM_AUTH_PASSWORD)
            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    settings.commitSetting(key, "first") { true }
                }
            file.started.await()
            val second =
                async(start = CoroutineStart.UNDISPATCHED) {
                    settings.commitSetting(key, "second") { true }
                }
            assertEquals("", settings.customAuthPassword)
            file.release.complete(Unit)
            assertTrue(first.await())
            assertFalse(second.await())
            assertEquals("first", settings.customAuthPassword)
            assertEquals("first", file.data.value.valueOrNull(key))
        }

    @Test
    fun failedImportIsNeverVisibleAndDoesNotUndoLaterEdits() = runBlocking {
        val file = DelayedStore()
        val store = SettingsStore(file, this)
        store.load()
        val settings = UserSettings(app, store)
        val key = UserSettingsKeys.WebContent.HOME_URL
        val original = settings.homeUrl
        var notifications = 0
        val json = JSONObject().put(key, "imported").toString()
        settings
            .observeChanges(stringPreferencesKey(key)) { notifications++ }
            .use {
                file.failure = IOException("out of space")
                val result = async { runCatching { settings.importJson(json) } }
                file.started.await()
                assertEquals(original, settings.homeUrl)
                settings.lockOnLaunch = true
                file.release.complete(Unit)
                assertTrue(result.await().exceptionOrNull() is IOException)
                store.awaitWrites()
                assertEquals(0, notifications)
                assertEquals(original, settings.homeUrl)
                assertTrue(settings.lockOnLaunch)
                assertEquals(store.snapshot, file.data.value)
                assertTrue(settings.importJson(json))
                assertEquals("imported", settings.homeUrl)
                assertEquals(1, notifications)
            }
    }

    @Test
    fun overlappingImportHonoursLaterLocalChoicesAndRechecksQueuedApproval(): Unit =
        runBlocking {
            val file = DelayedStore()
            val store = SettingsStore(file, this)
            store.load()
            val settings = UserSettings(app, store)
            settings.homeUrl = "local"
            val json =
                JSONObject()
                    .put(UserSettingsKeys.WebContent.HOME_URL, "remote")
                    .put(UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH, true)
            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    settings.importJson(json.toString())
                }
            file.started.await()
            assertFalse(settings.lockOnLaunch)
            var approved = true
            val second =
                async(start = CoroutineStart.UNDISPATCHED) {
                    settings.importJson(json.toString()) { approved }
                }
            approved = false
            // Re-selecting the visible value is still an edit to the pending import.
            settings.homeUrl = "local"
            settings.brightness = 65
            file.release.complete(Unit)
            assertTrue(first.await())
            assertFalse(second.await())
            store.awaitWrites()
            assertEquals("local", settings.homeUrl)
            assertEquals(65, settings.brightness)
            assertTrue(settings.lockOnLaunch)
            assertEquals(store.snapshot, file.data.value)
        }

    @Test
    fun partialImportWritesOnlySuppliedKeysAndSkipsUnchangedValues() = runBlocking {
        val file = DelayedStore()
        file.release.complete(Unit)
        val store = SettingsStore(file, this)
        store.load()
        val settings = UserSettings(app, store)
        val json =
            JSONObject()
                .put(UserSettingsKeys.WebContent.HOME_URL, "example")
                .put(UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH, true)
                .toString()
        assertTrue(settings.importJson("{}"))
        assertEquals(0, file.updates)
        assertTrue(settings.importJson(json))
        assertTrue(settings.importJson(json))
        assertEquals(1, file.updates)
        assertEquals(2, file.data.value.asMap().size)
    }

    @Test
    fun aBurstWhileStorageIsBusySavesOnlyTheFirstAndLastSnapshot(): Unit =
        runBlocking {
            val file = DelayedStore()
            val store = SettingsStore(file, this)
            store.load()
            val settings = UserSettings(app, store)
            settings.brightness = 0
            file.started.await()
            for (value in 1..100) {
                settings.brightness = value
                assertEquals(value, settings.brightness)
            }
            file.release.complete(Unit)
            store.awaitWrites()
            assertEquals(2, file.updates)
            assertEquals(store.snapshot, file.data.value)
        }

    @Test
    fun cancelledStorageOperationDoesNotStrandSubsequentSaves() = runBlocking {
        val file = DelayedStore()
        file.release.complete(Unit)
        val store = SettingsStore(file, this)
        store.load()
        val key = stringPreferencesKey("value")
        file.failure = CancellationException("write cancelled")
        store.edit { it[key] = "first" }
        store.awaitWrites()
        assertEquals(1L, store.rollbacks.value)
        assertNull(store.snapshot[key])
        store.edit { it[key] = "retry" }
        store.awaitWrites()
        assertEquals("retry", file.data.value.valueOrNull(key))

        file.failure = CancellationException("commit cancelled")
        val result = runCatching { store.commit { it[key] = "second" } }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals("retry", store.snapshot.valueOrNull(key))
        assertTrue(store.commit { it[key] = "saved" })
        assertEquals("saved", file.data.value.valueOrNull(key))
    }

    @Test
    fun cancelledCallerCannotStartACommit() = runBlocking {
        val file = DelayedStore()
        file.release.complete(Unit)
        val store = SettingsStore(file, this)
        store.load()
        val key = stringPreferencesKey("value")
        val cancelled =
            async(start = CoroutineStart.UNDISPATCHED) {
                cancel()
                store.commit { it[key] = "should not be saved" }
            }
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertEquals(0, file.updates)
        assertNull(store.snapshot[key])
    }

    @Test
    fun callerCancellationDoesNotInterruptAnAcceptedCommit(): Unit = runBlocking {
        val file = DelayedStore()
        val store = SettingsStore(file, this)
        store.load()
        val key = stringPreferencesKey("value")
        val accepted = async { store.commit { it[key] = "accepted" } }
        file.started.await()
        accepted.cancel()
        file.release.complete(Unit)
        accepted.join()
        assertEquals("accepted", store.snapshot.valueOrNull(key))
        assertEquals(file.data.value, store.snapshot)
    }

    @Test
    fun failedWritesRevertOnlyWhenNoNewerEditIsPending() = runBlocking {
        val file = DelayedStore()
        file.failure = IOException("write failed")
        val store = SettingsStore(file, this)
        store.load()
        val settings = UserSettings(app, store = store)
        settings.homeUrl = "one"
        file.started.await()
        settings.homeUrl = "two"
        settings.lockOnLaunch = true
        file.release.complete(Unit)
        store.awaitWrites()
        val homeUrl = stringPreferencesKey(UserSettingsKeys.WebContent.HOME_URL)
        assertEquals("two", file.data.value.valueOrNull(homeUrl))
        assertTrue(settings.lockOnLaunch)
        assertEquals(0L, store.rollbacks.value)
        file.failure = IllegalStateException("storage unavailable")
        settings.homeUrl = "three"
        store.awaitWrites()
        assertEquals("two", settings.homeUrl)
        assertEquals(1L, store.rollbacks.value)
        settings.homeUrl = "four"
        store.awaitWrites()
        assertEquals("four", file.data.value.valueOrNull(homeUrl))
    }
}
