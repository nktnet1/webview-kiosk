package uk.nktnet.webviewkiosk.managers

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowDevicePolicyManager
import uk.nktnet.webviewkiosk.MainActivity
import uk.nktnet.webviewkiosk.WebviewKioskAdminReceiver
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.awaitMainThreadCondition
import uk.nktnet.webviewkiosk.config.data.DeviceOwnerMode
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
            release.countDown()
            awaitMainThreadCondition { shadowOf(controller.get()).isLockTask }
            assertTrue(manager.isLockTaskPermitted(app.packageName))
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }
}

@Implements(DevicePolicyManager::class)
class BlockingOwnerShadow : ShadowDevicePolicyManager() {
    companion object {
        @Volatile var onQuery: (() -> Unit)? = null
    }

    @Implementation
    public override fun isDeviceOwnerApp(packageName: String): Boolean {
        assertFalse("Owner IPC on main", Looper.myLooper() == Looper.getMainLooper())
        onQuery?.invoke()
        return super.isDeviceOwnerApp(packageName)
    }
}
