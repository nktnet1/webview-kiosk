package uk.nktnet.webviewkiosk.managers

import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.RestrictionsManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.widget.FrameLayout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDevicePolicyManager
import org.robolectric.util.ReflectionHelpers
import uk.nktnet.webviewkiosk.Android6KioskActivity
import uk.nktnet.webviewkiosk.HomeActivity
import uk.nktnet.webviewkiosk.MainActivity
import uk.nktnet.webviewkiosk.WebviewKioskAdminReceiver
import uk.nktnet.webviewkiosk.config.BlockingRestrictionsShadow
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.awaitMainThreadCondition
import uk.nktnet.webviewkiosk.config.awaitMainThreadResult
import uk.nktnet.webviewkiosk.config.data.DeviceOwnerMode
import uk.nktnet.webviewkiosk.config.option.SettingsAuthRequirementOption
import uk.nktnet.webviewkiosk.config.option.UnlockAuthRequirementOption
import uk.nktnet.webviewkiosk.config.publishRestrictions
import uk.nktnet.webviewkiosk.states.WaitingForUnlockStateSingleton
import uk.nktnet.webviewkiosk.utils.openPackageAsync
import uk.nktnet.webviewkiosk.utils.requestManualLock
import uk.nktnet.webviewkiosk.utils.tryLockTask
import uk.nktnet.webviewkiosk.utils.unlockWithAuthIfRequiredAsync
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartup
import uk.nktnet.webviewkiosk.utils.webview.WebViewStartupGate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], shadows = [BlockingOwnerShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class DeviceOwnerWorkerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun tearDown() {
        BlockingOwnerShadow.onQuery = null
        BlockingOwnerShadow.onPackageRead = null
        BlockingOwnerShadow.onPackageWrite = null
        WaitingForUnlockStateSingleton.consumeWaiting()
        AuthenticationManager.resetAuthentication()
        scope.cancel()
        WebViewStartup.setGateForTests(null)
    }

    @Test
    fun retryAndConcurrentPolicyQuerySuspendRatherThanBlockMain() {
        val app = RuntimeEnvironment.getApplication()
        val manager =
            app.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        shadowOf(manager).setDeviceOwner(admin)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingOwnerShadow.onQuery = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }

        var mode: DeviceOwnerMode? = null
        var refreshed = false
        try {
            scope.launch {
                mode = DeviceOwnerManager.initWithDhizukuRetry(app)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            scope.launch {
                DeviceOwnerManager.withPolicy {
                    DeviceOwnerManager.getCapabilities(app)
                }
                refreshed = true
            }
            var processed = false
            Handler(Looper.getMainLooper()).post { processed = true }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(processed)
            assertFalse(refreshed)
        } finally {
            release.countDown()
        }
        awaitMainThreadCondition { mode != null && refreshed }
        assertEquals(DeviceOwnerMode.DeviceOwner, mode)
        assertEquals(
            DeviceOwnerMode.DeviceOwner,
            DeviceOwnerManager.status.value.mode,
        )
    }

    @Test
    fun policyLockIsReleasedBeforeDeliveringTheWorkerResultToMain() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var delivered = false
        scope.launch {
            DeviceOwnerManager.withPolicy {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            delivered = true
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }

        // A different worker must be able to complete even while the paused
        // Robolectric main dispatcher has not consumed the first result.
        assertTrue(
            runBlocking {
                withTimeout(5.seconds) {
                    DeviceOwnerManager.withPolicy { true }
                }
            },
        )
        assertFalse(delivered)
        awaitMainThreadCondition { delivered }
    }

    @Test
    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    fun mainActivityKeepsLaunchLockPendingWhileOwnerServiceIsBlocked() {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        val manager =
            app.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        shadowOf(manager)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        UserSettings(app).lockOnLaunch = true
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingOwnerShadow.onQuery = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            controller.get().onWindowFocusChanged(true)
            assertFalse(shadowOf(controller.get()).isLockTask)
            var processed = false
            Handler(Looper.getMainLooper()).post { processed = true }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(processed)
            val activity = controller.get()
            val lookup =
                ReflectionHelpers.getField<Job>(activity, "deviceOwnerInitJob")
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
            assertEquals(
                MainActivity.OwnerPreparationIssue.DELAYED,
                activity.ownerPreparationIssue,
            )
            activity.retryOwnerPreparation()
            assertSame(
                lookup,
                ReflectionHelpers.getField<Job>(activity, "deviceOwnerInitJob"),
            )
            assertFalse(shadowOf(activity).isLockTask)
            release.countDown()
            awaitMainThreadCondition { shadowOf(activity).isLockTask }
            assertNull(activity.ownerPreparationIssue)
            assertTrue(manager.isLockTaskPermitted(app.packageName))
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun launchLockSurvivesANewIntentWithoutAnotherFocusCallback() {
        checkLaunchAcrossNewIntent(retainsFocus = true)
    }

    @Test
    fun launchLockStillWaitsWhenTheWindowLostFocusDuringANewIntent() {
        checkLaunchAcrossNewIntent(retainsFocus = false)
    }

    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    private fun checkLaunchAcrossNewIntent(retainsFocus: Boolean) {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(DevicePolicyManager::class.java))
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        UserSettings(app).lockOnLaunch = true
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingOwnerShadow.onQuery = {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        val activity = controller.get()
        try {
            // Attach a real window without running the Compose loading animation
            // on Robolectric's paused looper.
            activity.setContentView(FrameLayout(activity))
            controller.visible().windowFocusChanged(true)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(activity.hasWindowFocus())
            controller.pause()
            if (!retainsFocus) {
                controller.windowFocusChanged(false)
            }
            controller.newIntent(Intent(app, MainActivity::class.java)).resume()
            assertEquals(retainsFocus, activity.hasWindowFocus())
            release.countDown()
            if (!retainsFocus) {
                awaitMainThreadCondition {
                    ReflectionHelpers.getField(activity, "ownerReadyForLock") &&
                        ManagedRestrictions.get(app).isCurrent
                }
                assertFalse(activity.launchLockReady)
                assertNull(
                    ReflectionHelpers.getField<Job?>(activity, "launchLockJob"),
                )
                controller.windowFocusChanged(true)
            }
            awaitMainThreadCondition { activity.launchLockReady }
            assertTrue(shadowOf(activity).isLockTask)
        } finally {
            release.countDown()
            BlockingOwnerShadow.onQuery = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun cancelledOwnerDiscoveryCannotStartAPolicyAction() {
        val app = RuntimeEnvironment.getApplication()
        val ran = AtomicBoolean(false)
        BlockingOwnerShadow.onQuery = { scope.cancel() }
        val job = scope.launch {
            DeviceOwnerManager.withLockTaskOwner(app) { ran.set(true) }
        }
        awaitMainThreadCondition { job.isCompleted }
        assertTrue(job.isCancelled)
        assertFalse(ran.get())
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.P])
    fun launchLockWaitsForAnAlreadyGrantedDhizukuOwner() {
        checkDhizukuLaunchLock { true }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.P])
    fun launchLockWaitsIfDhizukuAppearsAfterInitialDiscovery() {
        checkDhizukuLaunchLock { check -> check > 1 }
    }

    @Test
    @Config(
        sdk =
            [
                Build.VERSION_CODES.LOLLIPOP,
                Build.VERSION_CODES.M,
                Build.VERSION_CODES.N,
                Build.VERSION_CODES.P,
            ],
    )
    fun launchLockWaitsForDhizukuAfterDisconnectDuringHostPreparation() {
        // The first lookup sees the service. It disappears while the host is
        // waiting and returns after the first launch lock attempt.
        checkDhizukuLaunchLock { check -> check == 1 || check >= 5 }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.P])
    fun launchLockRetriesDoNotPinAfterLosingALateDhizukuConnection() {
        // Discovery and the lock request both see a late connection. The
        // service then stays down through the remaining launch retries.
        checkDhizukuLaunchLock(expectedPermission = null) { check -> check in 2..3 }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.P])
    fun launchLockStillAllowsPinningWhenDhizukuWasNeverAvailable() {
        checkDhizukuLaunchLock(expectedPermission = false) { false }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.LOLLIPOP, Build.VERSION_CODES.P])
    fun launchLockHonoursPlatformAllowlistingAfterDhizukuDisconnects() {
        checkDhizukuLaunchLock(allowlisted = true) { check -> check == 1 }
    }

    private fun checkDhizukuLaunchLock(
        expectedPermission: Boolean? = true,
        allowlisted: Boolean = false,
        available: (Int) -> Boolean,
    ) {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        val manager =
            app.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        val owner = ComponentName("external.dpc", "external.dpc.Admin")
        shadowOf(manager).setDeviceOwner(owner)
        if (allowlisted) {
            manager.setLockTaskPackages(owner, arrayOf(app.packageName))
        }
        UserSettings(app).lockOnLaunch = true
        val original = DeviceOwnerManager.sharedOwnerBridge
        DeviceOwnerManager.sharedOwnerBridge =
            object : DeviceOwnerManager.SharedOwnerBridge by original {
                private var checks = 0

                override fun init(context: Context): Boolean {
                    checks++
                    return available(checks)
                }

                override fun policyManager(context: Context) = manager

                override fun permissionGranted() = true

                override fun ownerComponent() = owner
            }
        val controller = Robolectric.buildActivity(LaunchLockActivity::class.java)
        try {
            controller.create().start().resume()
            val activity = controller.get()
            activity.onWindowFocusChanged(true)
            awaitMainThreadCondition {
                shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
                ReflectionHelpers.getField<Job?>(activity, "launchLockJob")
                    ?.isCompleted == true
            }
            assertEquals(expectedPermission, activity.permittedAtStart)
            if (expectedPermission == null) {
                // A separate manual request can still use ordinary pinning.
                assertTrue(awaitMainThreadResult { tryLockTask(activity) })
                assertEquals(false, activity.permittedAtStart)
            }
        } finally {
            controller.pause().stop().destroy()
            DeviceOwnerManager.sharedOwnerBridge = original
        }
    }

    class LaunchLockActivity : MainActivity() {
        var permittedAtStart: Boolean? = null

        override fun startLockTask() {
            val manager =
                getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
            permittedAtStart = manager.isLockTaskPermitted(packageName)
        }
    }

    @Test
    fun android6AuthenticatedUnlockOutlivesTheWaitingEffect() {
        withAuthenticatedUnlockWaiting(revokeApproval = false)
    }

    @Test
    fun replacingAuthenticationWhilePolicyIsBlockedCannotUnlock() {
        withAuthenticatedUnlockWaiting(revokeApproval = true)
    }

    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    private fun withAuthenticatedUnlockWaiting(revokeApproval: Boolean) {
        val originalSdk = Build.VERSION.SDK_INT
        val app = RuntimeEnvironment.getApplication()
        val manager =
            app.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        shadowOf(manager)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        UserSettings(app).customAuthPassword = "test-password"
        ReflectionHelpers.setStaticField(
            Build.VERSION::class.java,
            "SDK_INT",
            Build.VERSION_CODES.M,
        )
        val controller =
            Robolectric.buildActivity(Android6KioskActivity::class.java)
                .create()
                .start()
                .resume()
        val activity = controller.get()
        val release = CountDownLatch(1)
        try {
            awaitMainThreadCondition {
                ReflectionHelpers.getField(activity, "ownerReadyForLock")
            }
            activity.startLockTask()
            val entered = CountDownLatch(1)
            BlockingOwnerShadow.onQuery = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            authenticate(forUnlock = true)

            // Only the activity's lifecycle owns the operation after the effect
            // consumes the waiting flag and its own coroutine is cancelled.
            var operation: Job? = null
            val effect = scope.launch {
                operation = activity.completePendingUnlockAuthentication()
                awaitCancellation()
            }
            val job = checkNotNull(operation)
            assertFalse(WaitingForUnlockStateSingleton.waitingForUnlock.value)
            assertNull(activity.completePendingUnlockAuthentication())
            // The operation may first suspend for the latest managed settings.
            // Keep the lifecycle looper available until the policy read begins.
            awaitMainThreadCondition { entered.count == 0L }
            effect.cancel()
            assertTrue(shadowOf(activity).isLockTask)
            if (revokeApproval) {
                AuthenticationManager.resetAuthentication()
                authenticate()
            }
            release.countDown()
            awaitMainThreadCondition { job.isCompleted }
            assertEquals(revokeApproval, shadowOf(activity).isLockTask)
        } finally {
            release.countDown()
            BlockingOwnerShadow.onQuery = null
            controller.pause().stop().destroy()
            ReflectionHelpers.setStaticField(
                Build.VERSION::class.java,
                "SDK_INT",
                originalSdk,
            )
        }
    }

    private fun authenticate(forUnlock: Boolean = false) {
        if (forUnlock) {
            AuthenticationManager.showUnlockAuthenticationPrompt("Unlock", "Unlock")
        } else {
            AuthenticationManager.showAuthenticationPrompt("Settings", "Settings")
        }
        AuthenticationManager.customAuthSuccess(
            AuthenticationManager.customAuthRequest.value,
        )
        assertTrue(AuthenticationManager.hasValidSession())
    }

    @Test
    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    fun pendingUnauthenticatedUnlockCannotIgnoreAChangedRequirement() {
        val app = RuntimeEnvironment.getApplication()
        val settings = UserSettings(app)
        settings.unlockAuthRequirement = UnlockAuthRequirementOption.OFF
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingOwnerShadow.onQuery = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        try {
            activity.startLockTask()
            val job = scope.launch { unlockWithAuthIfRequiredAsync(activity) }
            awaitMainThreadCondition { entered.count == 0L }
            settings.unlockAuthRequirement = UnlockAuthRequirementOption.REQUIRE
            release.countDown()
            awaitMainThreadCondition { job.isCompleted }
            assertTrue(shadowOf(activity).isLockTask)
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun manualUnlockExpiresEvenWhenTheSameActivityReturnsBeforeOwnerLookup() {
        checkManualUnlock(stop = true, resume = true)
    }

    @Test
    fun manualUnlockExpiresWhenTheLastHostStops() {
        checkManualUnlock(stop = true, resume = false)
    }

    @Test
    fun manualUnlockStillRunsInTheOriginalResumedSession() {
        checkManualUnlock(stop = false, resume = false)
    }

    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    private fun checkManualUnlock(stop: Boolean, resume: Boolean) {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        shadowOf(manager).setDeviceOwner(admin)
        manager.setLockTaskPackages(admin, arrayOf(app.packageName))
        UserSettings(app).apply {
            lockOnLaunch = false
            unlockAuthRequirement = UnlockAuthRequirementOption.OFF
        }
        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        val activity = controller.get()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            awaitMainThreadCondition {
                activity.launchLockReady &&
                    ManagedRestrictions.get(app).isCurrent &&
                    ReflectionHelpers.getField<Job>(activity, "deviceOwnerInitJob")
                        .isCompleted
            }
            activity.startLockTask()
            BlockingOwnerShadow.onQuery = {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            val unlock = scope.launch { unlockWithAuthIfRequiredAsync(activity) }
            awaitMainThreadCondition { entered.count == 0L }
            if (stop) {
                controller.pause().stop()
            }
            if (resume) {
                controller.start().resume()
                runBlocking { ManagedRestrictions.get(app).awaitCurrent() }
            }
            assertTrue(activity.isApplicationEventHost())
            assertTrue(shadowOf(activity).isLockTask)
            release.countDown()
            awaitMainThreadCondition { unlock.isCompleted }
            assertEquals(stop, shadowOf(activity).isLockTask)
        } finally {
            release.countDown()
            BlockingOwnerShadow.onQuery = null
            if (!stop || resume) {
                controller.pause().stop()
            }
            controller.destroy()
        }
    }

    @Test
    fun revokedLockRequestDoesNotChangeTheAllowlistOrStartLockTask() {
        assertAbandonedLockDoesNotMutatePolicy(cancelRequest = false)
    }

    @Test
    fun cancelledLockRequestDoesNotChangeTheAllowlistOrStartLockTask() {
        assertAbandonedLockDoesNotMutatePolicy(cancelRequest = true)
    }

    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    private fun assertAbandonedLockDoesNotMutatePolicy(cancelRequest: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        val manager =
            app.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        shadowOf(manager).setDeviceOwner(admin)
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val allowed = AtomicBoolean(true)
        BlockingOwnerShadow.onQuery = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        try {
            var locked: Boolean? = null
            val job = scope.launch {
                locked = tryLockTask(activity, canDispatch = allowed::get)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            if (cancelRequest) {
                job.cancel()
            } else {
                allowed.set(false)
            }
            release.countDown()
            awaitMainThreadCondition { job.isCompleted }
            if (cancelRequest) {
                assertNull(locked)
            } else {
                assertEquals(false, locked)
            }
            assertFalse(manager.isLockTaskPermitted(app.packageName))
            assertFalse(shadowOf(activity).isLockTask)
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun revokedLockRequestCannotWriteAfterReadingTheAllowlist() {
        val app = RuntimeEnvironment.getApplication()
        val manager =
            app.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        shadowOf(manager)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reads = AtomicInteger()
        val allowed = AtomicBoolean(true)
        BlockingOwnerShadow.onPackageRead = {
            // The first read establishes policy capabilities. The second read
            // is inside the merge operation just before the write.
            if (reads.incrementAndGet() == 2) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            var locked: Boolean? = null
            val job = scope.launch {
                locked = tryLockTask(controller.get(), canDispatch = allowed::get)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            allowed.set(false)
            release.countDown()
            awaitMainThreadCondition { job.isCompleted }
            assertEquals(false, locked)
            assertFalse(manager.isLockTaskPermitted(app.packageName))
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    fun launchLockRecoversAfterTransientOwnerServiceFailure() {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        val manager =
            app.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        shadowOf(manager)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        UserSettings(app).lockOnLaunch = true
        val queries = AtomicInteger()
        BlockingOwnerShadow.onQuery = {
            if (queries.incrementAndGet() == 1) {
                error("Temporary owner service failure")
            }
        }
        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        try {
            val activity = controller.get()
            activity.onWindowFocusChanged(true)
            awaitMainThreadCondition {
                shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
                shadowOf(activity).isLockTask
            }
            assertTrue(queries.get() > 1)
            assertEquals(
                DeviceOwnerMode.DeviceOwner,
                DeviceOwnerManager.status.value.mode,
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    fun persistentInitialOwnerFailureOffersRetryAndPreservesTheLaunchLock() {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        shadowOf(manager)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        UserSettings(app).lockOnLaunch = true
        val queries = AtomicInteger()
        BlockingOwnerShadow.onQuery = {
            queries.incrementAndGet()
            error("Owner lookup failed before startup")
        }
        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        val activity = controller.get()
        try {
            activity.onWindowFocusChanged(true)
            val main = shadowOf(Looper.getMainLooper())
            awaitMainThreadCondition {
                main.idleFor(1, TimeUnit.SECONDS)
                activity.ownerPreparationIssue ==
                    MainActivity.OwnerPreparationIssue.FAILED
            }
            activity.onWindowFocusChanged(false)
            activity.onWindowFocusChanged(true)
            main.idleFor(30, TimeUnit.SECONDS)
            assertEquals(3, queries.get())
            assertTrue(
                ReflectionHelpers.getField<Job>(activity, "deviceOwnerInitJob")
                    .isCompleted,
            )
            assertNull(ReflectionHelpers.getField<Job?>(activity, "launchLockJob"))
            assertFalse(shadowOf(activity).isLockTask)

            BlockingOwnerShadow.onQuery = null
            activity.retryOwnerPreparation()
            assertNull(activity.ownerPreparationIssue)
            val retry =
                ReflectionHelpers.getField<Job>(activity, "deviceOwnerInitJob")
            activity.retryOwnerPreparation()
            assertSame(
                retry,
                ReflectionHelpers.getField<Job>(activity, "deviceOwnerInitJob"),
            )
            awaitMainThreadCondition { shadowOf(activity).isLockTask }
            assertTrue(manager.isLockTaskPermitted(app.packageName))
            activity.onWindowFocusChanged(false)
            activity.stopLockTask()
            activity.onWindowFocusChanged(true)
            main.idle()
            assertFalse(shadowOf(activity).isLockTask)
        } finally {
            BlockingOwnerShadow.onQuery = null
            controller.pause().stop().destroy()
        }
    }

    // The owner can be known while a deferred feature update is still
    // querying Android. Only inject failures into the subsequent lock.
    private fun initialOwnerSetupComplete(activity: MainActivity): Boolean =
        ReflectionHelpers.getField(activity, "ownerReadyForLock") &&
            ReflectionHelpers.getField<Job>(activity, "deviceOwnerInitJob")
                .isCompleted &&
            ManagedRestrictions.get(activity).isCurrent

    @Test
    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    fun launchLockRetriesIfTheWorkerFailsAfterInitialOwnerPreparation() {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        shadowOf(manager)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        UserSettings(app).lockOnLaunch = true
        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        val activity = controller.get()
        try {
            awaitMainThreadCondition {
                initialOwnerSetupComplete(activity)
            }
            val queries = AtomicInteger()
            BlockingOwnerShadow.onQuery = {
                if (queries.incrementAndGet() == 1) {
                    error("Owner service failed during the launch lock")
                }
            }
            activity.onWindowFocusChanged(true)
            awaitMainThreadCondition {
                shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
                shadowOf(activity).isLockTask
            }
            assertTrue(queries.get() > 1)
            awaitMainThreadCondition {
                ReflectionHelpers.getField<Job?>(activity, "launchLockJob")
                    ?.isCompleted == true
            }
            activity.onWindowFocusChanged(false)
            activity.stopLockTask()
            activity.onWindowFocusChanged(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(shadowOf(activity).isLockTask)
        } finally {
            BlockingOwnerShadow.onQuery = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun permanentLaunchLockFailureDoesNotLeaveAnUnboundedRetry() {
        checkExhaustedLaunchRetries(managed = false)
    }

    @Test
    fun failedManagedLockKeepsWebContentGatedUntilSuccessfulRetry() {
        checkExhaustedLaunchRetries(managed = true)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.M],
        shadows = [BlockingRestrictionsShadow::class],
    )
    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    fun reusedAndroid6KioskChecksCurrentPolicyAfterForwardedLockFails() {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(DevicePolicyManager::class.java))
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        val controller =
            Robolectric.buildActivity(Android6KioskActivity::class.java)
                .create()
                .start()
                .resume()
        val activity = controller.get()
        val release = CountDownLatch(1)
        try {
            awaitMainThreadCondition {
                activity.launchLockReady && initialOwnerSetupComplete(activity)
            }
            assertFalse(shadowOf(activity).isLockTask)
            controller.pause()
            controller.newIntent(
                Intent(app, Android6KioskActivity::class.java).apply {
                    putExtra(Constants.INTENT_ANDROID6_LOCK_TASK, true)
                },
            )
            BlockingRestrictionsShadow.onRead = {
                check(release.await(10, TimeUnit.SECONDS))
                Bundle().apply {
                    putBoolean(UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH, true)
                }
            }
            val queries = AtomicInteger()
            BlockingOwnerShadow.onQuery = {
                queries.incrementAndGet()
                error("Owner service unavailable")
            }
            controller.resume()
            // Explicit requests still run while the resume refresh is pending.
            awaitMainThreadCondition {
                shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
                queries.get() == 3
            }
            assertFalse(activity.launchLockReady)
            release.countDown()
            awaitMainThreadCondition {
                ReflectionHelpers.getField<Job?>(activity, "launchLockJob")
                    ?.isCompleted == true
            }
            assertFalse(shadowOf(activity).isLockTask)
            assertFalse(activity.launchLockReady)
            assertEquals(
                MainActivity.OwnerPreparationIssue.FAILED,
                activity.ownerPreparationIssue,
            )
            BlockingOwnerShadow.onQuery = null
            activity.retryOwnerPreparation()
            awaitMainThreadCondition { activity.launchLockReady }
            assertTrue(shadowOf(activity).isLockTask)
        } finally {
            release.countDown()
            BlockingOwnerShadow.onQuery = null
            BlockingRestrictionsShadow.onRead = null
            controller.pause().stop().destroy()
        }
    }

    @Suppress("DEPRECATION")
    private fun checkExhaustedLaunchRetries(managed: Boolean) {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        shadowOf(manager)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        val restrictions =
            shadowOf(app.getSystemService(RestrictionsManager::class.java))
        if (managed) {
            restrictions.publishRestrictions(
                Bundle().apply {
                    putBoolean(UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH, true)
                },
            )
        } else {
            UserSettings(app).lockOnLaunch = true
        }
        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        val activity = controller.get()
        try {
            awaitMainThreadCondition {
                initialOwnerSetupComplete(activity)
            }
            val queries = AtomicInteger()
            BlockingOwnerShadow.onQuery = {
                queries.incrementAndGet()
                error("Owner service unavailable")
            }
            activity.onWindowFocusChanged(true)
            awaitMainThreadCondition {
                shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
                ReflectionHelpers.getField<Job?>(activity, "launchLockJob")
                    ?.isCompleted == true
            }
            assertEquals(3, queries.get())
            assertFalse(shadowOf(activity).isLockTask)
            BlockingOwnerShadow.onQuery = null
            activity.onWindowFocusChanged(false)
            activity.onWindowFocusChanged(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(shadowOf(activity).isLockTask)
            assertEquals(!managed, activity.launchLockReady)
            if (managed) {
                assertEquals(
                    MainActivity.OwnerPreparationIssue.FAILED,
                    activity.ownerPreparationIssue,
                )
                activity.retryOwnerPreparation()
                awaitMainThreadCondition { shadowOf(activity).isLockTask }
                assertTrue(activity.launchLockReady)
            }
        } finally {
            BlockingOwnerShadow.onQuery = null
            controller.pause().stop().destroy()
            if (managed) {
                restrictions.publishRestrictions(Bundle())
            }
        }
    }

    @Test
    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    fun pendingLaunchLockCannotActOnThePreviousEventHost() {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        shadowOf(manager)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        UserSettings(app).lockOnLaunch = true
        val first =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        val activity = first.get()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val second = Robolectric.buildActivity(HomeActivity::class.java).create()
        try {
            awaitMainThreadCondition {
                ReflectionHelpers.getField(activity, "ownerReadyForLock") &&
                    ManagedRestrictions.get(app).isCurrent
            }
            BlockingOwnerShadow.onQuery = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            activity.onWindowFocusChanged(true)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val originalJob =
                checkNotNull(
                    ReflectionHelpers.getField<Job>(activity, "launchLockJob"),
                )
            second.start().resume()
            assertFalse(activity.isApplicationEventHost())
            assertTrue(second.get().isApplicationEventHost())
            release.countDown()
            awaitMainThreadCondition { originalJob.isCompleted }
            assertFalse(shadowOf(activity).isLockTask)

            // The old request was not consumed. It can run when this host
            // genuinely regains foreground ownership.
            first.pause().resume()
            activity.onWindowFocusChanged(true)
            awaitMainThreadCondition { shadowOf(activity).isLockTask }
        } finally {
            release.countDown()
            BlockingOwnerShadow.onQuery = null
            second.pause().stop().destroy()
            first.pause().stop().destroy()
        }
    }

    @Test
    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    fun authenticatedUnlockCannotMutatePolicyAfterEventHostHandoff() {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        shadowOf(manager).setDeviceOwner(admin)
        manager.setLockTaskPackages(admin, arrayOf(app.packageName, "another.app"))
        UserSettings(app).customAuthPassword = "test-password"
        val first =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        val second = Robolectric.buildActivity(HomeActivity::class.java).create()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writes = AtomicInteger()
        try {
            val activity = first.get()
            awaitMainThreadCondition {
                ReflectionHelpers.getField(activity, "ownerReadyForLock")
            }
            activity.startLockTask()
            // Finish the managed refresh before blocking the policy read.
            runBlocking {
                ManagedRestrictions.get(app).awaitCurrent()
            }
            BlockingOwnerShadow.onPackageRead = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            BlockingOwnerShadow.onPackageWrite = { writes.incrementAndGet() }
            authenticate(forUnlock = true)
            val job = checkNotNull(activity.completePendingUnlockAuthentication())
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            second.start()
            assertFalse(activity.isApplicationEventHost())
            release.countDown()
            awaitMainThreadCondition { job.isCompleted }
            assertTrue(shadowOf(activity).isLockTask)
            assertEquals(0, writes.get())
        } finally {
            release.countDown()
            BlockingOwnerShadow.onPackageRead = null
            BlockingOwnerShadow.onPackageWrite = null
            second.stop().destroy()
            first.pause().stop().destroy()
        }
    }

    @Test
    fun disablingLockOnLaunchCancelsThePendingConfiguredRequest() {
        disablePendingLaunchLock(managed = false)
    }

    @Test
    fun refreshedManagedConfigurationCanCancelThePendingConfiguredRequest() {
        disablePendingLaunchLock(managed = true)
    }

    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    private fun disablePendingLaunchLock(managed: Boolean) {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        shadowOf(manager)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        val settings = UserSettings(app).apply { lockOnLaunch = true }
        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        val activity = controller.get()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            awaitMainThreadCondition {
                ReflectionHelpers.getField(activity, "ownerReadyForLock") &&
                    ManagedRestrictions.get(app).isCurrent
            }
            BlockingOwnerShadow.onQuery = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            activity.onWindowFocusChanged(true)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            if (managed) {
                shadowOf(app.getSystemService(RestrictionsManager::class.java))
                    .publishRestrictions(
                        Bundle().apply {
                            putBoolean(
                                UserSettingsKeys.WebLifecycle.LOCK_ON_LAUNCH,
                                false,
                            )
                        },
                    )
            } else {
                settings.lockOnLaunch = false
            }
            assertFalse(settings.lockOnLaunch)
            release.countDown()
            awaitMainThreadCondition {
                ReflectionHelpers.getField<Job?>(activity, "launchLockJob")
                    ?.isCompleted == true
            }
            assertFalse(shadowOf(activity).isLockTask)
        } finally {
            release.countDown()
            BlockingOwnerShadow.onQuery = null
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    fun unreadableNativeOwnerPolicyDoesNotFallBackToScreenPinning() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        shadowOf(manager)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        BlockingOwnerShadow.onPackageRead = { error("Lock task policy unavailable") }
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            assertFalse(awaitMainThreadResult { tryLockTask(controller.get()) })
            assertFalse(shadowOf(controller.get()).isLockTask)
            assertFalse(manager.isLockTaskPermitted(app.packageName))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun replacingSettingsAuthenticationDuringAllowlistReadCannotAddPackage() {
        withBlockedSettingsPolicy(blockRead = 2) { app, approval ->
            DeviceOwnerManager.changeLockTaskPackage(
                app,
                app.packageName,
                allowed = true,
                approval = approval,
            )
        }
    }

    @Test
    fun replacingSettingsAuthenticationDuringCapabilityReadCannotRemoveOwner() {
        withBlockedSettingsPolicy { app, approval ->
            DeviceOwnerManager.withApprovedPolicy(app, approval) { canDispatch ->
                DeviceOwnerManager.removeNativeOwner(app, canDispatch)
            }
        }
    }

    @Test
    fun replacingSettingsAuthenticationDuringCapabilityReadCannotTransferOwner() {
        withBlockedSettingsPolicy { app, approval ->
            DeviceOwnerManager.withApprovedPolicy(app, approval) { canDispatch ->
                DeviceOwnerManager.transferNativeOwner(
                    app,
                    ComponentName("another.app", "another.app.Admin"),
                    canDispatch,
                )
            }
        }
    }

    @Test
    fun dismissingSettingsOperationDuringAllowlistReadCannotAddPackage() {
        withBlockedSettingsPolicy(cancel = true, blockRead = 2) { app, approval ->
            DeviceOwnerManager.changeLockTaskPackage(
                app,
                app.packageName,
                allowed = true,
                approval = approval,
            )
        }
    }

    @Test
    fun unchangedManagedRefreshPreservesAValidSettingsPolicyApproval() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        shadowOf(manager)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        assertEquals(
            DeviceOwnerMode.DeviceOwner,
            awaitMainThreadResult { DeviceOwnerManager.init(app) },
        )
        val settings =
            UserSettings(app).apply {
                settingsAuthRequirement = SettingsAuthRequirementOption.OFF
            }
        val approval =
            checkNotNull(
                AuthenticationManager.captureSettingsWriteApproval(settings),
            )
        ManagedRestrictions.get(app).requestRefresh()
        assertTrue(
            awaitMainThreadResult {
                DeviceOwnerManager.changeLockTaskPackage(
                    app,
                    app.packageName,
                    allowed = true,
                    approval = approval,
                )
            },
        )
        assertTrue(manager.isLockTaskPermitted(app.packageName))
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun addingPackageSurvivesRefreshDuringListRead() {
        checkPackageEditDuringRefresh(add = true, afterWrite = false)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun addingPackageSurvivesRefreshAfterWrite() {
        checkPackageEditDuringRefresh(add = true, afterWrite = true)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun removingPackageSurvivesRefreshDuringListRead() {
        checkPackageEditDuringRefresh(add = false, afterWrite = false)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [BlockingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun removingPackageSurvivesRefreshAfterWrite() {
        checkPackageEditDuringRefresh(add = false, afterWrite = true)
    }

    private fun checkPackageEditDuringRefresh(add: Boolean, afterWrite: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        val target = "example.player"
        shadowOf(manager).setDeviceOwner(admin)
        manager.setLockTaskPackages(
            admin,
            if (add) {
                arrayOf(app.packageName)
            } else {
                arrayOf(app.packageName, target)
            },
        )
        val settings =
            UserSettings(app).apply {
                settingsAuthRequirement = SettingsAuthRequirementOption.OFF
            }
        awaitMainThreadResult { DeviceOwnerManager.init(app) }
        val approval =
            checkNotNull(
                AuthenticationManager.captureSettingsWriteApproval(settings),
            )
        val writes = AtomicInteger()
        BlockingOwnerShadow.onPackageWrite = { writes.incrementAndGet() }
        val edit =
            duringOwnerRefresh(
                app,
                // The capability probe precedes the actual read-modify-write.
                interruptRead =
                    if (afterWrite) {
                        null
                    } else {
                        2
                    },
                whilePending = {
                    val expected =
                        if (afterWrite) {
                            add
                        } else {
                            !add
                        }
                    assertEquals(expected, manager.isLockTaskPermitted(target))
                },
            ) {
                scope.async {
                    DeviceOwnerManager.changeLockTaskPackage(
                        app,
                        target,
                        add,
                        approval,
                    )
                }
            }
        assertTrue(approval())
        assertTrue(awaitMainThreadResult { edit.await() })
        assertEquals(1, writes.get())
        assertEquals(add, manager.isLockTaskPermitted(target))
        assertTrue(manager.isLockTaskPermitted(app.packageName))
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [RecordingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun deviceOwnerRemovalSurvivesRefreshDuringCapabilityRead() {
        checkOwnerChange(OwnerChange.DEVICE_REMOVAL)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [RecordingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun profileOwnerRemovalSurvivesRefreshDuringCapabilityRead() {
        checkOwnerChange(OwnerChange.PROFILE_REMOVAL)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [RecordingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun ownershipTransferSurvivesRefreshDuringCapabilityRead() {
        checkOwnerChange(OwnerChange.TRANSFER)
    }

    @Test
    @Config(
        sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU],
        shadows = [RecordingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun ownershipTransferIsNotRepeatedWhenRefreshStartsAfterWrite() {
        checkOwnerChange(OwnerChange.TRANSFER, afterWrite = true)
    }

    @Test
    @Config(
        shadows = [RecordingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun cancellingOwnerRemovalDuringRefreshPreventsDelayedWrite() {
        checkAbandonedRemoval(cancel = true)
    }

    @Test
    @Config(
        shadows = [RecordingOwnerShadow::class, BlockingRestrictionsShadow::class],
    )
    fun replacingSettingsSessionDuringRefreshPreventsDelayedOwnerRemoval() {
        checkAbandonedRemoval(cancel = false)
    }

    private fun checkAbandonedRemoval(cancel: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        val policy = Shadow.extract<RecordingOwnerShadow>(manager)
        policy.setDeviceOwner(
            ComponentName(app, WebviewKioskAdminReceiver::class.java),
        )
        awaitMainThreadResult { DeviceOwnerManager.init(app) }
        val settings =
            UserSettings(app).apply {
                customAuthPassword = "test-password"
                settingsAuthRequirement = SettingsAuthRequirementOption.REQUIRE
            }
        val controller =
            Robolectric.buildActivity(AuthTestActivity::class.java).setup()
        try {
            AuthenticationManager.init(controller.get())
            authenticate()
            val approval =
                checkNotNull(
                    AuthenticationManager.captureSettingsWriteApproval(settings),
                )
            val removal =
                duringOwnerRefresh(
                    app,
                    whilePending = {
                        assertEquals(0, policy.writeCount)
                        if (cancel) {
                            scope.cancel()
                        } else {
                            AuthenticationManager.resetAuthentication()
                            authenticate()
                        }
                    },
                ) {
                    scope.async {
                        DeviceOwnerManager.withApprovedPolicy(app, approval) {
                            canDispatch ->
                            DeviceOwnerManager.removeNativeOwner(app, canDispatch)
                        }
                    }
                }
            if (cancel) {
                awaitMainThreadResult { removal.join() }
                assertTrue(removal.isCancelled)
            } else {
                assertFalse(approval())
                assertFalse(awaitMainThreadResult { removal.await() })
            }
            assertEquals(0, policy.writeCount)
        } finally {
            AuthenticationManager.clear(controller.get())
            controller.pause().stop().destroy()
        }
    }

    private enum class OwnerChange {
        DEVICE_REMOVAL,
        PROFILE_REMOVAL,
        TRANSFER,
    }

    private fun checkOwnerChange(change: OwnerChange, afterWrite: Boolean = false) {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        val policy = Shadow.extract<RecordingOwnerShadow>(manager)
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        val target = ComponentName("example.owner", "example.owner.Admin")
        if (change == OwnerChange.PROFILE_REMOVAL) {
            policy.setProfileOwner(admin)
        } else {
            policy.setDeviceOwner(admin)
        }
        val settings =
            UserSettings(app).apply {
                settingsAuthRequirement = SettingsAuthRequirementOption.OFF
            }
        awaitMainThreadResult { DeviceOwnerManager.init(app) }
        val approval =
            checkNotNull(
                AuthenticationManager.captureSettingsWriteApproval(settings),
            )
        val result =
            duringOwnerRefresh(
                app,
                interruptRead =
                    if (afterWrite) {
                        null
                    } else {
                        1
                    },
                whilePending = {
                    assertEquals(
                        if (afterWrite) {
                            1
                        } else {
                            0
                        },
                        policy.writeCount,
                    )
                },
            ) {
                scope.async {
                    DeviceOwnerManager.withApprovedPolicy(app, approval) {
                        canDispatch ->
                        if (change == OwnerChange.TRANSFER) {
                            DeviceOwnerManager.transferNativeOwner(
                                app,
                                target,
                                canDispatch,
                            )
                        } else {
                            DeviceOwnerManager.removeNativeOwner(app, canDispatch)
                        }
                    }
                }
            }
        assertTrue(awaitMainThreadResult { result.await() })
        assertEquals(1, policy.writeCount)
        when (change) {
            OwnerChange.DEVICE_REMOVAL ->
                assertEquals(app.packageName, policy.removedDeviceOwner)
            OwnerChange.PROFILE_REMOVAL ->
                assertEquals(admin, policy.removedProfileOwner)
            OwnerChange.TRANSFER -> assertEquals(admin to target, policy.transfer)
        }
    }

    private fun withBlockedSettingsPolicy(
        cancel: Boolean = false,
        blockRead: Int = 1,
        operation: suspend (Context, () -> Boolean) -> Boolean,
    ) {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        shadowOf(manager)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        assertEquals(
            DeviceOwnerMode.DeviceOwner,
            awaitMainThreadResult { DeviceOwnerManager.init(app) },
        )
        val settings =
            UserSettings(app).apply {
                customAuthPassword = "test-password"
                settingsAuthRequirement = SettingsAuthRequirementOption.REQUIRE
            }
        val controller =
            Robolectric.buildActivity(AuthTestActivity::class.java).setup()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            AuthenticationManager.init(controller.get())
            authenticate()
            val approval =
                checkNotNull(
                    AuthenticationManager.captureSettingsWriteApproval(settings),
                )
            val reads = AtomicInteger()
            BlockingOwnerShadow.onPackageRead = {
                if (reads.incrementAndGet() == blockRead) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            var result: Boolean? = null
            val job = scope.launch {
                result = operation(app, approval)
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            if (cancel) {
                job.cancel()
            } else {
                AuthenticationManager.resetAuthentication()
                authenticate()
                assertFalse(approval())
            }
            release.countDown()
            awaitMainThreadCondition { job.isCompleted }
            if (cancel) {
                assertNull(result)
            } else {
                assertEquals(false, result)
            }
            assertFalse(manager.isLockTaskPermitted(app.packageName))
            assertTrue(
                awaitMainThreadResult {
                    DeviceOwnerManager.withPolicy {
                        manager.isDeviceOwnerApp(app.packageName)
                    }
                },
            )
        } finally {
            release.countDown()
            BlockingOwnerShadow.onPackageRead = null
            AuthenticationManager.clear(controller.get())
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun android6FallbackCannotRestoreAllowlistAfterApprovalIsRevoked() {
        val app = RuntimeEnvironment.getApplication()
        val manager =
            app.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        shadowOf(manager).setDeviceOwner(admin)
        manager.setLockTaskPackages(admin, arrayOf(app.packageName))
        val originalSdk = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(
            Build.VERSION::class.java,
            "SDK_INT",
            Build.VERSION_CODES.M,
        )
        val controller =
            Robolectric.buildActivity(PinningTransitionActivity::class.java).setup()
        val queries = AtomicInteger()
        val retryStarted = AtomicBoolean(false)
        val allowed = AtomicBoolean(true)
        BlockingOwnerShadow.onQuery = {
            // Initial discovery and capability checks have three owner queries.
            // Simulate an external policy change at the Android 6 recheck.
            if (queries.incrementAndGet() == 4) {
                retryStarted.set(true)
                manager.setLockTaskPackages(admin, emptyArray())
            }
        }
        BlockingOwnerShadow.onPackageRead = {
            if (retryStarted.get()) {
                allowed.set(false)
            }
        }
        try {
            val activity = controller.get()
            assertFalse(
                awaitMainThreadResult {
                    tryLockTask(activity, canDispatch = allowed::get)
                },
            )
            assertTrue(retryStarted.get())
            assertFalse(allowed.get())
            assertFalse(manager.isLockTaskPermitted(app.packageName))
            assertTrue(activity.actions.isEmpty())
        } finally {
            BlockingOwnerShadow.onQuery = null
            BlockingOwnerShadow.onPackageRead = null
            controller.pause().stop().destroy()
            ReflectionHelpers.setStaticField(
                Build.VERSION::class.java,
                "SDK_INT",
                originalSdk,
            )
        }
    }

    @Test
    fun android6UnpinAndRelockDoNotWaitForAnotherPolicyWorker() {
        val app = RuntimeEnvironment.getApplication()
        val manager =
            app.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        shadowOf(manager).setDeviceOwner(admin)
        manager.setLockTaskPackages(admin, arrayOf(app.packageName))
        val originalSdk = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(
            Build.VERSION::class.java,
            "SDK_INT",
            Build.VERSION_CODES.M,
        )
        val controller =
            Robolectric.buildActivity(PinningTransitionActivity::class.java).setup()
        val release = CountDownLatch(1)
        var worker: Job? = null
        try {
            val activity = controller.get()
            val activityManager =
                activity.getSystemService(Context.ACTIVITY_SERVICE)
                    as ActivityManager
            shadowOf(activityManager)
                .setLockTaskModeState(
                    ActivityManager.LOCK_TASK_MODE_PINNED,
                )
            val entered = CountDownLatch(1)
            activity.onUnpin = {
                // A fast policy lookup can reach unpin inside Main.immediate's
                // dispatch loop. A nested launch on main would queue the worker
                // behind the very callback waiting for it to take the lock.
                worker =
                    scope.launch(Dispatchers.IO) {
                        DeviceOwnerManager.withPolicy {
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                        }
                    }
                assertTrue(
                    "Competing worker did not acquire the policy lock",
                    entered.await(5, TimeUnit.SECONDS),
                )
                Handler(Looper.getMainLooper()).post {
                    activity.actions.add("next turn")
                }
            }
            assertTrue(awaitMainThreadResult { tryLockTask(activity) })
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("unpin", "lock", "next turn"), activity.actions)
            assertTrue(worker?.isActive == true)
        } finally {
            release.countDown()
            worker?.let { job -> awaitMainThreadCondition { job.isCompleted } }
            controller.pause().stop().destroy()
            ReflectionHelpers.setStaticField(
                Build.VERSION::class.java,
                "SDK_INT",
                originalSdk,
            )
        }
    }

    class PinningTransitionActivity : Activity() {
        val actions = mutableListOf<String>()
        var onUnpin: () -> Unit = {}

        override fun stopLockTask() {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            actions.add("unpin")
            onUnpin()
        }

        override fun startLockTask() {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            actions.add("lock")
        }
    }

    @Test
    fun unlockedPackageLaunchDoesNotWaitForDeviceOwnerWork() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(ActivityManager::class.java))
            .setLockTaskModeState(ActivityManager.LOCK_TASK_MODE_NONE)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = scope.launch {
            DeviceOwnerManager.withPolicy {
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS))
            }
        }
        var launch: Job? = null
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            launch = scope.launch {
                openPackageAsync(
                    app,
                    app.packageName,
                    intent = Intent(app, MainActivity::class.java),
                )
            }
            awaitMainThreadCondition { launch.isCompleted }
            assertTrue(worker.isActive)
            assertNotNull(shadowOf(app).nextStartedActivity)
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            release.countDown()
            launch?.let { awaitMainThreadCondition { it.isCompleted } }
            awaitMainThreadCondition { worker.isCompleted }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M, Build.VERSION_CODES.P])
    fun manualLockExpiresWhenTheLastHostStops() {
        checkManualLock(stop = true)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M, Build.VERSION_CODES.P])
    fun manualLockStillRunsOnTheOriginalResumedHost() {
        checkManualLock(stop = false)
    }

    @Test
    fun manualLockExpiresWhenThePolicyChangesDuringOwnerPreparation() {
        checkManualLock(stop = false, replacePolicy = true)
    }

    @Suppress("DEPRECATION") // Robolectric's lock-task flag has no newer accessor.
    private fun checkManualLock(stop: Boolean, replacePolicy: Boolean = false) {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        shadowOf(manager).setDeviceOwner(admin)
        manager.setLockTaskPackages(admin, arrayOf(app.packageName))
        UserSettings(app).lockOnLaunch = false
        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        val activity = controller.get()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            awaitMainThreadCondition {
                ReflectionHelpers.getField<Job>(activity, "deviceOwnerInitJob")
                    .isCompleted &&
                    ManagedRestrictions.get(app).isCurrent &&
                    activity.launchLockReady
            }
            assertFalse(shadowOf(activity).isLockTask)
            assertNull(shadowOf(app).nextStartedActivity)
            BlockingOwnerShadow.onQuery = {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            val lock =
                scope.requestManualLock(activity, activity::isApplicationEventHost)
            awaitMainThreadCondition { entered.count == 0L }
            if (stop) {
                controller.pause().stop()
            }
            if (replacePolicy) {
                shadowOf(app.getSystemService(RestrictionsManager::class.java))
                    .publishRestrictions(
                        Bundle().apply {
                            putBoolean(
                                UserSettingsKeys.Device.Owner.LockTaskFeature.HOME,
                                false,
                            )
                        },
                    )
            }
            // The stopped host still owns process-wide commands.
            assertTrue(activity.isApplicationEventHost())
            assertTrue(activity.isPolicyEventHost())
            release.countDown()
            awaitMainThreadCondition { lock.isCompleted }
            val redirect = shadowOf(app).nextStartedActivity
            val approved = !stop && !replacePolicy
            if (approved && Build.VERSION.SDK_INT == Build.VERSION_CODES.M) {
                assertEquals(
                    Android6KioskActivity::class.java.name,
                    redirect?.component?.className,
                )
            } else {
                assertNull(redirect)
            }
            assertEquals(
                approved && Build.VERSION.SDK_INT != Build.VERSION_CODES.M,
                shadowOf(activity).isLockTask,
            )
        } finally {
            release.countDown()
            BlockingOwnerShadow.onQuery = null
            if (!stop) {
                controller.pause().stop()
            }
            controller.destroy()
        }
    }

    @Test
    fun stoppedHostCannotLaunchAPackageAfterOwnerLookupReturns() {
        WebViewStartup.setGateForTests(WebViewStartupGate(beginStartup = {}))
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        shadowOf(manager).setDeviceOwner(admin)
        manager.setLockTaskPackages(admin, arrayOf(app.packageName))
        UserSettings(app).lockTaskFeatureHome = true
        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .create()
                .start()
                .resume()
        val activity = controller.get()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            awaitMainThreadCondition {
                ReflectionHelpers.getField(activity, "ownerReadyForLock") &&
                    ManagedRestrictions.get(app).isCurrent &&
                    activity.launchLockReady
            }
            shadowOf(app.getSystemService(ActivityManager::class.java))
                .setLockTaskModeState(ActivityManager.LOCK_TASK_MODE_LOCKED)
            BlockingOwnerShadow.onQuery = {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            val launch = scope.launch {
                openPackageAsync(
                    activity,
                    app.packageName,
                    intent = Intent(app, HomeActivity::class.java),
                )
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            controller.pause().stop()
            // The last stopped host still owns process-wide events.
            assertTrue(activity.isPolicyEventHost())
            release.countDown()
            awaitMainThreadCondition { launch.isCompleted }
            assertNull(shadowOf(app).nextStartedActivity)
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            release.countDown()
            BlockingOwnerShadow.onQuery = null
            controller.destroy()
        }
    }

    @Test
    fun unlockingDuringPackagePreparationCannotStartAnotherLockTask() {
        changeLockStateDuringPackagePreparation(ActivityManager.LOCK_TASK_MODE_NONE)
    }

    @Test
    fun pinningDuringPackagePreparationCannotLaunchAnotherTask() {
        changeLockStateDuringPackagePreparation(
            ActivityManager.LOCK_TASK_MODE_PINNED,
        )
    }

    private fun changeLockStateDuringPackagePreparation(newMode: Int) {
        changePolicyDuringPackageLaunch { app ->
            shadowOf(app.getSystemService(ActivityManager::class.java))
                .setLockTaskModeState(newMode)
        }
    }

    @Test
    fun packageLaunchRechecksLockStateWhenTheWorkerResultReachesMain() {
        changePolicyDuringPackageLaunch(afterPreparation = true) { app ->
            shadowOf(app.getSystemService(ActivityManager::class.java))
                .setLockTaskModeState(ActivityManager.LOCK_TASK_MODE_NONE)
        }
    }

    @Test
    fun revokedLocalHomePreferencePreventsPreparedPackageLaunch() {
        changePolicyDuringPackageLaunch(afterPreparation = true) { app ->
            UserSettings(app).lockTaskFeatureHome = false
        }
    }

    @Test
    fun revokedManagedHomePreferencePreventsPreparedPackageLaunch() {
        changePolicyDuringPackageLaunch(afterPreparation = true) { app ->
            shadowOf(app.getSystemService(RestrictionsManager::class.java))
                .publishRestrictions(
                    Bundle().apply {
                        putBoolean(
                            UserSettingsKeys.Device.Owner.LockTaskFeature.HOME,
                            false,
                        )
                    },
                )
        }
    }

    private fun changePolicyDuringPackageLaunch(
        afterPreparation: Boolean = false,
        change: (Context) -> Unit,
    ) {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        shadowOf(manager).setDeviceOwner(admin)
        manager.setLockTaskPackages(admin, arrayOf(app.packageName))
        UserSettings(app).lockTaskFeatureHome = true
        val activityManager =
            shadowOf(app.getSystemService(ActivityManager::class.java))
        activityManager.setLockTaskModeState(ActivityManager.LOCK_TASK_MODE_LOCKED)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        BlockingOwnerShadow.onQuery = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val launch = scope.launch {
            openPackageAsync(
                app,
                app.packageName,
                intent = Intent(app, MainActivity::class.java),
            )
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            if (afterPreparation) {
                release.countDown()
                // Policy preparation can finish before the main dispatcher runs.
                runBlocking {
                    withTimeout(5.seconds) {
                        DeviceOwnerManager.withPolicy {}
                    }
                }
                assertTrue(launch.isActive)
            }
            change(app)
            release.countDown()
            awaitMainThreadCondition { launch.isCompleted }
            assertNull(shadowOf(app).nextStartedActivity)
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            release.countDown()
            awaitMainThreadCondition { launch.isCompleted }
            BlockingOwnerShadow.onQuery = null
        }
    }

    @Test
    fun failedPackagePolicyPreparationDoesNotLaunchOrCrash() {
        val app = RuntimeEnvironment.getApplication()
        val manager =
            app.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        val admin = ComponentName(app, WebviewKioskAdminReceiver::class.java)
        shadowOf(manager).setDeviceOwner(admin)
        manager.setLockTaskPackages(admin, arrayOf(app.packageName))
        assertEquals(
            DeviceOwnerMode.DeviceOwner,
            awaitMainThreadResult { DeviceOwnerManager.init(app) },
        )
        val queried = AtomicBoolean(false)
        BlockingOwnerShadow.onQuery = {
            queried.set(true)
            error("Temporary owner service failure")
        }
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            shadowOf(activity.getSystemService(ActivityManager::class.java))
                .setLockTaskModeState(ActivityManager.LOCK_TASK_MODE_LOCKED)
            awaitMainThreadResult {
                openPackageAsync(activity, app.packageName)
            }
            assertTrue(queried.get())
            assertNull(shadowOf(controller.get()).nextStartedActivity)
            assertEquals(DeviceOwnerMode.None, DeviceOwnerManager.status.value.mode)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}

@Implements(DevicePolicyManager::class)
open class BlockingOwnerShadow : ShadowDevicePolicyManager() {
    companion object {
        @Volatile var onQuery: (() -> Unit)? = null
        @Volatile var onPackageRead: (() -> Unit)? = null
        @Volatile var afterPolicyWrite: (() -> Unit)? = null
        @Volatile var onDeviceLock: (() -> Unit)? = null
        @Volatile var onPackageWrite: (() -> Unit)? = null
    }

    @Implementation
    public override fun isDeviceOwnerApp(packageName: String): Boolean {
        assertFalse("Owner IPC on main", Looper.myLooper() == Looper.getMainLooper())
        onQuery?.invoke()
        return super.isDeviceOwnerApp(packageName)
    }

    @Implementation
    public override fun setLockTaskPackages(
        admin: ComponentName,
        packages: Array<String>,
    ) {
        onPackageWrite?.invoke()
        super.setLockTaskPackages(admin, packages)
        afterPolicyWrite?.invoke()
    }

    @Implementation
    public override fun lockNow() {
        assertFalse(
            "Device lock on main",
            Looper.myLooper() == Looper.getMainLooper(),
        )
        onDeviceLock?.invoke()
        super.lockNow()
    }

    @Implementation
    public override fun getLockTaskPackages(admin: ComponentName): Array<String> {
        assertFalse(
            "Policy IPC on main",
            Looper.myLooper() == Looper.getMainLooper(),
        )
        onPackageRead?.invoke()
        return super.getLockTaskPackages(admin)
    }
}

// Record the exact call without changing device ownership in the test process.
@Implements(DevicePolicyManager::class)
class RecordingOwnerShadow : BlockingOwnerShadow() {
    var writeCount = 0
        private set

    var removedDeviceOwner: String? = null
        private set

    var removedProfileOwner: ComponentName? = null
        private set

    var transfer: Pair<ComponentName, ComponentName>? = null
        private set

    private fun recordWrite() {
        assertFalse(
            "Owner write on main",
            Looper.myLooper() == Looper.getMainLooper(),
        )
        writeCount++
        afterPolicyWrite?.invoke()
    }

    // Robolectric calls this Android method reflectively on the shadow.
    @Suppress("unused")
    @Implementation
    fun clearDeviceOwnerApp(packageName: String) {
        removedDeviceOwner = packageName
        recordWrite()
    }

    @Implementation
    public override fun clearProfileOwner(admin: ComponentName) {
        removedProfileOwner = admin
        recordWrite()
    }

    @Implementation
    public override fun transferOwnership(
        admin: ComponentName,
        target: ComponentName,
        bundle: PersistableBundle?,
    ) {
        transfer = admin to target
        recordWrite()
    }
}

// Start an invalidating read inside the selected owner IPC. Keep it pending
// until the policy worker has returned and another task can acquire the lock.
internal fun <T> duringOwnerRefresh(
    context: Context,
    interruptRead: Int? = 1,
    whilePending: () -> Unit = {},
    start: () -> T,
): T {
    val store = ManagedRestrictions.get(context)
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val reads = AtomicInteger()
    val started = AtomicBoolean()
    fun refresh() {
        if (started.compareAndSet(false, true)) {
            BlockingRestrictionsShadow.onRead = {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                Bundle()
            }
            context.applicationContext.sendBroadcast(
                Intent(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED),
            )
            check(entered.await(5, TimeUnit.SECONDS))
        }
    }
    BlockingOwnerShadow.onPackageRead = {
        if (reads.incrementAndGet() == interruptRead) {
            refresh()
        }
    }
    if (interruptRead == null) {
        BlockingOwnerShadow.afterPolicyWrite = ::refresh
    }
    try {
        val operation = start()
        awaitMainThreadCondition { entered.count == 0L }
        awaitMainThreadResult { DeviceOwnerManager.withPolicy {} }
        assertFalse(store.isCurrent)
        whilePending()
        return operation
    } finally {
        release.countDown()
        BlockingOwnerShadow.onPackageRead = null
        BlockingOwnerShadow.afterPolicyWrite = null
        BlockingRestrictionsShadow.onRead = null
        runBlocking { withTimeout(5.seconds) { store.awaitCurrent() } }
    }
}
