package uk.nktnet.webviewkiosk.managers

import android.app.ActivityManager
import android.content.Context
import android.content.RestrictionsManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.datastore.preferences.preferencesDataStoreFile
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.INSTANCE_DEFAULT
import org.unifiedpush.android.connector.data.PublicKeySet
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import uk.nktnet.webviewkiosk.config.BlockingRestrictionsShadow
import uk.nktnet.webviewkiosk.config.HistoryEntry
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.SettingsStores
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.historyIndex
import uk.nktnet.webviewkiosk.config.historyStack
import uk.nktnet.webviewkiosk.config.option.SettingsAuthRequirementOption
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundClearHistoryCommand
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundCommandMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundGoBackCommand
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundSettingsMessage
import uk.nktnet.webviewkiosk.config.unifiedpush.UnifiedPushEndpoint
import uk.nktnet.webviewkiosk.config.unifiedpush.UnifiedPushPublicKeySet
import uk.nktnet.webviewkiosk.handlers.normaliseActivityName
import uk.nktnet.webviewkiosk.managers.RemoteMessageManager.RemoteMessage
import uk.nktnet.webviewkiosk.managers.RemoteMessageManager.RemoteMessage.Source
import uk.nktnet.webviewkiosk.services.MqttWebSettingsShadow
import uk.nktnet.webviewkiosk.states.RacingLockTaskActivityManager
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartup
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartupGate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
@LooperMode(LooperMode.Mode.PAUSED)
class UnifiedPushManagerTest {
    private lateinit var context: Context
    private lateinit var settings: SystemSettings
    private lateinit var userSettings: UserSettings
    private val initialHome = "https://example.com/original"
    private val updatedHome = "https://example.com/updated"
    private val currentInstance = "current-registration"
    private val initialEndpoint =
        UnifiedPushEndpoint(
            UnifiedPushPublicKeySet("saved-auth", "saved-key"),
            "https://push.example.com/current",
            temporary = false,
            redacted = false,
        )

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        settings = SystemSettings(context)
        userSettings = UserSettings(context)
        userSettings.unifiedPushEnabled = true
        userSettings.unifiedPushInstance = currentInstance
        userSettings.unifiedPushProcessUnencryptedMessages = false
        userSettings.unifiedPushStoreEndpointCredentials = true
        userSettings.mqttUsername = "operator"
        userSettings.homeUrl = initialHome
        settings.unifiedpushEndpoint = initialEndpoint
        seedHistory()
        UnifiedPushManager.clearLogs()
    }

    @After
    fun tearDown() {
        dispatchCommands {}
        runBlocking {
            val marker = "settings-drain-" + UUID.randomUUID()
            val collector =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    RemoteMessageManager.settingsAppliedFlow.first {
                        it.message.messageId == marker
                    }
                }
            try {
                RemoteMessageManager.emitSettingsApplied(
                    InboundSettingsMessage(messageId = marker),
                    Source.UNIFIEDPUSH,
                )
                withTimeout(5.seconds) { collector.join() }
            } finally {
                collector.cancel()
            }
        }
        ToastManager.cancel()
    }

    @Test
    fun debugHistoryBoundsTagsAndMessagesBeforePublishingSnapshots() {
        val limit = DebugLogBuffer.MAX_MESSAGE_CHARS
        val exact = "x".repeat(limit)
        UnifiedPushManager.addDebugLog("normal", exact)
        assertEquals(exact, UnifiedPushManager.debugLogs.value.single().message)

        val tooLong = "x".repeat(limit - 2) + "😀end"
        repeat(100) {
            UnifiedPushManager.addDebugLog("$it".padEnd(200, 'a'), tooLong)
        }
        val snapshot = UnifiedPushManager.debugLogHistory
        assertEquals(7, snapshot.size)
        assertTrue(snapshot.first().tag.startsWith("93"))
        assertTrue(snapshot.last().tag.startsWith("99"))
        for ([_, tag, message] in snapshot) {
            assertEquals(128, tag.length)
            assertTrue(tag.endsWith("…"))
            assertEquals("x".repeat(limit - 2) + "…", message)
        }
        UnifiedPushManager.clearLogs()
        assertTrue(UnifiedPushManager.debugLogs.value.isEmpty())
    }

    @Test
    fun disabledPushCannotExecuteCommands() {
        userSettings.unifiedPushEnabled = false
        val observed = dispatchCommands { send(commandPayload()) }

        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
    }

    @Test
    fun currentEncryptedCommandExecutesWithoutAnActivityOrMqttHost() {
        val observed = dispatchCommands { send(commandPayload()) }

        assertEquals(1, observed.size)
        assertTrue(observed.single().message is InboundClearHistoryCommand)
        assertEquals(Source.UNIFIEDPUSH, observed.single().source)
        assertEquals(listOf("second"), settings.historyStack.map { it.id })
        assertEquals(0, settings.historyIndex)
    }

    @Test
    fun launchPackageStillAcceptsBareAndRelativeActivityNames() {
        val id = "example.application"
        assertNull(normaliseActivityName(id, " "))
        assertEquals("$id.Main", normaliseActivityName(id, "Main"))
        assertEquals("$id.ui.Main", normaliseActivityName(id, ".ui.Main"))
        assertEquals("$id.Main", normaliseActivityName(id, "$id.Main"))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU])
    fun launchPackagePreservesAnExplicitActivityOutsideTheApplicationId() {
        val app = RuntimeEnvironment.getApplication()
        val launcher =
            requireNotNull(
                app.packageManager
                    .getLaunchIntentForPackage(app.packageName)
                    ?.component,
            )
        // The debug application ID has a suffix that is absent from the class name.
        assertFalse(launcher.className.startsWith(app.packageName + "."))
        dispatchCommands { send(launchPayload(launcher.className)) }
        assertEquals(launcher, shadowOf(app).nextStartedActivity?.component)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows =
            [
                RacingLockTaskActivityManager::class,
                BlockingRestrictionsShadow::class,
            ],
    )
    fun launchPackageSurvivesUnchangedRefreshDuringLockModeLookup() {
        checkLaunchDuringRefresh(disable = false)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows =
            [
                RacingLockTaskActivityManager::class,
                BlockingRestrictionsShadow::class,
            ],
    )
    fun launchPackageRejectsDisablementDuringLockModeLookup() {
        checkLaunchDuringRefresh(disable = true)
    }

    private fun checkLaunchDuringRefresh(disable: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        val manager =
            app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val shadow = Shadow.extract<RacingLockTaskActivityManager>(manager)
        val store = ManagedRestrictions.get(app)
        val release = CountDownLatch(1)
        val reading = CountDownLatch(1)
        val waiters =
            ReflectionHelpers.getField<MutableStateFlow<*>>(store, "current")
                .subscriptionCount
        shadow.afterRead = {
            assertFalse(Looper.myLooper() == Looper.getMainLooper())
            BlockingRestrictionsShadow.onRead = {
                reading.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                Bundle().apply {
                    if (disable) {
                        putBoolean(UserSettingsKeys.UnifiedPush.ENABLED, false)
                    }
                }
            }
            store.requestRefresh()
        }
        try {
            dispatchCommands {
                send(launchPayload())
                withTimeout(5.seconds) {
                    while (reading.count != 0L || waiters.value == 0) {
                        shadowOf(Looper.getMainLooper()).idle()
                        delay(1.milliseconds)
                    }
                }
                assertNull(shadowOf(app).nextStartedActivity)
                release.countDown()
            }
            if (!disable) {
                val launcher =
                    requireNotNull(
                        app.packageManager
                            .getLaunchIntentForPackage(app.packageName)
                            ?.component,
                    )
                assertEquals(launcher, shadowOf(app).nextStartedActivity?.component)
            }
            assertNull(shadowOf(app).nextStartedActivity)
        } finally {
            release.countDown()
            BlockingRestrictionsShadow.onRead = null
            shadow.afterRead = null
        }
    }

    private fun launchPayload(activityName: String? = null) = buildJsonObject {
        put("type", "command")
        put("command", "launch_package")
        put("messageId", "launch")
        put("interact", false)
        putJsonObject("data") {
            put("packageName", context.packageName)
            if (activityName != null) {
                put("activityName", activityName)
            }
        }
    }
        .toString()

    @Test
    fun plaintextCommandIsRejectedWithoutOptIn() {
        val observed = dispatchCommands { send(commandPayload(), decrypted = false) }

        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
    }

    @Test
    fun plaintextCommandIsAcceptedWithOptIn() {
        userSettings.unifiedPushProcessUnencryptedMessages = true
        val observed = dispatchCommands { send(commandPayload(), decrypted = false) }

        assertEquals(1, observed.size)
        assertEquals(1, settings.historyStack.size)
    }

    @Test
    fun queuedCommandCannotExecuteAfterUnifiedPushIsDisabled() {
        val observed = dispatchCommands {
            send(commandPayload())
            userSettings.unifiedPushEnabled = false
        }
        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun queuedCommandCannotClearHistoryWhileManagedDisableIsPending() {
        val disabled =
            Bundle().apply {
                putBoolean(UserSettingsKeys.UnifiedPush.ENABLED, false)
            }
        val observed = dispatchDuringRefresh(disabled)

        assertFalse(userSettings.unifiedPushEnabled)
        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class],
    )
    fun commandSurvivesRefreshDuringTargetCheck() {
        val observed = dispatchCommands {
            refreshWhileCheckingTargets(
                commandPayload(instances = listOf(settings.appInstanceId)),
            )
        }
        assertEquals(1, observed.size)
        assertEquals("command-message", observed.single().message.messageId)
        assertEquals(Source.UNIFIEDPUSH, observed.single().source)
        assertEquals(listOf("second"), settings.historyStack.map { it.id })
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingRestrictionsShadow::class],
    )
    fun settingsSurviveRefreshDuringTargetCheck() = runBlocking {
        refreshWhileCheckingTargets(
            settingsPayload(instances = listOf(settings.appInstanceId)),
        )
        assertEquals(updatedHome, userSettings.homeUrl)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun settingsRejectedIfPolicyChangesDuringTargetCheck() = runBlocking {
        refreshWhileCheckingTargets(
            settingsPayload(),
            Bundle().apply {
                putBoolean(UserSettingsKeys.UnifiedPush.ENABLED, false)
            },
        )
        assertFalse(userSettings.unifiedPushEnabled)
        assertEquals(initialHome, userSettings.homeUrl)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun settingsRejectedIfRegistrationChangesDuringTargetCheck() = runBlocking {
        refreshWhileCheckingTargets(settingsPayload()) {
            userSettings.unifiedPushInstance = "different-registration"
        }
        assertEquals(initialHome, userSettings.homeUrl)
    }

    // Start the same refresh as onResume after the initial policy read, while
    // matching this device. Both coroutines share the test event loop so the
    // delivery must suspend or return before we release the refresh.
    private suspend fun refreshWhileCheckingTargets(
        payload: String,
        configuration: Bundle = Bundle(),
        whilePending: () -> Unit = {},
    ) = coroutineScope {
        val store = ManagedRestrictions.get(context)
        val refreshing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            val delivery = launch {
                UnifiedPushManager.handleMessage(
                    context,
                    PushMessage(payload.toByteArray(), decrypted = true),
                    currentInstance,
                ) {
                    if (!refreshing.isCompleted) {
                        BlockingRestrictionsShadow.onRead = {
                            check(release.await(10, TimeUnit.SECONDS))
                            configuration
                        }
                        store.requestRefresh()
                        refreshing.complete(Unit)
                    }
                    SystemSettings(it)
                }
            }
            withTimeout(5.seconds) { refreshing.await() }
            assertFalse(store.isCurrent)
            assertEquals(initialHome, userSettings.homeUrl)
            whilePending()
            release.countDown()
            store.awaitCurrent()
            delivery.join()
        } finally {
            release.countDown()
            BlockingRestrictionsShadow.onRead = null
        }
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun queuedCommandRunsOnceAfterAnUnchangedResumeRefresh() {
        val observed = dispatchDuringRefresh(Bundle())

        assertEquals("command-message", observed.single().message.messageId)
        assertEquals(Source.UNIFIEDPUSH, observed.single().source)
        assertEquals(listOf("second"), settings.historyStack.map { it.id })
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun queuedCommandCannotReuseApprovalForADifferentConfiguration() {
        val changed =
            Bundle().apply {
                putString(UserSettingsKeys.WebContent.HOME_URL, updatedHome)
            }
        val observed = dispatchDuringRefresh(changed)

        assertEquals(updatedHome, userSettings.homeUrl)
        assertTrue(userSettings.unifiedPushEnabled)
        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun queuedCommandExpiresIfResumeRefreshStalls() {
        val observed =
            dispatchDuringRefresh(Bundle()) {
                shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
            }

        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
    }

    private fun dispatchDuringRefresh(
        configuration: Bundle,
        whilePending: () -> Unit = {},
    ): List<RemoteMessage<InboundCommandMessage>> {
        val store = ManagedRestrictions.get(context)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            return dispatchCommands {
                send(commandPayload())
                // Accept first, then start the same invalidating read as onResume.
                BlockingRestrictionsShadow.onRead = {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    configuration
                }
                store.requestRefresh()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(store.isCurrent)
                assertEquals(2, settings.historyStack.size)
                whilePending()
                // Release before the FIFO marker waits for the command to finish.
                release.countDown()
                store.awaitCurrent()
            }
        } finally {
            release.countDown()
            runBlocking { store.awaitCurrent() }
            BlockingRestrictionsShadow.onRead = null
        }
    }

    @Test
    fun queuedCommandCannotExecuteForAReplacedRegistration() {
        val observed = dispatchCommands {
            send(commandPayload())
            userSettings.unifiedPushInstance = "replacement-registration"
        }
        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
    }

    @Test
    fun queuedPlaintextCommandCannotExecuteAfterOptInIsRevoked() {
        userSettings.unifiedPushProcessUnencryptedMessages = true
        val observed = dispatchCommands {
            send(commandPayload(), decrypted = false)
            userSettings.unifiedPushProcessUnencryptedMessages = false
        }
        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
    }

    @Test
    fun queuedCommandCannotExecuteForAChangedTargetUsername() {
        val observed = dispatchCommands {
            send(commandPayload(usernames = listOf("operator")))
            userSettings.mqttUsername = "replacement-operator"
        }
        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
    }

    @Test
    fun staleCommandCannotExecuteEvenWhenPayloadTargetsMatch() {
        val observed = dispatchCommands {
            send(
                commandPayload(listOf(settings.appInstanceId), listOf("operator")),
                instance = "old-registration",
            )
        }

        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
    }

    @Test
    fun staleSettingsCannotChangePreferences() = runBlocking {
        send(settingsPayload(), instance = "old-registration")

        assertEquals(initialHome, userSettings.homeUrl)
    }

    @Test
    fun changedInstanceIsCheckedOnEveryDelivery() = runBlocking {
        send(settingsPayload())
        assertEquals(updatedHome, userSettings.homeUrl)

        userSettings.unifiedPushInstance = "replacement-registration"
        send(settingsPayload(home = initialHome), instance = currentInstance)
        assertEquals(updatedHome, userSettings.homeUrl)

        send(
            settingsPayload(home = initialHome),
            instance = "replacement-registration",
        )
        assertEquals(initialHome, userSettings.homeUrl)
    }

    @Test
    fun omittedNullAndEmptyTargetsAllowBroadcastCommands() {
        val payloads =
            listOf(
                commandPayload(),
                commandPayload(emptyList(), emptyList()),
                """{"type":"command","command":"clear_history","interact":false,"targetInstances":null,"targetUsernames":null}""",
            )
        for (payload in payloads) {
            seedHistory()
            val observed = dispatchCommands { send(payload) }

            assertEquals(1, observed.size)
            assertEquals(1, settings.historyStack.size)
        }
    }

    @Test
    fun commandRequiresAMatchingAppInstanceWhenTargetsAreSpecified() {
        val observed = dispatchCommands {
            send(commandPayload(listOf("another-device"), listOf("operator")))
        }

        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
    }

    @Test
    fun commandRequiresAMatchingUsernameWhenTargetsAreSpecified() {
        val observed = dispatchCommands {
            send(
                commandPayload(
                    listOf(settings.appInstanceId),
                    listOf("another-user"),
                ),
            )
        }

        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
    }

    @Test
    fun commandAcceptsMembershipInBothTargetSets() {
        val observed = dispatchCommands {
            send(
                commandPayload(
                    listOf("another-device", settings.appInstanceId),
                    listOf("another-user", "operator"),
                ),
            )
        }

        assertEquals(1, observed.size)
        assertEquals(1, settings.historyStack.size)
    }

    @Test
    fun registrationInstanceDoesNotSubstituteForThePayloadAppInstanceId() {
        val observed = dispatchCommands {
            send(commandPayload(listOf(currentInstance), listOf("operator")))
        }

        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
    }

    @Test
    fun settingsRequireAMatchingAppInstance() = runBlocking {
        send(settingsPayload(listOf("another-device"), listOf("operator")))

        assertEquals(initialHome, userSettings.homeUrl)
    }

    @Test
    fun settingsRequireAMatchingUsername() = runBlocking {
        send(settingsPayload(listOf(settings.appInstanceId), listOf("another-user")))

        assertEquals(initialHome, userSettings.homeUrl)
    }

    @Test
    fun omittedNullAndEmptyTargetsAllowBroadcastSettings() = runBlocking {
        val payloads =
            listOf(
                settingsPayload(),
                settingsPayload(emptyList(), emptyList()),
                JSONObject(settingsPayload())
                    .put("targetInstances", JSONObject.NULL)
                    .put("targetUsernames", JSONObject.NULL)
                    .toString(),
            )
        for (payload in payloads) {
            userSettings.homeUrl = initialHome
            send(payload)
            assertEquals(updatedHome, userSettings.homeUrl)
        }
    }

    @Test
    fun acceptedSettingsApplyAndPublishTheirSourceAndReloadPolicy() = runBlocking {
        val applied = mutableListOf<RemoteMessage<InboundSettingsMessage>>()
        val collector =
            launch(start = CoroutineStart.UNDISPATCHED) {
                RemoteMessageManager.settingsAppliedFlow.take(1).collect {
                    applied.add(it)
                }
            }
        try {
            send(settingsPayload(listOf(settings.appInstanceId), listOf("operator")))
            withTimeout(5.seconds) { collector.join() }

            assertEquals(updatedHome, userSettings.homeUrl)
            assertEquals(Source.UNIFIEDPUSH, applied.single().source)
            assertEquals("settings-message", applied.single().message.messageId)
            assertEquals(false, applied.single().message.reloadActivity)
            assertEquals(false, applied.single().message.showToast)
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun remoteSettingsCanChangeSettingsAuthRequirementInBothDirections() =
        runBlocking {
            send(settingsPayload(settingsAuth = SettingsAuthRequirementOption.OFF))
            assertEquals(
                SettingsAuthRequirementOption.OFF,
                userSettings.settingsAuthRequirement,
            )
            send(
                settingsPayload(
                    settingsAuth = SettingsAuthRequirementOption.REQUIRE,
                ),
            )
            assertEquals(
                SettingsAuthRequirementOption.REQUIRE,
                userSettings.settingsAuthRequirement,
            )
        }

    @Test
    fun disabledPushCannotApplySettings() = runBlocking {
        userSettings.unifiedPushEnabled = false
        send(settingsPayload())

        assertEquals(initialHome, userSettings.homeUrl)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun managedDisableRejectsSettingsBeforeTheBroadcastArrives() = runBlocking {
        disableBeforeBroadcast(UserSettingsKeys.UnifiedPush.ENABLED)
        assertTrue(userSettings.unifiedPushEnabled)

        send(settingsPayload())

        assertEquals(initialHome, userSettings.homeUrl)
        assertFalse(userSettings.unifiedPushEnabled)
    }

    @Test
    @Config(shadows = [BlockingRestrictionsShadow::class])
    fun endpointRedactsCredentialsBeforeTheBroadcastArrives() = runBlocking {
        settings.unifiedpushEndpoint = null
        disableBeforeBroadcast(
            UserSettingsKeys.UnifiedPush.STORE_ENDPOINT_CREDENTIALS,
        )
        assertTrue(userSettings.unifiedPushStoreEndpointCredentials)

        val replacement = endpoint()
        UnifiedPushManager.handleNewEndpoint(context, replacement, currentInstance)

        assertEquals(
            UnifiedPushEndpoint.createRedactEndpoint(temporary = true),
            settings.unifiedpushEndpoint,
        )
        assertFalse(userSettings.unifiedPushStoreEndpointCredentials)
        assertTrue(
            UnifiedPushManager.debugLogHistory.none {
                it.message.orEmpty().contains(replacement.url)
            },
        )
    }

    private suspend fun disableBeforeBroadcast(key: String) {
        val store = ManagedRestrictions.get(context)
        store.refresh()
        // Android has updated its bundle but has not notified the running app.
        shadowOf(context.getSystemService(RestrictionsManager::class.java))
            .setApplicationRestrictions(Bundle().apply { putBoolean(key, false) })
        assertTrue(store.isCurrent)
    }

    @Test
    fun plaintextSettingsFollowTheSameOptInPolicy() = runBlocking {
        send(settingsPayload(), decrypted = false)
        assertEquals(initialHome, userSettings.homeUrl)

        userSettings.unifiedPushProcessUnencryptedMessages = true
        send(settingsPayload(), decrypted = false)
        assertEquals(updatedHome, userSettings.homeUrl)
    }

    @Test
    fun malformedCommandsCannotExecuteOrPoisonTheNextDelivery() {
        val observed = dispatchCommands {
            for (payload in
                listOf(
                    """{"type":"command","command":"unknown"}""",
                    """{"type":"command","command":"go_to_url"}""",
                    """{"type":"command","command":"clear_history","targetInstances":{}}""",
                )) {
                send(payload)
            }
            send(commandPayload())
        }

        assertEquals(1, observed.size)
        assertEquals(1, settings.historyStack.size)
        assertEquals(
            3,
            UnifiedPushManager.debugLogHistory.count {
                it.tag == "message handler error"
            },
        )
    }

    @Test
    fun malformedSettingsCannotMutatePreferencesOrPoisonTheNextDelivery() =
        runBlocking {
            for (payload in
                listOf(
                    """{"type":"settings","data":{"settings":[]}}""",
                    """{"type":"settings","data":{"settings":"invalid"}}""",
                    """{"type":"settings","targetUsernames":{},"data":{"settings":{}}}""",
                )) {
                send(payload)
                assertEquals(initialHome, userSettings.homeUrl)
            }
            send(settingsPayload())
            assertEquals(updatedHome, userSettings.homeUrl)
        }

    @Test
    fun emptyMalformedAndUnsupportedEnvelopesDoNotDispatchCommands() {
        val observed = dispatchCommands {
            for (payload in
                listOf(
                    "",
                    " ",
                    "[]",
                    "{",
                    """{}""",
                    """{"type":"unsupported"}""",
                    """{"type":"request","requestType":"get_status"}""",
                )) {
                send(payload)
            }
        }

        assertTrue(observed.isEmpty())
        assertEquals(2, settings.historyStack.size)
        assertEquals(initialHome, userSettings.homeUrl)
    }

    @Test
    fun queuedPollCannotClearAnIdenticalEndpointAfterReconnection() = runBlocking {
        SettingsStores.get(context).system.awaitWrites()
        var acknowledged: String? = null
        lateinit var cleanup: Deferred<Boolean>

        // Start the poll while a registration holds the writer. The distributor
        // reconnects with unchanged credentials before cleanup can take its turn.
        settings.saveEndpoint(initialEndpoint) {
            cleanup =
                async(start = CoroutineStart.UNDISPATCHED) {
                    UnifiedPushManager.clearUnacknowledgedEndpoint(
                        settings,
                        initialEndpoint,
                    ) {
                        acknowledged
                    }
                }
            assertFalse(cleanup.isCompleted)
            acknowledged = "org.example.distributor"
            true
        }
        assertFalse(cleanup.await())
        assertEquals(initialEndpoint, settings.unifiedpushEndpoint)

        acknowledged = null
        assertTrue(
            UnifiedPushManager.clearUnacknowledgedEndpoint(
                settings,
                initialEndpoint,
            ) {
                acknowledged
            },
        )
        assertNull(settings.unifiedpushEndpoint)
    }

    @Test
    fun disconnectedPollLeavesAReplacedEndpointAlone() = runBlocking {
        val newer = initialEndpoint.copy(url = "https://push.example.com/replaced")
        assertTrue(settings.saveEndpoint(newer) { true })
        assertFalse(
            UnifiedPushManager.clearUnacknowledgedEndpoint(
                settings,
                initialEndpoint,
            ) {
                null
            },
        )
        assertEquals(newer, settings.unifiedpushEndpoint)
    }

    @Test
    fun staleEndpointCannotReplaceCurrentEndpointCredentials() = runBlocking {
        UnifiedPushManager.handleNewEndpoint(context, endpoint(), "old-registration")

        assertEquals(initialEndpoint, settings.unifiedpushEndpoint)
    }

    @Test
    fun staleUnregistrationCannotEraseCurrentEndpointCredentials() = runBlocking {
        UnifiedPushManager.handleUnregistered(context, "old-registration")

        assertEquals(initialEndpoint, settings.unifiedpushEndpoint)
    }

    @Test
    fun obsoleteRegistrationErrorsAreIgnoredWithoutChangingTheCurrentRegistration() {
        UnifiedPushManager.handleTempUnavailable(context, "retired-registration")
        UnifiedPushManager.handleRegistrationFailed(
            context,
            FailedReason.NETWORK,
            "retired-registration",
        )

        assertEquals(initialEndpoint, settings.unifiedpushEndpoint)
        assertTrue(
            UnifiedPushManager.debugLogHistory.any {
                it.tag == "temp unavailable (ignored)"
            },
        )
        assertTrue(
            UnifiedPushManager.debugLogHistory.any {
                it.tag == "register failed (ignored)"
            },
        )
        assertTrue(
            UnifiedPushManager.debugLogHistory.none {
                it.tag == "temp unavailable" || it.tag == "register failed"
            },
        )
    }

    @Test
    fun currentRegistrationErrorsStillReachTheDebugLog() {
        UnifiedPushManager.handleTempUnavailable(context, currentInstance)
        UnifiedPushManager.handleRegistrationFailed(
            context,
            FailedReason.NETWORK,
            currentInstance,
        )

        assertTrue(
            UnifiedPushManager.debugLogHistory.any { it.tag == "temp unavailable" },
        )
        assertTrue(
            UnifiedPushManager.debugLogHistory.any {
                it.tag == "register failed" &&
                    it.message.orEmpty().contains("NETWORK")
            },
        )
    }

    @Test
    fun failedRegistrationWriteDoesNotPublishOrReportSuccessAndCanRetry() =
        runBlocking {
            SettingsStores.get(context).system.awaitWrites()
            val file = context.preferencesDataStoreFile(SystemSettings.PREFS_NAME)
            val backup = file.resolveSibling("saved-endpoint")
            // Make the atomic replacement fail in this test application's private
            // directory.
            check(file.renameTo(backup))
            try {
                check(file.mkdir())
                UnifiedPushManager.handleNewEndpoint(
                    context,
                    endpoint(),
                    currentInstance,
                )
                assertEquals(initialEndpoint, settings.unifiedpushEndpoint)
                assertTrue(
                    UnifiedPushManager.debugLogHistory.any {
                        it.tag == "registration save failed"
                    },
                )
                assertFalse(
                    UnifiedPushManager.debugLogHistory.any {
                        it.tag == "new endpoint"
                    },
                )
            } finally {
                check(file.delete())
                check(backup.renameTo(file))
            }
            UnifiedPushManager.handleNewEndpoint(
                context,
                endpoint(),
                currentInstance,
            )
            assertEquals(endpoint().url, settings.unifiedpushEndpoint?.url)
        }

    @Test
    fun currentEndpointStoresCredentialsAndTemporaryStatusWhenAllowed() =
        runBlocking {
            UnifiedPushManager.handleNewEndpoint(
                context,
                endpoint(),
                currentInstance,
            )

            assertEquals(
                UnifiedPushEndpoint(
                    UnifiedPushPublicKeySet("new-auth", "new-public-key"),
                    "https://push.example.com/new",
                    temporary = true,
                    redacted = false,
                ),
                settings.unifiedpushEndpoint,
            )
        }

    @Test
    fun currentEndpointRedactsCredentialsWhenStorageIsDisabled() = runBlocking {
        userSettings.unifiedPushStoreEndpointCredentials = false
        UnifiedPushManager.handleNewEndpoint(context, endpoint(), currentInstance)

        assertEquals(
            UnifiedPushEndpoint(
                UnifiedPushPublicKeySet("(redacted)", "(redacted)"),
                "(redacted)",
                temporary = true,
                redacted = true,
            ),
            settings.unifiedpushEndpoint,
        )
    }

    @Test
    fun currentUnregistrationClearsCredentialsEvenAfterMessagesAreDisabled() =
        runBlocking {
            userSettings.unifiedPushEnabled = false
            UnifiedPushManager.handleUnregistered(context, currentInstance)

            assertNull(settings.unifiedpushEndpoint)
        }

    @Test
    fun emptyConfiguredInstanceUsesTheConnectorDefault() = runBlocking {
        userSettings.unifiedPushInstance = ""
        assertEquals(INSTANCE_DEFAULT, UnifiedPushManager.getInstance(context))
        send(settingsPayload(), instance = INSTANCE_DEFAULT)

        assertEquals(updatedHome, userSettings.homeUrl)
    }

    @Test
    fun instanceVariablesAreExpandedBeforeAcceptingACallback() = runBlocking {
        val template = $$"registration-${APP_INSTANCE_ID}-${APP_VERSION}"
        userSettings.unifiedPushInstance = template
        val resolved =
            "registration-${settings.appInstanceId}-${uk.nktnet.webviewkiosk.BuildConfig.VERSION_NAME}"
        assertEquals(resolved, UnifiedPushManager.getInstance(context))

        send(settingsPayload(), instance = template)
        assertEquals(initialHome, userSettings.homeUrl)
        send(settingsPayload(), instance = resolved)
        assertEquals(updatedHome, userSettings.homeUrl)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [MqttWebSettingsShadow::class],
    )
    fun pushCommandApprovalNeverReadsWebViewOnMain() {
        checkTemplatedCommand(replaceRegistration = false)
    }

    @Test
    @Config(shadows = [MqttWebSettingsShadow::class])
    fun replacedTemplatedInstanceRejectsQueuedCommandWithoutTouchingWebView() {
        checkTemplatedCommand(replaceRegistration = true)
    }

    private fun checkTemplatedCommand(replaceRegistration: Boolean) {
        userSettings.unifiedPushInstance = $$"push-${DEFAULT_USER_AGENT}"
        val expected = "push-Test WebView/${context.packageName}"
        MqttWebSettingsShadow.unsafeLookups.set(0)
        WebViewStartup.setGateForTests(
            WebViewStartupGate(beginStartup = { it() }).apply { start() },
        )
        try {
            val received = dispatchCommands {
                withContext(Dispatchers.IO) {
                    send(commandPayload(), instance = expected)
                }
                if (replaceRegistration) {
                    userSettings.unifiedPushInstance =
                        $$"other-${DEFAULT_USER_AGENT}"
                }
            }
            if (replaceRegistration) {
                assertTrue(received.isEmpty())
                assertEquals(2, settings.historyStack.size)
            } else {
                assertEquals(1, received.size)
                assertEquals(listOf("second"), settings.historyStack.map { it.id })
            }
            assertEquals(0, MqttWebSettingsShadow.unsafeLookups.get())
        } finally {
            WebViewStartup.setGateForTests(null)
        }
    }

    @Test
    @Config(shadows = [MqttWebSettingsShadow::class])
    fun missingWebViewClassesDoNotBreakInstanceExpansion() {
        userSettings.unifiedPushInstance = $$"${APP_VERSION}-${DEFAULT_USER_AGENT}"
        MqttWebSettingsShadow.whenReading = {
            throw NoClassDefFoundError("Provider unavailable")
        }
        try {
            assertEquals(
                uk.nktnet.webviewkiosk.BuildConfig.VERSION_NAME +
                    $$"-${DEFAULT_USER_AGENT}",
                UnifiedPushManager.getInstance(context),
            )
        } finally {
            MqttWebSettingsShadow.whenReading = null
        }
    }

    private fun seedHistory() {
        settings.historyStack =
            listOf(
                HistoryEntry("first", "https://example.com/first", 100),
                HistoryEntry("second", "https://example.com/second", 200),
            )
        settings.historyIndex = 1
    }

    private fun endpoint() =
        PushEndpoint(
            "https://push.example.com/new",
            PublicKeySet("new-public-key", "new-auth"),
            true,
        )

    private suspend fun send(
        payload: String,
        decrypted: Boolean = true,
        instance: String = currentInstance,
    ) {
        UnifiedPushManager.handleMessage(
            context,
            PushMessage(payload.toByteArray(Charsets.UTF_8), decrypted),
            instance,
        )
    }

    private fun commandPayload(
        instances: List<String>? = null,
        usernames: List<String>? = null,
    ) = buildJsonObject {
        put("type", "command")
        put("command", "clear_history")
        put("messageId", "command-message")
        put("interact", false)
        if (instances != null) {
            putJsonArray("targetInstances") { instances.forEach { add(it) } }
        }
        if (usernames != null) {
            putJsonArray("targetUsernames") { usernames.forEach { add(it) } }
        }
    }
        .toString()

    private fun settingsPayload(
        instances: List<String>? = null,
        usernames: List<String>? = null,
        home: String = updatedHome,
        settingsAuth: SettingsAuthRequirementOption? = null,
    ) = buildJsonObject {
        put("type", "settings")
        put("messageId", "settings-message")
        put("reloadActivity", false)
        put("showToast", false)
        if (instances != null) {
            putJsonArray("targetInstances") { instances.forEach { add(it) } }
        }
        if (usernames != null) {
            putJsonArray("targetUsernames") { usernames.forEach { add(it) } }
        }
        putJsonObject("data") {
            putJsonObject("settings") {
                put(UserSettingsKeys.WebContent.HOME_URL, home)
                if (settingsAuth != null) {
                    put(
                        UserSettingsKeys.Device.SETTINGS_AUTH_REQUIREMENT,
                        settingsAuth.name,
                    )
                }
            }
        }
    }
        .toString()

    private fun dispatchCommands(
        deliver: suspend () -> Unit,
    ): List<RemoteMessage<InboundCommandMessage>> = runBlocking {
        val marker = "drain-" + UUID.randomUUID()
        val observed = mutableListOf<RemoteMessage<InboundCommandMessage>>()
        val collector =
            launch(Dispatchers.Unconfined) {
                RemoteMessageManager.commandsFlow
                    .takeWhile {
                        it.message.messageId != marker
                    }
                    .collect { observed.add(it) }
            }
        try {
            deliver()
            // This FIFO marker completes after all preceding native and UI dispatch.
            RemoteMessageManager.emitCommand(
                InboundGoBackCommand(messageId = marker, interact = false),
                Source.UNIFIEDPUSH,
            )
            awaitDispatch(collector)
            observed.toList()
        } finally {
            collector.cancel()
        }
    }

    private suspend fun awaitDispatch(collector: Job) {
        withTimeout(5.seconds) {
            while (!collector.isCompleted) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(1.milliseconds)
            }
            collector.join()
        }
    }
}
