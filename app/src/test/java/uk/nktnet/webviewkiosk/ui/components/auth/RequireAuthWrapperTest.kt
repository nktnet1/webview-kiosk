package uk.nktnet.webviewkiosk.ui.components.auth

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.RestrictionsManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricPrompt
import androidx.compose.material3.Text
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Screen
import uk.nktnet.webviewkiosk.config.SettingsStores
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.awaitMainThreadCondition
import uk.nktnet.webviewkiosk.config.awaitMainThreadResult
import uk.nktnet.webviewkiosk.config.option.SettingsAuthRequirementOption
import uk.nktnet.webviewkiosk.config.publishRestrictions
import uk.nktnet.webviewkiosk.config.savedUserSettings
import uk.nktnet.webviewkiosk.config.valueOrNull
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.AuthenticationSession
import uk.nktnet.webviewkiosk.services.MqttForegroundService
import uk.nktnet.webviewkiosk.ui.components.setting.dialog.GenericSettingFieldDialog
import uk.nktnet.webviewkiosk.ui.components.setting.dialog.ImportSettingsDialog
import uk.nktnet.webviewkiosk.ui.components.setting.fielditems.device.CustomAuthPasswordSetting
import uk.nktnet.webviewkiosk.ui.components.setting.fielditems.device.SettingsAuthRequirementSetting
import uk.nktnet.webviewkiosk.ui.components.setting.fielditems.mqtt.saveMqttServiceSetting
import uk.nktnet.webviewkiosk.ui.resources.displayLabelRes

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
@LooperMode(LooperMode.Mode.PAUSED)
class RequireAuthWrapperTest {
    private val manager = AuthenticationManager
    private val originalSession = manager.session
    private val originalPromptFactory = manager.biometricPromptFactory
    private lateinit var controller: ActivityController<AuthWrapperTestActivity>
    private lateinit var activity: AuthWrapperTestActivity
    private lateinit var view: ComposeView
    private val roots = mutableListOf<ViewRootForTest>()
    private lateinit var navController: NavHostController
    private val frameClock = BroadcastFrameClock()
    private val compositionScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + frameClock)
    private lateinit var recomposer: Recomposer
    private var frameNanos = 0L
    private val owner = WrapperLifecycleOwner()
    private val currentOwner = mutableStateOf(owner)
    private val showWrapper = mutableStateOf(true)
    private val prompts = mutableListOf<RecordingPrompt>()
    private val revision = mutableStateOf(0)
    private var time = 1_000L
    private var protectedMounts = 0
    private var protectedDisposals = 0

    @Before
    fun setUp() {
        ViewRootForTest.onViewCreatedCallback = { roots += it }
        controller =
            Robolectric.buildActivity(AuthWrapperTestActivity::class.java)
                .setup()
                .visible()
        activity = controller.get()
        val keyguard =
            activity.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(keyguard).setIsDeviceSecure(true)
        manager.resetAuthentication()
        manager.session = AuthenticationSession { time }
        manager.biometricPromptFactory = { _, callback ->
            RecordingPrompt(callback).also { prompts.add(it) }
        }
        manager.init(activity)
        // A previous terminal error is intentionally sticky in the manager.
        // Cancel a fresh prompt to establish its real Loading state for each UI
        // test.
        manager.showAuthenticationPrompt("Fixture reset", "Fixture reset")
        manager.resetAuthentication()
        prompts.clear()
        owner.registry.currentState = Lifecycle.State.CREATED
        recomposer = Recomposer(compositionScope.coroutineContext)
        compositionScope.launch { recomposer.runRecomposeAndApplyChanges() }
        view = ComposeView(activity)
        view.setParentCompositionContext(recomposer)
        activity.setContentView(view)
        navController =
            NavHostController(activity).apply {
                setLifecycleOwner(activity)
                navigatorProvider.addNavigator(ComposeNavigator())
                graph =
                    createGraph(startDestination = "settings") {
                        composable("settings") {}
                        composable(Screen.WebView.route) {}
                    }
            }
    }

    @After
    fun tearDown() {
        view.disposeComposition()
        recomposer.cancel()
        compositionScope.cancel()
        manager.clear(activity)
        manager.session = originalSession
        manager.biometricPromptFactory = originalPromptFactory
        controller.pause().stop().destroy()
        ViewRootForTest.onViewCreatedCallback = null
    }

    @Test
    fun initialLoadingWaitsForStartAndMountsNoProtectedContent() {
        composeWrapper()
        assertEquals(0, prompts.size)
        assertEquals(0, protectedMounts)

        owner.registry.currentState = Lifecycle.State.STARTED
        pumpFrames()

        assertEquals(1, prompts.size)
        assertEquals(1, prompts.single().authenticateCalls)
        assertEquals(
            message(R.string.ui_authentication_required),
            prompts.single().info.title,
        )
        assertEquals(
            message(R.string.ui_please_authenticate_to_access_settings),
            prompts.single().info.description,
        )
        assertFalse(manager.hasValidSession())
        assertEquals(0, protectedMounts)
        assertLoading()
    }

    @Test
    fun successReplacesLoadingWithProtectedContentAndLockRemovesIt() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        assertLoading()

        prompts.single().succeed()
        pumpFrames()
        assertProtectedContent()
        assertEquals(1, protectedMounts)

        manager.resetAuthentication()
        pumpFrames()

        assertLoading()
        assertEquals(1, protectedDisposals)
        assertEquals(2, prompts.size)
        assertEquals(1, prompts.last().authenticateCalls)
    }

    @Test
    fun anExistingValidSessionRendersWithoutAnotherPrompt() {
        authenticate()
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()

        assertProtectedContent()
        assertEquals(1, prompts.size)
        assertEquals(1, protectedMounts)
    }

    @Test
    fun settingsOpenWithoutAuthenticationWhenPreferenceIsDisabled() {
        UserSettings(activity).settingsAuthRequirement =
            SettingsAuthRequirementOption.OFF
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()

        assertFalse(manager.hasValidSession())
        assertEquals(1, protectedMounts - protectedDisposals)
        assertTrue(texts().any { it.startsWith("Protected settings ") })
        assertTrue(prompts.isEmpty())
    }

    @Test
    fun enablingSettingsProtectionGatesTheNextComposition() {
        UserSettings(activity).settingsAuthRequirement =
            SettingsAuthRequirementOption.OFF
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        assertEquals(1, protectedMounts)

        UserSettings(activity).settingsAuthRequirement =
            SettingsAuthRequirementOption.REQUIRE
        pumpFrames()

        assertLoading()
        assertEquals(1, protectedDisposals)
        assertEquals(1, prompts.size)
    }

    @Test
    fun disablingProtectionCancelsAnOutstandingEntryPromptBeforeReenabling() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        val oldPrompt = prompts.single()
        assertLoading()

        UserSettings(activity).settingsAuthRequirement =
            SettingsAuthRequirementOption.OFF
        pumpFrames()

        assertUnprotectedSettingsVisible()
        assertEquals(1, oldPrompt.cancelCalls)

        UserSettings(activity).settingsAuthRequirement =
            SettingsAuthRequirementOption.REQUIRE
        pumpFrames()

        assertLoading()
        assertEquals(2, prompts.size)
        assertEquals(1, prompts.last().authenticateCalls)
        oldPrompt.succeed()
        pumpFrames()
        assertNoProtectedContent()

        prompts.last().succeed()
        pumpFrames()
        assertProtectedContent()
    }

    @Test
    fun reenablingProtectionAfterAnEarlierEntryFailureStartsANewPrompt() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        prompts.single().callback.onAuthenticationError(1, "cancelled")
        pumpFrames()
        assertNoProtectedContent()

        UserSettings(activity).settingsAuthRequirement =
            SettingsAuthRequirementOption.OFF
        pumpFrames()
        assertUnprotectedSettingsVisible()

        UserSettings(activity).settingsAuthRequirement =
            SettingsAuthRequirementOption.REQUIRE
        pumpFrames()
        assertLoading()
        assertEquals(2, prompts.size)
    }

    @Test
    fun disablingProtectionDoesNotCancelAnIndependentSettingsVerification() {
        authenticate()
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        assertProtectedContent()

        var verified = false
        val request =
            manager.requestReauthentication(
                "Reauthenticate",
                "Verify",
                onAuthenticated = {
                    verified = true
                },
            )
        assertTrue(request is AuthenticationManager.ReauthenticationRequest.Started)
        val verificationPrompt = prompts.last()

        UserSettings(activity).settingsAuthRequirement =
            SettingsAuthRequirementOption.OFF
        pumpFrames()

        assertEquals(0, verificationPrompt.cancelCalls)
        assertTrue(texts().any { it.startsWith("Protected settings ") })
        verificationPrompt.succeed()
        pumpFrames()
        assertTrue(verified)
    }

    @Test
    fun managedChoiceChangeImmediatelyEnforcesSettingsAuthentication() {
        val restrictions =
            activity.getSystemService(Context.RESTRICTIONS_SERVICE)
                as RestrictionsManager
        val key = UserSettingsKeys.Device.SETTINGS_AUTH_REQUIREMENT
        shadowOf(restrictions)
            .publishRestrictions(Bundle().apply { putString(key, "OFF") })
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        assertEquals(1, protectedMounts)
        assertTrue(prompts.isEmpty())

        shadowOf(restrictions)
            .setApplicationRestrictions(Bundle().apply { putString(key, "REQUIRE") })
        activity.sendBroadcast(
            Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED),
        )
        awaitMainThreadCondition {
            pumpFrames()
            prompts.isNotEmpty()
        }
        assertLoading()
        assertEquals(1, protectedDisposals)
        assertEquals(1, prompts.size)
    }

    @Test
    fun settingsAuthRequirementIsNotSavedUntilTheNewPromptSucceeds() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeSettingsAuthRequirement()

        assertTrue(
            texts()
                .contains(
                    message(SettingsAuthRequirementOption.REQUIRE.displayLabelRes),
                ),
        )
        assertFalse(texts().contains(message(R.string.ui_true)))
        click(message(R.string.device_settings_auth_requirement_title))
        expandSettingsAuthDropdown()
        click(message(SettingsAuthRequirementOption.OFF.displayLabelRes))
        click(message(R.string.ui_save))

        assertEquals(
            SettingsAuthRequirementOption.REQUIRE,
            UserSettings(activity).settingsAuthRequirement,
        )
        assertEquals(1, prompts.size)
        assertEquals(
            message(R.string.ui_please_reauthenticate_to_change_settings_auth),
            prompts.single().info.description,
        )

        prompts.single().succeed()
        awaitMainThreadCondition {
            pumpFrames()
            UserSettings(activity).settingsAuthRequirement ==
                SettingsAuthRequirementOption.OFF
        }
        assertEquals(
            SettingsAuthRequirementOption.OFF,
            UserSettings(activity).settingsAuthRequirement,
        )
    }

    @Test
    fun failedAuthSaveRetainsTheDraftAndRequiresFreshApprovalToRetry() {
        val settings = UserSettings(activity)
        settings.settingsAuthRequirement = SettingsAuthRequirementOption.REQUIRE
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeSettingsAuthRequirement()
        val off = message(SettingsAuthRequirementOption.OFF.displayLabelRes)
        val save = message(R.string.ui_save)
        val cancel = message(R.string.ui_cancel)
        click(message(R.string.device_settings_auth_requirement_title))
        expandSettingsAuthDropdown()
        click(off)
        click(save)

        withUserSettingsWritesBlocked {
            prompts.single().succeed()
            awaitMainThreadCondition {
                pumpFrames()
                ShadowToast.showedToast(
                    message(R.string.ui_settings_commit_failed),
                ) && save in texts()
            }
            assertEquals(
                SettingsAuthRequirementOption.REQUIRE,
                settings.settingsAuthRequirement,
            )
            assertTrue(off in texts())
            assertTrue(cancel in texts())
        }

        click(save)
        assertEquals(2, prompts.size)
        assertEquals(
            SettingsAuthRequirementOption.REQUIRE,
            settings.settingsAuthRequirement,
        )
        prompts.last().succeed()
        // Save changes to Saving while the write is in flight. Cancel stays
        // visible until the dialog actually closes.
        awaitMainThreadCondition {
            pumpFrames()
            cancel !in texts()
        }
        assertFalse(save in texts())
        assertEquals(
            SettingsAuthRequirementOption.OFF,
            settings.settingsAuthRequirement,
        )
        val key =
            stringPreferencesKey(UserSettingsKeys.Device.SETTINGS_AUTH_REQUIREMENT)
        val persisted = awaitMainThreadResult { activity.savedUserSettings() }
        assertEquals(
            SettingsAuthRequirementOption.OFF.name,
            persisted.valueOrNull(key),
        )
    }

    @Test
    fun failedMqttDisableDoesNotStopTheForegroundServiceUntilRetrySucceeds() {
        val settings = UserSettings(activity)
        settings.mqttEnabled = true
        settings.mqttUseForegroundService = true
        authenticateSettingsEditorIfRequired()
        val application = shadowOf(activity.application)
        fun disable() = awaitMainThreadResult {
            settings.saveMqttServiceSetting(UserSettingsKeys.Mqtt.ENABLED, false)
        }

        withUserSettingsWritesBlocked {
            assertFalse(disable())
            assertTrue(settings.mqttEnabled)
            assertNull(application.nextStoppedService)
        }

        assertTrue(disable())
        assertFalse(settings.mqttEnabled)
        assertEquals(
            MqttForegroundService::class.java.name,
            application.nextStoppedService?.component?.className,
        )
        assertNull(application.nextStoppedService)
    }

    private fun withUserSettingsWritesBlocked(block: () -> Unit) {
        awaitMainThreadResult { SettingsStores.get(activity).user.awaitWrites() }
        // Obstruct DataStore's atomic replacement only after the setup write.
        val file = activity.preferencesDataStoreFile(UserSettingsKeys.PREFS_NAME)
        val backup = file.resolveSibling("saved-user-settings")
        check(file.renameTo(backup))
        try {
            check(file.mkdir())
            block()
        } finally {
            check(file.delete())
            check(backup.renameTo(file))
        }
    }

    @Test
    fun enablingSettingsAuthFromOffNeedsNoNewPrompt() {
        UserSettings(activity).settingsAuthRequirement =
            SettingsAuthRequirementOption.OFF
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeSettingsAuthRequirement()

        click(message(R.string.device_settings_auth_requirement_title))
        expandSettingsAuthDropdown(
            message(SettingsAuthRequirementOption.OFF.displayLabelRes),
        )
        click(message(SettingsAuthRequirementOption.REQUIRE.displayLabelRes))
        click(message(R.string.ui_save))

        awaitMainThreadCondition {
            pumpFrames()
            UserSettings(activity).settingsAuthRequirement ==
                SettingsAuthRequirementOption.REQUIRE
        }
        assertEquals(
            SettingsAuthRequirementOption.REQUIRE,
            UserSettings(activity).settingsAuthRequirement,
        )
        assertTrue(prompts.isEmpty())
    }

    @Test
    fun failedSettingsAuthVerificationDisplaysToastAndDoesNotApplyChange() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeSettingsAuthRequirement()

        click(message(R.string.device_settings_auth_requirement_title))
        expandSettingsAuthDropdown()
        click(message(SettingsAuthRequirementOption.OFF.displayLabelRes))
        click(message(R.string.ui_save))
        prompts.single().callback.onAuthenticationError(1, "cancelled")
        pumpFrames()

        assertEquals(
            SettingsAuthRequirementOption.REQUIRE,
            UserSettings(activity).settingsAuthRequirement,
        )
        assertTrue(
            ShadowToast.showedToast(
                message(R.string.ui_settings_auth_verification_failed),
            ),
        )
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.M, Build.VERSION_CODES.P, Build.VERSION_CODES.R],
    )
    fun settingsVerificationSurvivesTheSystemCredentialActivityRoundTrip() {
        authenticate()
        owner.registry.currentState = Lifecycle.State.RESUMED
        view.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                RequireAuthWrapper(navController) {
                    SettingsAuthRequirementSetting()
                }
            }
        }
        pumpFrames()
        click(message(R.string.device_settings_auth_requirement_title))
        expandSettingsAuthDropdown()
        click(message(SettingsAuthRequirementOption.OFF.displayLabelRes))
        click(message(R.string.ui_save))
        val prompt = prompts.last()

        owner.registry.currentState = Lifecycle.State.CREATED
        manager.resetAuthentication(preserveExternalActivitySession = true)
        pumpFrames()
        owner.registry.currentState = Lifecycle.State.RESUMED
        pumpFrames()

        assertEquals(0, prompt.cancelCalls)
        prompt.succeed()
        awaitMainThreadCondition {
            pumpFrames()
            UserSettings(activity).settingsAuthRequirement ==
                SettingsAuthRequirementOption.OFF
        }
        assertEquals(
            SettingsAuthRequirementOption.OFF,
            UserSettings(activity).settingsAuthRequirement,
        )
    }

    @Test
    fun manualJsonImportNeedsVerificationOnlyWhenDisablingSettingsAuth() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeImportDialog()
        click("JSON")
        enterImportText(
            JSONObject()
                .put(UserSettingsKeys.Device.SETTINGS_AUTH_REQUIREMENT, "OFF")
                .toString(),
        )
        click(message(R.string.ui_import))

        assertEquals(1, prompts.size)
        assertEquals(
            SettingsAuthRequirementOption.REQUIRE,
            UserSettings(activity).settingsAuthRequirement,
        )
        assertEquals(
            message(R.string.ui_please_reauthenticate_to_import_settings),
            prompts.single().info.description,
        )
        prompts.single().succeed()
        awaitMainThreadCondition {
            pumpFrames()
            UserSettings(activity).settingsAuthRequirement ==
                SettingsAuthRequirementOption.OFF
        }
        assertEquals(
            SettingsAuthRequirementOption.OFF,
            UserSettings(activity).settingsAuthRequirement,
        )
    }

    @Test
    fun manualJsonImportFromOffToRequireAppliesWithoutVerification() {
        UserSettings(activity).settingsAuthRequirement =
            SettingsAuthRequirementOption.OFF
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeImportDialog()
        click("JSON")
        enterImportText(
            JSONObject()
                .put(UserSettingsKeys.Device.SETTINGS_AUTH_REQUIREMENT, "REQUIRE")
                .toString(),
        )
        click(message(R.string.ui_import))

        awaitMainThreadCondition {
            pumpFrames()
            UserSettings(activity).settingsAuthRequirement ==
                SettingsAuthRequirementOption.REQUIRE
        }
        assertEquals(
            SettingsAuthRequirementOption.REQUIRE,
            UserSettings(activity).settingsAuthRequirement,
        )
        assertTrue(prompts.isEmpty())
    }

    @Test
    fun failedManualImportVerificationShowsToastAndLeavesSettingsUnchanged() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeImportDialog()
        click("JSON")
        enterImportText(
            JSONObject()
                .put(UserSettingsKeys.Device.SETTINGS_AUTH_REQUIREMENT, "OFF")
                .toString(),
        )
        click(message(R.string.ui_import))
        prompts.single().callback.onAuthenticationError(1, "cancelled")
        pumpFrames()

        assertEquals(
            SettingsAuthRequirementOption.REQUIRE,
            UserSettings(activity).settingsAuthRequirement,
        )
        assertTrue(
            ShadowToast.showedToast(
                message(R.string.ui_settings_auth_verification_failed),
            ),
        )
    }

    @Test
    fun manualImportCannotRemoveCustomPasswordWithoutASecondAuthentication() {
        UserSettings(activity).customAuthPassword = "existing password"
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeImportDialog()
        click("JSON")
        enterImportText(
            JSONObject()
                .put(UserSettingsKeys.Device.CUSTOM_AUTH_PASSWORD, "")
                .toString(),
        )
        click(message(R.string.ui_import))

        assertEquals("existing password", UserSettings(activity).customAuthPassword)
        val request = manager.customAuthRequest.value
        assertTrue(manager.isCurrentCustomAuthRequest(request))

        manager.customAuthSuccess(request)
        awaitMainThreadCondition {
            pumpFrames()
            UserSettings(activity).customAuthPassword.isEmpty()
        }
        assertEquals("", UserSettings(activity).customAuthPassword)
    }

    @Test
    fun removingCustomPasswordWaitsForFreshAuthentication() {
        UserSettings(activity).customAuthPassword = "existing password"
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeCustomPasswordSetting()
        click(message(R.string.device_custom_auth_password_title))
        enterImportText("")
        click(message(R.string.ui_next))
        click(message(R.string.ui_remove))

        assertEquals("existing password", UserSettings(activity).customAuthPassword)
        val request = manager.customAuthRequest.value
        assertTrue(manager.isCurrentCustomAuthRequest(request))

        manager.customAuthSuccess(request)
        awaitMainThreadCondition {
            pumpFrames()
            UserSettings(activity).customAuthPassword == ""
        }
        assertEquals("", UserSettings(activity).customAuthPassword)
    }

    @Test
    fun changingCustomPasswordRequiresMatchingConfirmationAndFreshAuthentication() {
        val settings = UserSettings(activity)
        settings.customAuthPassword = "existing password"
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeCustomPasswordSetting()
        click(message(R.string.device_custom_auth_password_title))
        enterImportText(" replacement password ")
        click(message(R.string.ui_next))

        fun enterConfirmation(text: String) {
            val editor =
                nodes(merged = true).last {
                    it.config.getOrNull(SemanticsActions.SetText) != null
                }
            assertTrue(SemanticsProperties.Password in editor.config)
            assertTrue(
                editor.config[SemanticsActions.SetText]
                    .action
                    ?.invoke(AnnotatedString(text)) == true,
            )
            pumpFrames()
        }

        enterConfirmation("replacement password")
        click(message(R.string.ui_confirm))
        assertTrue(message(R.string.ui_passwords_do_not_match) in texts())
        assertEquals("existing password", settings.customAuthPassword)

        enterConfirmation(" replacement password ")
        assertFalse(message(R.string.ui_passwords_do_not_match) in texts())
        click(message(R.string.ui_confirm))
        val request = manager.customAuthRequest.value
        assertTrue(manager.isCurrentCustomAuthRequest(request))
        assertEquals("existing password", settings.customAuthPassword)

        manager.customAuthSuccess(request)
        awaitMainThreadCondition {
            pumpFrames()
            UserSettings(activity).customAuthPassword == " replacement password "
        }
        assertEquals(" replacement password ", settings.customAuthPassword)
    }

    @Test
    fun leavingTheCustomPasswordSettingCancelsItsUnfinishedVerification() {
        UserSettings(activity).customAuthPassword = "existing password"
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeCustomPasswordSetting()
        click(message(R.string.device_custom_auth_password_title))
        enterImportText("")
        click(message(R.string.ui_next))
        click(message(R.string.ui_remove))

        val request = manager.customAuthRequest.value
        assertTrue(manager.isCurrentCustomAuthRequest(request))
        view.setContent { Text("Left settings") }
        pumpFrames()
        manager.customAuthSuccess(request)

        assertFalse(manager.isCurrentCustomAuthRequest(request))
        assertEquals("existing password", UserSettings(activity).customAuthPassword)
    }

    @Test
    fun leavingTheSettingsAuthRequirementCancelsItsUnfinishedChallenge() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeSettingsAuthRequirement()

        click(message(R.string.device_settings_auth_requirement_title))
        expandSettingsAuthDropdown()
        click(message(SettingsAuthRequirementOption.OFF.displayLabelRes))
        click(message(R.string.ui_save))
        val prompt = prompts.single()

        view.setContent { Text("Other destination") }
        pumpFrames()
        prompt.succeed()

        assertEquals(1, prompt.cancelCalls)
        assertEquals(
            SettingsAuthRequirementOption.REQUIRE,
            UserSettings(activity).settingsAuthRequirement,
        )
    }

    @Test
    fun dismissingTheDropdownCancelsAnUnfinishedReauthentication() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeSettingsAuthRequirement()

        click(message(R.string.device_settings_auth_requirement_title))
        expandSettingsAuthDropdown()
        click(message(SettingsAuthRequirementOption.OFF.displayLabelRes))
        click(message(R.string.ui_save))
        val prompt = prompts.single()

        click(message(R.string.ui_cancel))
        prompt.succeed()
        pumpFrames()

        assertEquals(1, prompt.cancelCalls)
        assertEquals(
            SettingsAuthRequirementOption.REQUIRE,
            UserSettings(activity).settingsAuthRequirement,
        )
    }

    @Test
    fun navigatingImmediatelyAfterSavingCancelsReauthentication() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeSettingsAuthRequirement()

        click(message(R.string.device_settings_auth_requirement_title))
        expandSettingsAuthDropdown()
        click(message(SettingsAuthRequirementOption.OFF.displayLabelRes))
        // Trigger Save and leave before the pending-request state is recomposed.
        val save =
            nodes(merged = true).first { node ->
                node.config.getOrNull(SemanticsActions.OnClick) != null &&
                    node.config.getOrNull(SemanticsProperties.Text)?.any {
                        it.text == message(R.string.ui_save)
                    } == true
            }
        assertTrue(
            save.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() ==
                true,
        )
        val pendingPrompt = prompts.single()
        view.setContent { Text("Other destination") }
        pumpFrames()
        pendingPrompt.succeed()

        assertEquals(1, pendingPrompt.cancelCalls)
        assertEquals(
            SettingsAuthRequirementOption.REQUIRE,
            UserSettings(activity).settingsAuthRequirement,
        )
    }

    @Test
    fun pendingPromptSurvivesRecompositionAndRepeatedStartsWithoutDuplicates() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()

        repeat(4) {
            revision.value++
            owner.registry.currentState = Lifecycle.State.CREATED
            owner.registry.currentState = Lifecycle.State.RESUMED
            pumpFrames()
            assertLoading()
        }

        assertEquals(1, prompts.size)
        assertEquals(1, prompts.single().authenticateCalls)
        assertEquals(0, prompts.single().cancelCalls)
        assertEquals(1, owner.registry.observerCount)
    }

    @Test
    fun expiredSuccessDoesNotRenderBeforeStartAndRequestsExactlyOnePromptOnStart() {
        authenticate()
        time += 300_000
        composeWrapper()
        assertLoading()
        assertEquals(1, prompts.size)

        owner.registry.currentState = Lifecycle.State.RESUMED
        pumpFrames()

        assertLoading()
        assertEquals(2, prompts.size)
        assertEquals(1, prompts.last().authenticateCalls)
        assertEquals(0, protectedMounts)
    }

    @Test
    fun expiredSessionAfterStopIsRemovedAndRepromptedOnStart() {
        authenticate()
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        assertProtectedContent()

        owner.registry.currentState = Lifecycle.State.CREATED
        time += 300_000
        owner.registry.currentState = Lifecycle.State.RESUMED
        pumpFrames()

        assertLoading()
        assertEquals(2, prompts.size)
        assertEquals(1, protectedDisposals)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.Q])
    fun expiredSessionAfterPauseIsRemovedAndRepromptedOnResumeWithoutAStartEvent() {
        authenticate()
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        assertProtectedContent()

        owner.registry.currentState = Lifecycle.State.STARTED
        time += 300_000
        owner.registry.currentState = Lifecycle.State.RESUMED
        pumpFrames()

        assertLoading()
        assertEquals(2, prompts.size)
        assertEquals(1, protectedDisposals)
    }

    @Test
    fun unattendedSettingsLocksAtTheDeadlineWithoutANewFrameOrLifecycleEvent() {
        authenticate()
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        assertProtectedContent()

        time += 300_000
        shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.MINUTES)
        pumpFrames()

        assertLoading()
        assertEquals(1, protectedDisposals)
        assertEquals(2, prompts.size)
    }

    @Test
    fun saveFromADialogStillOnScreenAfterExpiryDoesNotWriteTheSetting() {
        authenticate()
        owner.registry.currentState = Lifecycle.State.RESUMED
        val settings = UserSettings(activity)
        view.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                RequireAuthWrapper(navController) {
                    GenericSettingFieldDialog(
                        title = "Refresh",
                        infoText = "",
                        onDismiss = {},
                        onSave = { settings.allowRefresh = false },
                        settingKey = UserSettingsKeys.WebBrowsing.ALLOW_REFRESH,
                        restricted = false,
                    ) {}
                }
            }
        }
        pumpFrames()

        time += 300_000
        click(message(R.string.ui_save))

        assertTrue(settings.allowRefresh)
        assertLoading()
        assertEquals(2, prompts.size)
    }

    @Test
    fun aValidSessionIsRefreshedOnResumeWithoutRemountingOrAnotherPrompt() {
        authenticate()
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        owner.registry.currentState = Lifecycle.State.STARTED
        time += 299_999
        owner.registry.currentState = Lifecycle.State.RESUMED
        pumpFrames()
        assertProtectedContent()

        time++
        revision.value++
        pumpFrames()

        assertProtectedContent()
        assertEquals(1, prompts.size)
        assertEquals(1, protectedMounts)
        assertEquals(0, protectedDisposals)
    }

    @Test
    fun recompositionCannotRenderAnExpiredSuccessOrDuplicateItsReplacementPrompt() {
        authenticate()
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        time += 300_000

        repeat(4) {
            revision.value++
            pumpFrames()
            assertLoading()
        }

        assertEquals(2, prompts.size)
        assertEquals(1, protectedDisposals)
    }

    @Test
    fun noDeviceCredentialsCreateAValidSessionAndRenderProtectedContent() {
        setDeviceInsecure()
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()

        assertEquals(
            AuthenticationManager.AuthenticationResult.AuthenticationNotSet,
            manager.promptResults.value,
        )
        assertProtectedContent()
        assertTrue(prompts.isEmpty())
    }

    @Test
    fun anExpiredUnsecuredSessionCannotRenderUntilStartEstablishesANewSession() {
        setDeviceInsecure()
        manager.showAuthenticationPrompt("Test", "Test")
        time += 300_000
        composeWrapper()
        assertLoading()

        owner.registry.currentState = Lifecycle.State.RESUMED
        pumpFrames()

        assertProtectedContent()
        assertTrue(prompts.isEmpty())
    }

    @Test
    fun anErrorRendersRetryAndCancelAndRecompositionDoesNotRetryIt() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        prompts
            .single()
            .callback
            .onAuthenticationError(
                BiometricPrompt.ERROR_USER_CANCELED,
                "cancelled by user",
            )
        pumpFrames()

        repeat(4) {
            revision.value++
            pumpFrames()
        }
        assertTrue(
            texts().contains(message(R.string.ui_error_value, "cancelled by user")),
        )
        assertTrue(
            texts()
                .containsAll(
                    listOf(message(R.string.ui_retry), message(R.string.ui_cancel)),
                ),
        )
        assertNoProtectedContent()
        assertEquals(1, prompts.size)

        click(message(R.string.ui_retry))
        assertLoading()
        assertEquals(2, prompts.size)
        prompts.last().succeed()
        pumpFrames()
        assertProtectedContent()
    }

    @Test
    fun cancellingAnErrorNavigatesToTheWebviewWithoutGrantingAccess() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        prompts
            .single()
            .callback
            .onAuthenticationError(BiometricPrompt.ERROR_USER_CANCELED, "cancelled")
        pumpFrames()

        click(message(R.string.ui_cancel))

        assertEquals(Screen.WebView.route, navController.currentDestination?.route)
        assertNoProtectedContent()
        assertFalse(manager.hasValidSession())
        assertEquals(1, prompts.size)
    }

    @Test
    fun resumingAfterUserCancellationKeepsTheErrorUntilAnExplicitRetry() {
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()
        owner.registry.currentState = Lifecycle.State.STARTED
        prompts
            .single()
            .callback
            .onAuthenticationError(
                BiometricPrompt.ERROR_USER_CANCELED,
                "cancelled by user",
            )
        pumpFrames()

        owner.registry.currentState = Lifecycle.State.RESUMED
        pumpFrames()

        assertTrue(
            texts().contains(message(R.string.ui_error_value, "cancelled by user")),
        )
        assertNoProtectedContent()
        assertEquals(1, prompts.size)
        click(message(R.string.ui_retry))
        assertLoading()
        assertEquals(2, prompts.size)
    }

    @Test
    fun disposingTheWrapperRemovesItsLifecycleObserverAndDoesNotReprompt() {
        composeWrapper()
        assertEquals(1, owner.registry.observerCount)

        showWrapper.value = false
        pumpFrames()
        assertEquals(0, owner.registry.observerCount)
        owner.registry.currentState = Lifecycle.State.RESUMED
        pumpFrames()

        assertTrue(prompts.isEmpty())
        assertNoProtectedContent()
    }

    @Test
    fun replacingTheLifecycleOwnerRemovesTheOldObserverAndStartsOnlyOnePrompt() {
        composeWrapper()
        val replacement =
            WrapperLifecycleOwner().apply {
                registry.currentState = Lifecycle.State.CREATED
            }
        currentOwner.value = replacement
        pumpFrames()

        assertEquals(0, owner.registry.observerCount)
        assertEquals(1, replacement.registry.observerCount)
        owner.registry.currentState = Lifecycle.State.RESUMED
        pumpFrames()
        assertTrue(prompts.isEmpty())

        replacement.registry.currentState = Lifecycle.State.RESUMED
        pumpFrames()
        assertLoading()
        assertEquals(1, prompts.size)
    }

    @Test
    fun aPendingCustomPasswordCannotRenderProtectedContentUntilItSucceeds() {
        UserSettings(activity).customAuthPassword = "secret"
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeWrapper()

        assertLoading()
        assertTrue(manager.showCustomAuth.value)
        repeat(3) {
            revision.value++
            pumpFrames()
        }
        assertLoading()
        manager.customAuthSuccess(manager.customAuthRequest.value)
        pumpFrames()

        assertProtectedContent()
        assertFalse(manager.showCustomAuth.value)
        assertTrue(prompts.isEmpty())
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Config(sdk = [Build.VERSION_CODES.M, Build.VERSION_CODES.P])
    @Test
    fun numericCustomPasswordKeepsItsKeypadAndSubmitsFromImeDone() {
        UserSettings(activity).customAuthPassword = "0042"
        manager.showAuthenticationPrompt("Test", "Test")
        var inputType: Int? = null
        var imeAction: Int? = null
        view.setContent {
            InterceptPlatformTextInput(
                interceptor = { request, nextHandler ->
                    val info = EditorInfo()
                    request.createInputConnection(info)
                    inputType = info.inputType
                    imeAction = info.imeOptions and EditorInfo.IME_MASK_ACTION
                    nextHandler.startInputMethod(request)
                },
            ) {
                CustomAuthPasswordDialog()
            }
        }
        pumpFrames()

        val editor =
            nodes(merged = true).single { SemanticsActions.SetText in it.config }
        assertTrue(SemanticsProperties.Password in editor.config)
        assertEquals(
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            inputType,
        )
        assertEquals(EditorInfo.IME_ACTION_DONE, imeAction)
        assertTrue(
            editor.config[SemanticsActions.SetText]
                .action
                ?.invoke(AnnotatedString("0042")) == true,
        )
        pumpFrames()
        val currentEditor =
            nodes(merged = true).single { SemanticsActions.SetText in it.config }
        assertEquals(
            "••••",
            currentEditor.config[SemanticsProperties.EditableText].text,
        )
        assertFalse(manager.hasValidSession())
        assertTrue(
            currentEditor.config[SemanticsActions.OnImeAction].action?.invoke() ==
                true,
        )
        pumpFrames()

        assertTrue(manager.hasValidSession())
        assertFalse(manager.showCustomAuth.value)
    }

    private fun composeWrapper() {
        view.setContent {
            val value = revision.value
            CompositionLocalProvider(
                LocalLifecycleOwner provides currentOwner.value,
            ) {
                if (showWrapper.value) {
                    RequireAuthWrapper(navController) {
                        DisposableEffect(Unit) {
                            protectedMounts++
                            onDispose { protectedDisposals++ }
                        }
                        Text("Protected settings $value")
                    }
                }
            }
        }
        pumpFrames()
    }

    private fun composeSettingsAuthRequirement() {
        authenticateSettingsEditorIfRequired()
        view.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides currentOwner.value,
            ) {
                SettingsAuthRequirementSetting()
            }
        }
        pumpFrames()
    }

    private fun composeCustomPasswordSetting() {
        authenticateSettingsEditorIfRequired()
        view.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides currentOwner.value,
            ) {
                CustomAuthPasswordSetting()
            }
        }
        pumpFrames()
    }

    private fun composeImportDialog() {
        authenticateSettingsEditorIfRequired()
        view.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides currentOwner.value,
            ) {
                ImportSettingsDialog(showDialog = true, onDismiss = {})
            }
        }
        pumpFrames()
    }

    private fun authenticateSettingsEditorIfRequired() {
        val settings = UserSettings(activity)
        if (
            settings.settingsAuthRequirement ==
                SettingsAuthRequirementOption.REQUIRE && !manager.hasValidSession()
        ) {
            manager.showAuthenticationPrompt("Settings", "Open settings")
            if (settings.customAuthPassword.isEmpty()) {
                prompts.removeLast().succeed()
            } else {
                manager.customAuthSuccess(manager.customAuthRequest.value)
            }
            assertTrue(manager.hasValidSession())
        }
    }

    private fun enterImportText(text: String) {
        val editable =
            nodes(merged = true).first { node ->
                node.config.getOrNull(SemanticsActions.SetText) != null
            }
        assertTrue(
            editable.config
                .getOrNull(SemanticsActions.SetText)
                ?.action
                ?.invoke(AnnotatedString(text)) == true,
        )
        pumpFrames()
    }

    private fun authenticate() {
        manager.showAuthenticationPrompt("Test", "Test")
        prompts.last().succeed()
        assertTrue(manager.hasValidSession())
    }

    private fun setDeviceInsecure() {
        val keyguard =
            activity.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(keyguard).setIsDeviceSecure(false)
    }

    private fun assertProtectedContent() {
        assertTrue(manager.hasValidSession())
        assertEquals(1, protectedMounts - protectedDisposals)
        assertTrue(texts().any { it.startsWith("Protected settings ") })
        assertFalse(
            texts().contains(message(R.string.ui_waiting_for_authentication)),
        )
    }

    private fun assertUnprotectedSettingsVisible() {
        assertFalse(manager.hasValidSession())
        assertEquals(1, protectedMounts - protectedDisposals)
        assertTrue(texts().any { it.startsWith("Protected settings ") })
    }

    private fun assertNoProtectedContent() {
        assertEquals(0, protectedMounts - protectedDisposals)
        assertFalse(texts().any { it.startsWith("Protected settings ") })
    }

    private fun assertLoading() {
        assertNoProtectedContent()
        assertTrue(texts().contains(message(R.string.ui_waiting_for_authentication)))
    }

    private fun message(id: Int, vararg args: Any) = activity.getString(id, *args)

    private fun texts(): List<String> =
        nodes().mapNotNull { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") {
                it.text
            }
        }

    private fun click(text: String) {
        val node =
            nodes(merged = true).first { node ->
                node.config.getOrNull(SemanticsActions.OnClick) != null &&
                    node.config.getOrNull(SemanticsProperties.Text)?.any {
                        it.text == text
                    } == true
            }
        val action = node.config.getOrNull(SemanticsActions.OnClick)?.action
        assertTrue(
            "Missing or rejected click action for $text",
            action?.invoke() == true,
        )
        pumpFrames()
    }

    private fun expandSettingsAuthDropdown(
        currentText: String =
            message(R.string.option_display_unlock_auth_requirement_option_require),
    ) {
        val node =
            nodes(merged = true).last { node ->
                node.config.getOrNull(SemanticsActions.OnClick) != null &&
                    node.config.getOrNull(SemanticsProperties.Text)?.any {
                        it.text == currentText
                    } == true
            }
        assertTrue(
            node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() ==
                true,
        )
        pumpFrames()
    }

    private fun nodes(merged: Boolean = false): List<SemanticsNode> =
        roots
            .filter { it.view.isAttachedToWindow }
            .flatMap { root ->
                root.measureAndLayoutForTest()
                root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = merged)
            }

    private fun pumpFrames() {
        // Drive recomposition and animation explicitly, without an idle wait on
        // the loading spinner's infinite animation or a real frame scheduler.
        repeat(6) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            frameNanos += 16_000_000L
            frameClock.sendFrame(frameNanos)
            shadowOf(Looper.getMainLooper()).idle()
            view.measure(
                View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 480, 1000)
            roots
                .filter { it.view.isAttachedToWindow }
                .forEach {
                    it.measureAndLayoutForTest()
                }
        }
    }

    private class RecordingPrompt(
        val callback: BiometricPrompt.AuthenticationCallback,
    ) : AuthenticationManager.AuthenticationPrompt {
        var authenticateCalls = 0
        var cancelCalls = 0
        lateinit var info: BiometricPrompt.PromptInfo

        override fun authenticate(info: BiometricPrompt.PromptInfo) {
            this.info = info
            authenticateCalls++
        }

        override fun cancelAuthentication() {
            cancelCalls++
        }

        fun succeed() {
            callback.onAuthenticationSucceeded(
                ReflectionHelpers.callConstructor(
                    BiometricPrompt.AuthenticationResult::class.java,
                    ReflectionHelpers.ClassParameter.from(
                        BiometricPrompt.CryptoObject::class.java,
                        null,
                    ),
                    ReflectionHelpers.ClassParameter.from(
                        Int::class.javaPrimitiveType!!,
                        BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC,
                    ),
                ),
            )
        }
    }
}

class AuthWrapperTestActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(androidx.appcompat.R.style.Theme_AppCompat)
        super.onCreate(savedInstanceState)
    }
}

private class WrapperLifecycleOwner : LifecycleOwner {
    val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle = registry
}
