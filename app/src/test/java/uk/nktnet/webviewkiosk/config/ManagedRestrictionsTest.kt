package uk.nktnet.webviewkiosk.config

import android.app.Application
import android.app.Service
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.RestrictionsManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import androidx.core.net.toUri
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.lifecycle.lifecycleScope
import com.hivemq.client.mqtt.MqttClientState
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowRestrictionsManager
import org.robolectric.util.ReflectionHelpers
import org.unifiedpush.android.connector.data.PublicKeySet
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import uk.nktnet.webviewkiosk.Android6KioskActivity
import uk.nktnet.webviewkiosk.HomeActivity
import uk.nktnet.webviewkiosk.MainActivity
import uk.nktnet.webviewkiosk.WebviewKioskAdminReceiver
import uk.nktnet.webviewkiosk.config.option.SslErrorModeOption
import uk.nktnet.webviewkiosk.config.option.UnlockAuthRequirementOption
import uk.nktnet.webviewkiosk.config.unifiedpush.UnifiedPushEndpoint
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.DeviceOwnerManager
import uk.nktnet.webviewkiosk.managers.MqttManager
import uk.nktnet.webviewkiosk.managers.UnifiedPushManager
import uk.nktnet.webviewkiosk.services.MqttForegroundService
import uk.nktnet.webviewkiosk.services.UnifiedPushService
import uk.nktnet.webviewkiosk.utils.applyLockTaskFeatures
import uk.nktnet.webviewkiosk.utils.requestManualLock
import uk.nktnet.webviewkiosk.utils.updateDeviceSettings
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartup
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartupGate
import uk.nktnet.webviewkiosk.utils.webview.currentSslErrorMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], shadows = [BlockingRestrictionsShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ManagedRestrictionsTest {
    private lateinit var app: Application
    private lateinit var store: ManagedRestrictions
    private val key =
        UserSettingsKeys.WebEngine.ALLOW_UNIVERSAL_ACCESS_FROM_FILE_URLS

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        store = ManagedRestrictions.get(app)
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
    }

    @After
    fun tearDown() {
        BlockingRestrictionsShadow.onRead = null
        WebViewStartup.setGateForTests(null)
    }

    @Test
    fun slowRefreshDoesNotBlockAnySettingsGetterOrAllowManagedWrites() {
        val settings = UserSettings(app)
        settings.allowUniversalAccessFromFileURLs = true
        BlockingRestrictionsShadow.onRead = { restricted(false) }
        runBlocking { store.refresh() }

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        BlockingRestrictionsShadow.onRead = {
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            restricted(true)
        }
        try {
            store.requestRefresh()
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            // Multiple delegates and an entire export use the same in-memory
            // snapshot while Android's restriction service is stalled.
            repeat(20) {
                assertTrue(settings.isRestricted(key))
                assertFalse(settings.allowUniversalAccessFromFileURLs)
                assertFalse(UserSettings(app).exportJson().getBoolean(key))
            }
            settings.allowUniversalAccessFromFileURLs = false
            val local = SettingsStores.get(app).user.snapshot
            assertEquals(true, local.valueOrNull(booleanPreferencesKey(key)))
            assertEquals(1, calls.get())

            var processed = false
            Handler(Looper.getMainLooper()).post { processed = true }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(processed)
        } finally {
            release.countDown()
        }
        awaitMainThreadCondition { settings.allowUniversalAccessFromFileURLs }
    }

    @Test
    fun supersededReadIsNotPublishedBeforeNewerBroadcastConfiguration() {
        val settings = UserSettings(app)
        BlockingRestrictionsShadow.onRead = { restricted(false) }
        runBlocking { store.refresh() }
        shadowOf(Looper.getMainLooper()).idle()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val notifications = mutableListOf<Boolean>()
        val binding = store.observeChanges {
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            notifications.add(settings.allowUniversalAccessFromFileURLs)
        }
        BlockingRestrictionsShadow.onRead = {
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                restricted(true)
            } else {
                restricted(false)
            }
        }
        try {
            store.requestRefresh()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            app.sendBroadcast(
                Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED)
                    .setPackage(app.packageName),
            )
            shadowOf(Looper.getMainLooper()).idle()
            release.countDown()
            runBlocking { store.awaitCurrent() }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, calls.get())
            assertFalse(settings.allowUniversalAccessFromFileURLs)
            assertTrue(notifications.isEmpty())
        } finally {
            release.countDown()
            binding.close()
        }
    }

    @Test
    fun aQueuedNotificationBelongsOnlyToCurrentSubscribersAtPublication() {
        val settings = UserSettings(app)
        BlockingRestrictionsShadow.onRead = { restricted(false) }
        // A second refresh ensures the first notification has been queued before
        // the main looper drains it.
        runBlocking {
            store.refresh()
            store.refresh()
        }
        shadowOf(Looper.getMainLooper()).idle()

        val activeNotifications = mutableListOf<Boolean>()
        val closedNotifications = mutableListOf<Boolean>()
        val lateNotifications = mutableListOf<Boolean>()
        val active = store.observeChanges {
            activeNotifications.add(settings.allowUniversalAccessFromFileURLs)
        }
        val closed = store.observeChanges {
            closedNotifications.add(settings.allowUniversalAccessFromFileURLs)
        }
        var late: AutoCloseable? = null
        try {
            BlockingRestrictionsShadow.onRead = { restricted(true) }
            runBlocking { store.refresh() }
            late = store.observeChanges {
                lateNotifications.add(settings.allowUniversalAccessFromFileURLs)
            }
            closed.close()

            // No new changes, but the previous main-thread notification has
            // definitely been posted before this refresh completes.
            runBlocking { store.refresh() }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(true), activeNotifications)
            assertTrue(closedNotifications.isEmpty())
            assertTrue(lateNotifications.isEmpty())
        } finally {
            active.close()
            closed.close()
            late?.close()
        }
    }

    @Test
    fun failedRefreshRetainsManagedValuesAndRecovers() {
        val settings = UserSettings(app)
        BlockingRestrictionsShadow.onRead = { restricted(false) }
        runBlocking { store.refresh() }
        val failed = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            failed.countDown()
            error("Restrictions service unavailable")
        }
        store.requestRefresh()
        assertTrue(failed.await(5, TimeUnit.SECONDS))
        assertTrue(settings.isRestricted(key))
        assertFalse(settings.allowUniversalAccessFromFileURLs)

        BlockingRestrictionsShadow.onRead = { Bundle() }
        runBlocking { store.refresh() }
        assertFalse(settings.isRestricted(key))
    }

    @Test
    fun coldLaunchLocksBeforeAdmissionWhenTheFirstReadCapturedDisabled() {
        checkColdLaunchLock(initial = false, enabled = true)
    }

    @Test
    fun coldLaunchDoesNotLockWhenTheFirstReadCapturedEnabled() {
        checkColdLaunchLock(initial = true, enabled = false)
    }

    @Test
    fun coldLaunchStillLocksAfterAnUnchangedRead() {
        checkColdLaunchLock(initial = true, enabled = true)
    }

    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    private fun checkColdLaunchLock(initial: Boolean, enabled: Boolean) {
        val policy = app.getSystemService(DevicePolicyManager::class.java)
        shadowOf(policy)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        fun settings(value: Boolean) =
            Bundle().apply {
                putBoolean(UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH, value)
            }
        ManagedRestrictions.closeForTest(app)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            val captured = settings(initial)
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            captured
        }
        store = ManagedRestrictions.get(app)
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            BlockingRestrictionsShadow.onRead = { settings(enabled) }
            val activity = controller.create().start().resume().get()
            activity.onWindowFocusChanged(true)
            assertFalse(store.isReady)
            assertFalse(activity.launchLockReady)
            release.countDown()
            awaitMainThreadCondition { activity.launchLockReady }
            // A later notification cannot undo a stale launch decision.
            assertEquals(enabled, shadowOf(activity).isLockTask)
            assertEquals(enabled, UserSettings(app).lockOnLaunch)
            runBlocking { store.refresh() }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(enabled, shadowOf(activity).isLockTask)
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun warmLaunchHonoursLockEnabledByAnInFlightManagedRefresh() {
        checkWarmLaunchLock(enabled = true, refresh = LaunchRefresh.IN_FLIGHT)
    }

    @Test
    fun firstResumeChecksForNewLockPolicyBeforeTheBroadcastArrives() {
        checkWarmLaunchLock(enabled = true, refresh = LaunchRefresh.START)
    }

    @Test
    fun warmLaunchDoesNotLockUsingAStaleEnabledValue() {
        checkWarmLaunchLock(enabled = false, refresh = LaunchRefresh.IN_FLIGHT)
    }

    @Test
    fun resumeChecksForLockEnabledAfterTheStartReadBegan() {
        checkWarmLaunchLock(enabled = true, refresh = LaunchRefresh.RESUME)
    }

    @Test
    fun resumeChecksForLockDisabledAfterTheStartReadBegan() {
        checkWarmLaunchLock(enabled = false, refresh = LaunchRefresh.RESUME)
    }

    private enum class LaunchRefresh {
        IN_FLIGHT,
        START,
        RESUME,
    }

    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    private fun checkWarmLaunchLock(
        enabled: Boolean,
        refresh: LaunchRefresh,
    ) {
        val policy = app.getSystemService(DevicePolicyManager::class.java)
        shadowOf(policy)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        fun settings(lock: Boolean) =
            Bundle().apply {
                putBoolean(UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH, lock)
            }
        BlockingRestrictionsShadow.onRead = { settings(!enabled) }
        runBlocking { store.refresh() }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            val captured =
                if (refresh == LaunchRefresh.RESUME) {
                    settings(!enabled)
                } else {
                    settings(enabled)
                }
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            captured
        }
        if (refresh == LaunchRefresh.IN_FLIGHT) {
            store.requestRefresh()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
        }
        val controller =
            Robolectric.buildActivity(MainActivity::class.java).create().start()
        val activity = controller.get()
        try {
            if (refresh != LaunchRefresh.IN_FLIGHT) {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
            }
            if (refresh == LaunchRefresh.RESUME) {
                // The start read has captured the old value and is still
                // blocked. Only a later read can see the policy change.
                BlockingRestrictionsShadow.onRead = { settings(enabled) }
            }
            controller.resume()
            activity.onWindowFocusChanged(true)
            awaitMainThreadCondition {
                ReflectionHelpers.getField(activity, "ownerReadyForLock")
            }
            // A delayed refresh may outlast the policy timeout. Keep processing
            // main-thread work without starting the old lock or admitting content.
            shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
            assertFalse(activity.launchLockReady)
            assertFalse(shadowOf(activity).isLockTask)
            assertNull(ReflectionHelpers.getField<Job?>(activity, "launchLockJob"))

            release.countDown()
            awaitMainThreadCondition { activity.launchLockReady }
            assertEquals(enabled, UserSettings(app).lockOnLaunch)
            assertEquals(enabled, shadowOf(activity).isLockTask)
            if (enabled) {
                activity.stopLockTask()
                activity.onWindowFocusChanged(false)
                controller.pause().resume()
                runBlocking { store.awaitCurrent() }
                activity.onWindowFocusChanged(true)
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(activity.launchLockReady)
                assertFalse(shadowOf(activity).isLockTask)
            }
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun ownerPreparationCannotRestoreHomeDuringManagedRemoval() {
        checkDeferredHomeFeature(enabled = false)
    }

    @Test
    fun ownerPreparationAppliesHomeAfterAnUnchangedRefresh() {
        checkDeferredHomeFeature(enabled = true)
    }

    private fun checkDeferredHomeFeature(enabled: Boolean) {
        val policy = app.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        shadowOf(policy).setDeviceOwner(admin)
        val home = DevicePolicyManager.LOCK_TASK_FEATURE_HOME
        fun settings(value: Boolean) =
            Bundle().apply {
                putBoolean(UserSettingsKeys.Device.Owner.LockTaskFeature.HOME, value)
            }
        BlockingRestrictionsShadow.onRead = { settings(true) }
        runBlocking { store.refresh() }
        policy.setLockTaskPackages(admin, arrayOf(app.packageName))
        policy.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            settings(enabled)
        }
        store.requestRefresh()
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val activity = controller.create().start().resume().get()
            awaitMainThreadCondition {
                ReflectionHelpers.getField(activity, "ownerReadyForLock")
            }
            assertFalse(store.isCurrent)
            assertEquals(0, policy.getLockTaskFeatures(admin) and home)
            release.countDown()
            awaitMainThreadCondition {
                store.isCurrent &&
                    ReflectionHelpers.getField<Job>(activity, "deviceOwnerInitJob")
                        .isCompleted
            }
            assertEquals(enabled, UserSettings(app).lockTaskFeatureHome)
            assertEquals(enabled, policy.getLockTaskFeatures(admin) and home != 0)
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun ownerSetupCannotReportSuccessAfterAnIdenticalRefreshSkippedHome() {
        val policy = app.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        val home = DevicePolicyManager.LOCK_TASK_FEATURE_HOME
        shadowOf(policy).setDeviceOwner(admin)
        policy.setLockTaskPackages(admin, arrayOf(app.packageName))
        policy.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
        UserSettings(app).lockTaskFeatureHome = true
        awaitMainThreadResult { DeviceOwnerManager.init(app) }
        val approved =
            store.captureConfigurationApproval(requireUninterrupted = true)
        // A routine message delivery check does not interrupt owner setup.
        runBlocking { store.awaitRevision(store.requestDeliveryCheck()) }
        assertTrue(approved())
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            check(release.await(10, TimeUnit.SECONDS))
            Bundle()
        }
        try {
            store.requestRefresh()
            awaitMainThreadResult {
                DeviceOwnerManager.withPolicy {
                    applyLockTaskFeatures(app, approved)
                }
            }
            assertEquals(0, policy.getLockTaskFeatures(admin) and home)
        } finally {
            release.countDown()
        }
        // The same policy is current again before the worker checks completion.
        runBlocking { store.awaitCurrent() }
        assertFalse("Owner preparation must retry the missed write", approved())
        val retry = store.captureConfigurationApproval(requireUninterrupted = true)
        awaitMainThreadResult {
            DeviceOwnerManager.withPolicy { applyLockTaskFeatures(app, retry) }
        }
        assertTrue(retry())
        assertEquals(home, policy.getLockTaskFeatures(admin) and home)
    }

    @Test
    fun manualLockAppliesHomeChangeDuringAnUnchangedRefresh() {
        checkHomeEdit(importing = false, holdRead = true)
    }

    @Test
    fun importedHomeChangeReachesAndroidAfterAnUnchangedRefresh() {
        checkHomeEdit(importing = true, holdRead = true)
    }

    @Test
    fun manualLockAppliesHomeChangeAfterACompletedRefresh() {
        checkHomeEdit(importing = false, holdRead = false)
    }

    @Test
    fun importedHomeChangeReachesAndroidAfterACompletedRefresh() {
        checkHomeEdit(importing = true, holdRead = false)
    }

    class FeatureLockActivity : MainActivity() {
        val flagsAtLock = mutableListOf<Int>()

        override fun startLockTask() {
            val admin = ComponentName(this, WebviewKioskAdminReceiver::class.java)
            flagsAtLock +=
                getSystemService(DevicePolicyManager::class.java)
                    .getLockTaskFeatures(admin)
            super.startLockTask()
        }
    }

    private fun checkHomeEdit(importing: Boolean, holdRead: Boolean) {
        val policy = app.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        val home = DevicePolicyManager.LOCK_TASK_FEATURE_HOME
        shadowOf(policy).setDeviceOwner(admin)
        policy.setLockTaskPackages(admin, arrayOf(app.packageName))
        val settings = UserSettings(app)
        settings.lockOnLaunch = false
        settings.lockTaskFeatureHome = true
        val controller =
            Robolectric.buildActivity(FeatureLockActivity::class.java)
                .create()
                .start()
                .resume()
        val activity = controller.get()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            awaitMainThreadCondition {
                activity.launchLockReady &&
                    store.isCurrent &&
                    MqttManager.getState() == MqttClientState.DISCONNECTED &&
                    ReflectionHelpers.getField<Job>(activity, "deviceOwnerInitJob")
                        .isCompleted
            }
            assertEquals(home, policy.getLockTaskFeatures(admin) and home)
            if (!importing) {
                settings.lockTaskFeatureHome = false
            }
            BlockingRestrictionsShadow.onRead = {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                Bundle()
            }
            controller.pause().resume()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            if (!holdRead) {
                release.countDown()
                runBlocking { store.awaitCurrent() }
            }
            val subscriptions =
                ReflectionHelpers.getField<MutableStateFlow<*>>(store, "current")
                    .subscriptionCount
            val previous = subscriptions.value
            val action =
                if (importing) {
                    val key = UserSettingsKeys.Device.Owner.LockTaskFeature.HOME
                    runBlocking {
                        assertTrue(settings.importJson("""{"$key":false}"""))
                    }
                    activity.lifecycleScope.launch { updateDeviceSettings(activity) }
                } else {
                    activity.lifecycleScope.requestManualLock(
                        activity,
                        activity::isApplicationEventHost,
                    )
                }
            if (holdRead) {
                // Wait for the action to suspend or finish. Releasing the read
                // as soon as an owner job is enqueued can hide the lost write.
                awaitMainThreadCondition {
                    action.isCompleted || subscriptions.value > previous
                }
                // The policy worker must remain available to other callers.
                awaitMainThreadResult { DeviceOwnerManager.withPolicy {} }
                assertFalse(action.isCompleted)
                assertTrue(activity.flagsAtLock.isEmpty())
                assertEquals(home, policy.getLockTaskFeatures(admin) and home)
                release.countDown()
            }
            awaitMainThreadCondition { store.isCurrent && action.isCompleted }
            assertFalse(action.isCancelled)
            assertFalse(settings.lockTaskFeatureHome)
            assertEquals(0, policy.getLockTaskFeatures(admin) and home)
            if (importing) {
                assertTrue(activity.flagsAtLock.isEmpty())
            } else {
                assertEquals(0, activity.flagsAtLock.single() and home)
            }
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun launcherTapPreservesColdStartLinkUntilSettingsLoad() {
        checkColdStartLink(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            "https://example.com/original",
        )
    }

    @Test
    fun newerLinkReplacesColdStartLinkBeforeSettingsLoad() {
        val replacement = "https://example.com/new"
        checkColdStartLink(
            Intent(Intent.ACTION_VIEW, replacement.toUri()),
            replacement,
        )
    }

    @Test
    fun incomingPlainTextCannotDiscardPendingColdStartLink() {
        checkColdStartLink(
            Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, "A note without a URL"),
            "https://example.com/original",
        )
    }

    @Test
    fun emptyViewCannotDiscardPendingColdStartLink() {
        checkColdStartLink(
            Intent(Intent.ACTION_VIEW),
            "https://example.com/original",
        )
    }

    @Test
    fun disabledHomeCannotDiscardPendingColdStartLink() {
        UserSettings(app).allowGoHome = false
        checkColdStartLink(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            "https://example.com/original",
        )
    }

    @Test
    fun enabledHomeReplacesPendingColdStartLink() {
        val homepage = "https://example.com/home"
        UserSettings(app).apply {
            allowGoHome = true
            homeUrl = homepage
        }
        checkColdStartLink(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            homepage,
        )
    }

    @Test
    fun externalStoragePreparationDoesNotRunOnTheActivityThread() {
        val controller =
            Robolectric.buildActivity(StoragePreparationActivity::class.java)
                .create()
        val activity = controller.get()
        try {
            awaitMainThreadCondition { activity.preparedOnMain != null }
            assertEquals(false, activity.preparedOnMain)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun newLinkAfterHomeWinsWhileSettingsLoad() {
        UserSettings(app).allowGoHome = true
        val url = "https://example.com/after-home"
        checkColdStartLink(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            url,
            followUp = Intent(Intent.ACTION_VIEW, url.toUri()),
        )
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.M],
        shadows = [BlockingRestrictionsShadow::class],
    )
    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    fun privateKioskLockSurvivesASecondIntentWhileSettingsLoad() {
        UserSettings(app).lockOnLaunch = false
        val replacement = "https://example.com/private"
        checkColdStartLink(
            Intent(Intent.ACTION_MAIN)
                .putExtra(Constants.INTENT_ANDROID6_LOCK_TASK, true),
            replacement,
            followUp = Intent(Intent.ACTION_VIEW, replacement.toUri()),
            host = Android6KioskActivity::class.java,
        ) { activity ->
            awaitMainThreadCondition { shadowOf(activity).isLockTask }
            activity.stopLockTask()
        }
    }

    @Test
    fun pendingHomeSurvivesRecreationDuringInitialPolicyRead() {
        UserSettings(app).apply {
            allowGoHome = true
            homeUrl = "https://example.com/home"
        }
        checkColdStartLink(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            "https://example.com/home",
            recreate = true,
        )
    }

    @Test
    fun initialHomeSurvivesRecreationDuringInitialPolicyRead() {
        UserSettings(app).apply {
            allowGoHome = true
            homeUrl = "https://example.com/home"
        }
        checkColdStartLink(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            "https://example.com/home",
            original = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            recreate = true,
        )
    }

    @Test
    fun disabledHomeKeepsLatestLinkAcrossColdRecreation() {
        UserSettings(app).allowGoHome = false
        val replacement = "https://example.com/new"
        checkColdStartLink(
            Intent(Intent.ACTION_VIEW, replacement.toUri()),
            replacement,
            followUp = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            recreate = true,
        )
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.M],
        shadows = [BlockingRestrictionsShadow::class],
    )
    @Suppress(
        "DEPRECATION",
    ) // Robolectric exposes lock task state through this flag.
    fun pendingPrivateLockSurvivesRecreationDuringInitialPolicyRead() {
        UserSettings(app).lockOnLaunch = false
        checkColdStartLink(
            Intent(Intent.ACTION_MAIN)
                .putExtra(Constants.INTENT_ANDROID6_LOCK_TASK, true),
            "https://example.com/original",
            host = Android6KioskActivity::class.java,
            recreate = true,
        ) { activity ->
            awaitMainThreadCondition { shadowOf(activity).isLockTask }
            activity.stopLockTask()
        }
    }

    @Test
    fun homeTaskCannotConsumeTheBrowsersPendingLinkWhenGoHomeIsDisabled() {
        checkHomeDuringBrowserLaunch(allowGoHome = false)
    }

    @Test
    fun homeTaskCannotClearTheBrowsersPendingLinkWhenGoHomeIsEnabled() {
        checkHomeDuringBrowserLaunch(allowGoHome = true)
    }

    @Test
    fun openingALocalFileInHomeLeavesTheBrowsersPendingLinkAlone() {
        checkHomeDuringBrowserLaunch(
            allowGoHome = true,
            localFile =
                "https://appassets.androidplatform.net/web-content-files/plan.pdf",
        )
    }

    private fun checkHomeDuringBrowserLaunch(
        allowGoHome: Boolean,
        localFile: String? = null,
    ) {
        val homepage = "https://example.com/home"
        UserSettings(app).apply {
            this.allowGoHome = allowGoHome
            resetOnLaunch = false
            homeUrl = homepage
        }
        val link = "https://example.com/pending"
        val browser = startBrowserTask(link)
        // HOME has a different task affinity. Switch before the provider is ready.
        browser.pause().stop()
        val home = startHomeTask()
        val homeUrl =
            try {
                assertTrue(home.get().isApplicationEventHost())
                awaitMainThreadCondition { home.get().launchLockReady }
                localFile?.let(home.get()::queueLocalFile)
                home.get().consumeWebViewStartUrl()
            } finally {
                home.pause().stop().destroy()
            }
        browser.start().resume()
        try {
            assertEquals(localFile ?: homepage.takeIf { allowGoHome }, homeUrl)
            assertTrue(browser.get().isApplicationEventHost())
            assertEquals(link, browser.get().consumeWebViewStartUrl())
            assertNull(browser.get().consumeWebViewStartUrl())
        } finally {
            browser.pause().stop().destroy()
        }
    }

    @Test
    fun finishingBeforeWebViewStartupDoesNotReplayTheLinkInANewTask() {
        val first = startBrowserTask("https://example.com/old")
        first.get().finish()
        first.pause().stop().destroy()
        val next = startBrowserTask()
        try {
            assertNull(next.get().consumeWebViewStartUrl())
        } finally {
            next.pause().stop().destroy()
        }
    }

    @Test
    fun browserThatNeverResumesLeavesTheLegacyLinkOnDisk() {
        val link = "https://example.com/pending"
        SystemSettings(app).intentUrl = link
        runBlocking { SettingsStores.get(app).system.awaitWrites() }
        val browser =
            Robolectric.buildActivity(MainActivity::class.java).create().start()
        try {
            awaitMainThreadCondition { store.isCurrent }
        } finally {
            browser.stop().destroy()
        }
        runBlocking {
            ManagedRestrictions.closeForTest(app)
            SettingsStores.closeForTest(app)
            store = ManagedRestrictions.get(app)
            store.awaitReady()
        }
        assertEquals(link, SystemSettings(app).intentUrl)
        val next = startBrowserTask()
        try {
            awaitMainThreadCondition { next.get().launchLockReady }
            assertEquals(link, next.get().consumeWebViewStartUrl())
            assertNull(next.get().consumeWebViewStartUrl())
        } finally {
            next.pause().stop().destroy()
        }
    }

    @Test
    fun pendingLinkFromThePreviousReleaseIsConsumedOnceAfterUpgrade() {
        val legacy = "https://example.com/legacy"
        val storage = SystemSettings(app)
        storage.intentUrl = legacy
        UserSettings(app).allowGoHome = false
        val home = startHomeTask()
        try {
            assertNull(home.get().consumeWebViewStartUrl())
        } finally {
            home.pause().stop().destroy()
        }
        val browser = startBrowserTask()
        try {
            awaitMainThreadCondition {
                storage.intentUrl.isEmpty() && browser.get().launchLockReady
            }
            assertEquals(legacy, browser.get().consumeWebViewStartUrl())
            assertNull(browser.get().consumeWebViewStartUrl())
            assertEquals("", storage.intentUrl)
        } finally {
            browser.pause().stop().destroy()
        }
    }

    @Test
    fun failedLegacyLinkCleanupLetsTheKioskStartWithoutOpeningTheLink() {
        val storage = SystemSettings(app)
        val link = "https://example.com/legacy"
        storage.intentUrl = link
        runBlocking { SettingsStores.get(app).system.awaitWrites() }
        val file = app.preferencesDataStoreFile(SystemSettings.PREFS_NAME)
        val backup = file.resolveSibling("browser-settings")
        check(file.renameTo(backup))
        try {
            check(file.mkdir())
            val browser = startBrowserTask()
            try {
                awaitMainThreadCondition { browser.get().launchLockReady }
                assertNull(browser.get().consumeWebViewStartUrl())
                assertEquals(link, storage.intentUrl)
            } finally {
                browser.pause().stop().destroy()
            }
        } finally {
            check(file.delete())
            check(backup.renameTo(file))
        }
        val retry = startBrowserTask()
        try {
            awaitMainThreadCondition { retry.get().launchLockReady }
            assertEquals(link, retry.get().consumeWebViewStartUrl())
            assertNull(retry.get().consumeWebViewStartUrl())
        } finally {
            retry.pause().stop().destroy()
        }
    }

    @Test
    fun recreatingTheBrowserDuringLegacyLinkCleanupKeepsOneLaunch() {
        val link = "https://example.com/pending"
        val storage = SystemSettings(app)
        storage.intentUrl = link
        runBlocking { SettingsStores.get(app).system.awaitWrites() }
        val original =
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val first = startBrowserTask()
        val browser = restoreHost(first, MainActivity::class.java, original)
        try {
            awaitMainThreadCondition {
                storage.intentUrl.isEmpty() && browser.get().launchLockReady
            }
            assertEquals(link, browser.get().consumeWebViewStartUrl())
            assertNull(browser.get().consumeWebViewStartUrl())
        } finally {
            browser.pause().stop().destroy()
        }
    }

    @Test
    fun newLaunchReplacesThePreviousReleasesPendingLink() {
        val storage = SystemSettings(app)
        storage.intentUrl = "https://example.com/legacy"
        val latest = "https://example.com/fresh"
        val browser = startBrowserTask(latest)
        try {
            awaitMainThreadCondition {
                storage.intentUrl.isEmpty() && browser.get().launchLockReady
            }
            assertEquals(latest, browser.get().consumeWebViewStartUrl())
            assertNull(browser.get().consumeWebViewStartUrl())
            assertEquals("", storage.intentUrl)
        } finally {
            browser.pause().stop().destroy()
        }
    }

    private fun startBrowserTask(
        url: String? = null,
    ): ActivityController<MainActivity> {
        val launch =
            if (url == null) {
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            } else {
                Intent(Intent.ACTION_VIEW, url.toUri())
            }
        return Robolectric.buildActivity(MainActivity::class.java, launch)
            .create()
            .start()
            .resume()
    }

    private fun startHomeTask(): ActivityController<HomeActivity> {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return Robolectric.buildActivity(HomeActivity::class.java, home)
            .create()
            .start()
            .resume()
    }

    @Test
    fun consumedExternalLaunchDoesNotReplayOnRecreation() {
        val original = "https://example.com/initial"
        val launch = Intent(Intent.ACTION_VIEW, original.toUri())
        var controller =
            Robolectric.buildActivity(MainActivity::class.java, launch)
                .create()
                .start()
                .resume()
        try {
            assertEquals(original, controller.get().consumeWebViewStartUrl())
            controller = restoreHost(controller, MainActivity::class.java, launch)
            assertNull(controller.get().consumeWebViewStartUrl())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun recreationKeepsAnAttachmentThatArrivedAfterLaunch() {
        val original = Intent(Intent.ACTION_MAIN)
        val document = "content://example.com/document.pdf".toUri()
        var controller =
            Robolectric.buildActivity(MainActivity::class.java, original)
                .create()
                .start()
                .resume()
        try {
            controller
                .pause()
                .newIntent(Intent(Intent.ACTION_VIEW, document))
                .resume()
            controller = restoreHost(controller, MainActivity::class.java, original)
            assertEquals(
                document,
                ReflectionHelpers.callInstanceMethod<Uri?>(
                    controller.get(),
                    "getUploadingFileUri",
                ),
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun recreationCannotReplacePendingShareWithOriginalLaunch() {
        val original = "https://example.com/initial"
        val latest = "https://example.com/shared"
        val launch = Intent(Intent.ACTION_VIEW, original.toUri())
        var controller =
            Robolectric.buildActivity(MainActivity::class.java, launch)
                .create()
                .start()
                .resume()
        try {
            assertEquals(original, controller.get().consumeWebViewStartUrl())
            val share =
                Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, latest)
            controller.pause().newIntent(share).resume()
            controller = restoreHost(controller, MainActivity::class.java, launch)
            assertEquals(latest, controller.get().consumeWebViewStartUrl())
            assertNull(controller.get().consumeWebViewStartUrl())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    // Restore state without attaching the loading animation to a window.
    // Android can supply the task's original intent after process recreation.
    private fun <T : MainActivity> restoreHost(
        controller: ActivityController<out MainActivity>,
        host: Class<T>,
        original: Intent,
    ): ActivityController<T> {
        val state = Bundle()
        controller.pause().saveInstanceState(state).stop().destroy()
        return Robolectric.buildActivity(host, original)
            .create(state)
            .start()
            .restoreInstanceState(state)
            .resume()
    }

    private fun checkColdStartLink(
        next: Intent,
        expected: String,
        followUp: Intent? = null,
        host: Class<out MainActivity> = MainActivity::class.java,
        original: Intent =
            Intent(Intent.ACTION_VIEW, "https://example.com/original".toUri()),
        recreate: Boolean = false,
        verify: (MainActivity) -> Unit = {},
    ) {
        ManagedRestrictions.closeForTest(app)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            Bundle()
        }
        var controller =
            Robolectric.buildActivity(host, original).create().start().resume()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(ManagedRestrictions.get(app).isReady)
            controller.pause().newIntent(next).resume()
            if (followUp != null) {
                controller.pause().newIntent(followUp).resume()
            }
            if (recreate) {
                controller = restoreHost(controller, host, original)
            }
            val activity = controller.get()
            release.countDown()
            awaitMainThreadCondition {
                ReflectionHelpers.getField<Any?>(activity, "userSettings") != null
            }
            assertEquals(expected, activity.consumeWebViewStartUrl())
            assertNull(activity.consumeWebViewStartUrl())
            verify(activity)
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun firstHomeTaskUsesTheManagedEnablementReadDuringStartup() {
        val url = "https://example.com/home"
        UserSettings(app).homeUrl = url
        BlockingRestrictionsShadow.onRead = { homePolicy(false) }
        runBlocking { store.refresh() }
        // The process already has a snapshot, but the next launch is the
        // first time Android can report the changed policy.
        BlockingRestrictionsShadow.onRead = { homePolicy(true) }
        val controller = startHomeTask()
        try {
            val activity = controller.get()
            awaitMainThreadCondition { store.isCurrent && activity.launchLockReady }
            assertTrue(UserSettings(app).allowGoHome)
            assertEquals(url, activity.consumeWebViewStartUrl())
            assertNull(activity.consumeWebViewStartUrl())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun returningHomeUsesNewlyEnabledPolicy() {
        checkReturningHome(enabled = true)
    }

    @Test
    fun returningHomeCannotDiscardAPendingFileWhenPolicyDisablesHome() {
        checkReturningHome(enabled = false)
    }

    @Test
    fun newerLinkSupersedesHomeWhileTheResumeReadIsPending() {
        checkReturningHome(enabled = true, newerLink = "https://example.com/latest")
    }

    private fun homePolicy(enabled: Boolean) =
        Bundle().apply {
            putBoolean(UserSettingsKeys.WebBrowsing.ALLOW_GO_HOME, enabled)
        }

    private fun checkReturningHome(enabled: Boolean, newerLink: String? = null) {
        val url = "https://example.com/home"
        val file = "https://appassets.androidplatform.net/web-content-files/plan.pdf"
        UserSettings(app).homeUrl = url
        BlockingRestrictionsShadow.onRead = { homePolicy(!enabled) }
        runBlocking { store.refresh() }
        val controller = startHomeTask()
        val release = CountDownLatch(1)
        try {
            val activity = controller.get()
            awaitMainThreadCondition { store.isCurrent && activity.launchLockReady }
            activity.consumeWebViewStartUrl()
            activity.queueLocalFile(file)
            val entered = CountDownLatch(1)
            BlockingRestrictionsShadow.onRead = {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                homePolicy(enabled)
            }
            store.requestRefresh()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            controller
                .pause()
                .newIntent(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                )
                .resume()
            if (newerLink != null) {
                controller
                    .pause()
                    .newIntent(Intent(Intent.ACTION_VIEW, newerLink.toUri()))
                    .resume()
            }
            assertFalse(store.isCurrent)
            release.countDown()
            runBlocking { store.awaitCurrent() }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(enabled, UserSettings(app).allowGoHome)
            val expected =
                when {
                    newerLink != null -> newerLink
                    enabled -> url
                    else -> file
                }
            assertEquals(expected, activity.consumeWebViewStartUrl())
            assertNull(activity.consumeWebViewStartUrl())
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun backDuringColdLaunchKeepsThePendingBrowserLink() {
        val link = "https://example.com/pending"
        checkBackDuringInitialRead(link) { startBrowserTask(link) }
    }

    @Test
    fun backDuringColdLaunchKeepsTheHomeTaskOpen() {
        val home = "https://example.com/home"
        UserSettings(app).apply {
            allowGoHome = true
            homeUrl = home
        }
        checkBackDuringInitialRead(home, ::startHomeTask)
    }

    private fun checkBackDuringInitialRead(
        expectedUrl: String,
        start: () -> ActivityController<out MainActivity>,
    ) {
        ManagedRestrictions.closeForTest(app)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            Bundle()
        }
        val controller = start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val activity = controller.get()
            assertFalse(ManagedRestrictions.get(app).isReady)
            activity.onBackPressedDispatcher.onBackPressed()
            assertFalse("Back closed the loading activity", activity.isFinishing)
            assertTrue(activity.onBackPressedDispatcher.hasEnabledCallbacks())
            release.countDown()
            awaitMainThreadCondition {
                ReflectionHelpers.getField<Any?>(activity, "userSettings") != null
            }
            assertEquals(expectedUrl, activity.consumeWebViewStartUrl())
            assertNull(activity.consumeWebViewStartUrl())
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun coldActivityRemainsResponsiveWithoutUsingUnmanagedDefaults() {
        ManagedRestrictions.closeForTest(app)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            restricted(false)
        }
        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(ManagedRestrictions.get(app).isReady)
            assertNull(
                ReflectionHelpers.getField<Any?>(controller.get(), "userSettings"),
            )
            var processed = false
            Handler(Looper.getMainLooper()).post { processed = true }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(processed)
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
        runBlocking { ManagedRestrictions.get(app).awaitReady() }
        shadowOf(Looper.getMainLooper()).idle()
        // A completed load must not initialize a destroyed activity.
        assertNull(
            ReflectionHelpers.getField<Any?>(controller.get(), "userSettings"),
        )
    }

    @Test
    fun delayedStartupPreservesTheMostRecentlyResumedHostAndManagedValues() {
        ManagedRestrictions.closeForTest(app)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            restricted(false)
        }
        val first =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        val second =
            Robolectric.buildActivity(HomeActivity::class.java)
                .create()
                .start()
                .resume()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(second.get().isApplicationEventHost())
            assertFalse(first.get().isApplicationEventHost())
            release.countDown()
            awaitMainThreadCondition {
                ReflectionHelpers.getField<Any?>(first.get(), "userSettings") !=
                    null &&
                    ReflectionHelpers.getField<Any?>(second.get(), "userSettings") !=
                        null
            }
            assertTrue(second.get().isApplicationEventHost())
            assertFalse(first.get().isApplicationEventHost())
            assertEquals(
                second.get(),
                ReflectionHelpers.getField<Any?>(AuthenticationManager, "activity"),
            )
            assertTrue(UserSettings(app).isRestricted(key))
            assertFalse(UserSettings(app).allowUniversalAccessFromFileURLs)
        } finally {
            release.countDown()
            second.pause().stop().destroy()
            first.pause().stop().destroy()
        }
    }

    @Test
    fun coldMqttRestartWaitsForManagedEnablementBeforeClaimingMessages() {
        UserSettings(app).apply {
            mqttEnabled = true
            mqttUseForegroundService = true
        }
        ManagedRestrictions.closeForTest(app)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            Bundle().apply { putBoolean(UserSettingsKeys.Mqtt.ENABLED, false) }
        }
        val controller =
            Robolectric.buildService(MqttForegroundService::class.java).create()
        val service = controller.get()
        try {
            assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 1))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(MqttForegroundService.isHandlingMessages())
            assertFalse(shadowOf(service).isForegroundStopped)
            release.countDown()
            awaitMainThreadCondition { shadowOf(service).isForegroundStopped }
            assertFalse(MqttForegroundService.isHandlingMessages())
        } finally {
            release.countDown()
            controller.destroy()
        }
    }

    @Test
    fun coldPushWaitsForManagedSettingsEvenIfTheServiceUnbinds() {
        UserSettings(app).unifiedPushEnabled = true
        UnifiedPushManager.clearLogs()
        ManagedRestrictions.closeForTest(app)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            Bundle().apply {
                putBoolean(UserSettingsKeys.UnifiedPush.ENABLED, false)
            }
        }
        val controller =
            Robolectric.buildService(UnifiedPushService::class.java).create()
        try {
            controller
                .get()
                .onMessage(
                    PushMessage("{}".toByteArray(Charsets.UTF_8), true),
                    "default",
                )
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(UnifiedPushManager.debugLogHistory.isEmpty())
        } finally {
            try {
                controller.destroy()
            } finally {
                release.countDown()
            }
        }
        awaitMainThreadCondition {
            UnifiedPushManager.debugLogHistory.isNotEmpty()
        }
        val ignored = UnifiedPushManager.debugLogHistory.single()
        assertEquals("message received (ignored)", ignored.tag)
        assertTrue(ignored.message.orEmpty().contains("UnifiedPush is not enabled"))
    }

    @Test
    fun stalledManagedSettingsCannotGrowThePushCallbackQueueWithoutBound() {
        UnifiedPushManager.clearLogs()
        ManagedRestrictions.closeForTest(app)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            Bundle().apply {
                putBoolean(UserSettingsKeys.UnifiedPush.ENABLED, false)
            }
        }
        val controller =
            Robolectric.buildService(UnifiedPushService::class.java).create()
        try {
            val service = controller.get()
            val capacity = UnifiedPushService.MAX_PENDING_CALLBACKS
            val message = PushMessage("{}".toByteArray(Charsets.UTF_8), true)
            service.onMessage(message, "default")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            repeat(capacity + 5) {
                service.onMessage(message, "default")
            }
            val rejected =
                ShadowLog.getLogsForTag("UnifiedPushService").count {
                    it.msg.contains("Push callback rejected")
                }
            // The worker has taken the first callback, so exactly five of the
            // subsequent submissions exceed the bounded queue's capacity.
            assertEquals(5, rejected)
            assertTrue(UnifiedPushManager.debugLogHistory.isEmpty())
            release.countDown()
            awaitMainThreadCondition {
                UnifiedPushManager.debugLogHistory.size == capacity + 1
            }
        } finally {
            release.countDown()
            controller.destroy()
        }
    }

    @Test
    fun warmPushSettingsWaitForManagedDisablement() {
        val settings = UserSettings(app)
        settings.unifiedPushEnabled = true
        settings.homeUrl = "https://example.com/original"
        UnifiedPushManager.clearLogs()
        val message = replacementHomePushMessage()
        withPendingPushConfiguration(
            Bundle().apply {
                putBoolean(UserSettingsKeys.UnifiedPush.ENABLED, false)
            },
            deliver = { UnifiedPushManager.handleMessage(app, message, "default") },
            whilePending = {
                assertEquals("https://example.com/original", settings.homeUrl)
            },
        )
        assertEquals("https://example.com/original", settings.homeUrl)
        assertTrue(
            UnifiedPushManager.debugLogHistory
                .single()
                .message
                .orEmpty()
                .contains("UnifiedPush is not enabled"),
        )
    }

    @Test
    fun warmPushSettingsAreAppliedAfterAnIdenticalRefresh() {
        val settings = UserSettings(app)
        settings.unifiedPushEnabled = true
        settings.homeUrl = "https://example.com/original"
        withPendingPushConfiguration(
            Bundle(),
            deliver = {
                UnifiedPushManager.handleMessage(
                    app,
                    replacementHomePushMessage(),
                    "default",
                )
            },
            whilePending = {
                assertEquals("https://example.com/original", settings.homeUrl)
            },
        )
        assertEquals("https://example.com/replacement", settings.homeUrl)
    }

    @Test
    fun unavailableWarmPushConfigurationDoesNotAuthorisePayloads() {
        val settings = UserSettings(app)
        settings.unifiedPushEnabled = true
        settings.homeUrl = "https://example.com/original"
        UnifiedPushManager.clearLogs()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            Bundle()
        }
        try {
            store.requestRefresh()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val callback =
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    UnifiedPushManager.handleMessage(
                        app,
                        replacementHomePushMessage(),
                        "default",
                    )
                }
            shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
            awaitMainThreadCondition { callback.isCompleted }
            assertEquals("https://example.com/original", settings.homeUrl)
            assertTrue(
                UnifiedPushManager.debugLogHistory
                    .single()
                    .message
                    .orEmpty()
                    .contains("managed settings are unavailable"),
            )
        } finally {
            release.countDown()
            scope.cancel()
            runBlocking { store.awaitCurrent() }
        }
    }

    private fun replacementHomePushMessage() =
        PushMessage(
            """
            {
              "type": "settings",
              "reloadActivity": false,
              "showToast": false,
              "data": {
                "settings": {
                  "${UserSettingsKeys.WebContent.HOME_URL}": "https://example.com/replacement"
                }
              }
            }
            """
                .trimIndent()
                .toByteArray(Charsets.UTF_8),
            decrypted = true,
        )

    @Test
    fun warmPushEndpointWaitsForManagedCredentialRedaction() {
        UserSettings(app).unifiedPushStoreEndpointCredentials = true
        val storage = SystemSettings(app)
        storage.unifiedpushEndpoint = null
        val endpoint =
            PushEndpoint(
                "https://push.example.com/replacement",
                PublicKeySet("replacement-key", "replacement-auth"),
                temporary = true,
            )
        withPendingPushConfiguration(
            Bundle().apply {
                putBoolean(
                    UserSettingsKeys.UnifiedPush.STORE_ENDPOINT_CREDENTIALS,
                    false,
                )
            },
            deliver = {
                UnifiedPushManager.handleNewEndpoint(app, endpoint, "default")
            },
            whilePending = { assertNull(storage.unifiedpushEndpoint) },
        )
        assertEquals(
            UnifiedPushEndpoint.createRedactEndpoint(temporary = true),
            storage.unifiedpushEndpoint,
        )
    }

    @Test
    fun warmPushUnregistrationDoesNotClearTheNewManagedInstance() {
        UserSettings(app).unifiedPushInstance = "previous-registration"
        val storage = SystemSettings(app)
        val replacementEndpoint =
            UnifiedPushEndpoint.createRedactEndpoint(temporary = false)
        storage.unifiedpushEndpoint = replacementEndpoint
        withPendingPushConfiguration(
            Bundle().apply {
                putString(UserSettingsKeys.UnifiedPush.INSTANCE, "new-registration")
            },
            deliver = {
                UnifiedPushManager.handleUnregistered(app, "previous-registration")
            },
            whilePending = {
                assertEquals(replacementEndpoint, storage.unifiedpushEndpoint)
            },
        )
        assertEquals(replacementEndpoint, storage.unifiedpushEndpoint)
    }

    private fun withPendingPushConfiguration(
        restrictions: Bundle,
        deliver: suspend () -> Unit,
        whilePending: () -> Unit,
    ) {
        BlockingRestrictionsShadow.onRead = { Bundle() }
        runBlocking { store.refresh() }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            restrictions
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            store.requestRefresh()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val callback =
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    deliver()
                }
            whilePending()
            assertTrue(callback.isActive)
            release.countDown()
            awaitMainThreadCondition { callback.isCompleted }
        } finally {
            release.countDown()
            scope.cancel()
            runBlocking { store.awaitCurrent() }
        }
    }

    @Test
    fun pendingPolicyCannotApproveRevokedClientAliasOrIgnoreServerErrors() {
        val receiver = WebviewKioskAdminReceiver()
        val settings = UserSettings(app)
        fun chooseAlias() =
            receiver.onChoosePrivateKeyAlias(
                app,
                Intent(),
                app.applicationInfo.uid,
                "https://example.com".toUri(),
                "managed-alias",
            )

        BlockingRestrictionsShadow.onRead = {
            Bundle().apply {
                putString(
                    UserSettingsKeys.WebEngine.MUTUAL_TLS,
                    "example.com=managed-alias",
                )
                putString(
                    UserSettingsKeys.WebEngine.SSL_ERROR_MODE,
                    SslErrorModeOption.PROCEED.name,
                )
            }
        }
        runBlocking { store.refresh() }
        assertEquals("managed-alias", chooseAlias())
        assertEquals(SslErrorModeOption.PROCEED, settings.currentSslErrorMode)

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            Bundle().apply {
                putString(UserSettingsKeys.WebEngine.MUTUAL_TLS, "")
                putString(
                    UserSettingsKeys.WebEngine.SSL_ERROR_MODE,
                    SslErrorModeOption.BLOCK.name,
                )
            }
        }
        try {
            store.requestRefresh()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(store.isCurrent)
            // Both callbacks must answer without waiting on the worker.
            assertNull(chooseAlias())
            assertEquals(SslErrorModeOption.BLOCK, settings.currentSslErrorMode)
        } finally {
            release.countDown()
            runBlocking { store.awaitCurrent() }
        }
        assertNull(chooseAlias())
        assertEquals(SslErrorModeOption.BLOCK, settings.currentSslErrorMode)
    }

    @Test
    fun configurationApprovalRejectsPendingAndChangedReadsButNotIdenticalRefreshes() {
        BlockingRestrictionsShadow.onRead = { restricted(false) }
        runBlocking { store.refresh() }
        val approval = store.captureConfigurationApproval()
        assertTrue(approval())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            BlockingRestrictionsShadow.onRead = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                restricted(false)
            }
            store.requestRefresh()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(approval())
            release.countDown()
            runBlocking { store.awaitCurrent() }
            assertTrue(approval())
            BlockingRestrictionsShadow.onRead = { restricted(true) }
            runBlocking { store.refresh() }
            assertFalse(approval())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun identicalRefreshFinishingBeforeWorkerReturnRetriesOnlyPreparation() {
        checkInterruptedApproval(changed = false)
    }

    @Test
    fun anInterruptedActionCannotAdoptAReplacementConfiguration() {
        checkInterruptedApproval(changed = true)
    }

    private fun checkInterruptedApproval(changed: Boolean) = runBlocking {
        BlockingRestrictionsShadow.onRead = { restricted(false) }
        store.refresh()
        val approved = store.captureConfigurationApproval()
        val release = CountDownLatch(1)
        var attempts = 0
        var commits = 0
        try {
            BlockingRestrictionsShadow.onRead = {
                check(release.await(5, TimeUnit.SECONDS))
                restricted(changed)
            }
            val result =
                store.withPolicyApproval(approved) { canDispatch ->
                    if (++attempts == 1) {
                        store.requestRefresh()
                        assertFalse(canDispatch())
                        release.countDown()
                        // Lose the race to the settings worker before returning.
                        store.awaitCurrent()
                        assertTrue(store.isCurrent)
                        return@withPolicyApproval false
                    }
                    assertTrue(canDispatch())
                    commits++
                    true
                }
            if (changed) {
                assertNull(result)
                assertEquals(1, attempts)
                assertEquals(0, commits)
            } else {
                assertEquals(true, result)
                assertEquals(2, attempts)
                assertEquals(1, commits)
            }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun unavailableRefreshDoesNotSuspendPolicyActionsIndefinitely() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            restricted(false)
        }
        try {
            store.requestRefresh()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            var ready: Boolean? = null
            val waiting = scope.launch { ready = store.awaitCurrentForPolicy() }
            shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
            awaitMainThreadCondition { waiting.isCompleted }
            assertEquals(false, ready)
            assertTrue(store.isReady)
        } finally {
            release.countDown()
            scope.cancel()
        }
        runBlocking { store.awaitCurrent() }
    }

    @Test
    fun existingReleasePreferencesAndRegistrationSurviveColdStartup() = runBlocking {
        // Use the actual 0.26.31 preference names and serialized endpoint rather
        // than the new version's setters, so a storage rename cannot pass unnoticed.
        val local = app.getSharedPreferences("user_settings", Context.MODE_PRIVATE)
        val system =
            app.getSharedPreferences("system_settings", Context.MODE_PRIVATE)
        val endpointJson =
            """{"pubKeySet":{"auth":"existing-auth","pubKey":"existing-key"},"url":"https://push.example.com/existing","temporary":false,"redacted":false}"""
        local
            .edit()
            .putString("web_content.home_url", "https://example.com/existing")
            .putBoolean("web_lifecycle.lock_on_launch", true)
            .putString("device.custom_auth_password", "existing-password")
            .putString("device.unlock_auth_requirement", "REQUIRE")
            .putBoolean("mqtt.enabled", true)
            .putString("mqtt.connection.username", "existing-user")
            .putBoolean("unifiedpush.enabled", true)
            .putString("unifiedpush.instance", "existing-registration")
            .commit()
        system
            .edit()
            .putString("app_instance_id", "existing-instance-id")
            .putString("unifiedpush_endpoint", endpointJson)
            .putString("intent_url", "https://example.com/pending")
            .commit()
        val savedLocal = local.all
        val savedSystem = system.all
        app.prepareLegacyUpgrade()
        BlockingRestrictionsShadow.onRead = {
            Bundle().apply {
                putString(
                    UserSettingsKeys.WebContent.HOME_URL,
                    "https://example.com/managed",
                )
            }
        }
        val cold = ManagedRestrictions.get(app)
        cold.awaitReady()
        val user = UserSettings(app)
        val storage = SystemSettings(app)
        assertEquals("https://example.com/managed", user.homeUrl)
        assertTrue(user.lockOnLaunch)
        assertEquals("existing-password", user.customAuthPassword)
        assertEquals(UnlockAuthRequirementOption.REQUIRE, user.unlockAuthRequirement)
        assertTrue(user.mqttEnabled)
        assertEquals("existing-user", user.mqttUsername)
        assertTrue(user.unifiedPushEnabled)
        assertEquals("existing-registration", UnifiedPushManager.getInstance(app))
        assertEquals("existing-instance-id", storage.appInstanceId)
        assertEquals(
            "https://push.example.com/existing",
            storage.unifiedpushEndpoint?.url,
        )
        assertEquals("existing-key", storage.unifiedpushEndpoint?.pubKeySet?.pubKey)
        assertEquals("https://example.com/pending", storage.intentUrl)
        BlockingRestrictionsShadow.onRead = { Bundle() }
        cold.refresh()
        assertEquals("https://example.com/existing", user.homeUrl)
        assertTrue(local.all.isEmpty())
        assertTrue(system.all.isEmpty())
        assertEquals(savedLocal, valuesByName(app.savedUserSettings()))
        assertEquals(
            savedSystem,
            valuesByName(SettingsStores.get(app).system.snapshot),
        )
    }

    private fun valuesByName(preferences: Preferences): Map<String, Any> =
        preferences.asMap().mapKeys { it.key.name }

    @Test
    fun queuedMessagesCannotDisplaceTheLatestRegistrationState() {
        UserSettings(app).apply {
            unifiedPushEnabled = false
            unifiedPushStoreEndpointCredentials = true
        }
        UnifiedPushManager.clearLogs()
        ManagedRestrictions.closeForTest(app)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            Bundle()
        }
        val controller =
            Robolectric.buildService(UnifiedPushService::class.java).create()
        try {
            val service = controller.get()
            val capacity = UnifiedPushService.MAX_PENDING_CALLBACKS
            val message = PushMessage("{}".toByteArray(Charsets.UTF_8), true)
            service.onMessage(message, "default")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            repeat(capacity) { service.onMessage(message, "default") }
            service.onUnregistered("default")
            service.onNewEndpoint(
                PushEndpoint(
                    "https://push.example.com/replacement",
                    PublicKeySet("replacement-key", "replacement-auth"),
                    false,
                ),
                "default",
            )
            release.countDown()
            awaitMainThreadCondition {
                SystemSettings(app).unifiedpushEndpoint?.url ==
                    "https://push.example.com/replacement"
            }
            awaitMainThreadCondition {
                UnifiedPushManager.debugLogHistory.lastOrNull()?.tag ==
                    "new endpoint"
            }
            val registrationLogs =
                UnifiedPushManager.debugLogHistory.filter {
                    it.tag == "unregistered" || it.tag == "new endpoint"
                }
            assertEquals(
                listOf("unregistered", "new endpoint"),
                registrationLogs.map { it.tag },
            )
            assertEquals(
                "replacement-key",
                SystemSettings(app).unifiedpushEndpoint?.pubKeySet?.pubKey,
            )
        } finally {
            release.countDown()
            controller.destroy()
        }
    }

    @Test
    fun pendingEnterpriseConfigurationIsNotAnUnrestrictedSnapshot() {
        ManagedRestrictions.closeForTest(app)
        val firstRead = CountDownLatch(1)
        BlockingRestrictionsShadow.onRead = {
            firstRead.countDown()
            Bundle().apply { putBoolean(UserManager.KEY_RESTRICTIONS_PENDING, true) }
        }
        val cold = ManagedRestrictions.get(app)
        assertTrue(firstRead.await(5, TimeUnit.SECONDS))
        assertFalse(cold.isReady)
        BlockingRestrictionsShadow.onRead = { restricted(false) }
        runBlocking { cold.refresh() }
        assertTrue(cold.isReady)
        assertTrue(UserSettings(app).isRestricted(key))
        assertFalse(UserSettings(app).allowUniversalAccessFromFileURLs)
    }

    private fun restricted(value: Boolean) =
        Bundle().apply { putBoolean(key, value) }
}

/** Fail immediately if a restriction lookup ever runs on the lifecycle thread. */
@Implements(RestrictionsManager::class)
class BlockingRestrictionsShadow : ShadowRestrictionsManager() {
    companion object {
        @Volatile var onRead: (() -> Bundle?)? = null
    }

    @Implementation
    public override fun getApplicationRestrictions(): Bundle? {
        assertFalse(
            "Managed configuration IPC on main",
            Looper.myLooper() == Looper.getMainLooper(),
        )
        return onRead?.invoke() ?: super.getApplicationRestrictions()
    }
}

class StoragePreparationActivity : MainActivity() {
    @Volatile var preparedOnMain: Boolean? = null

    override fun getExternalFilesDir(type: String?): File? {
        preparedOnMain = Looper.myLooper() == Looper.getMainLooper()
        return null
    }
}
