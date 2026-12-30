package uk.nktnet.webviewkiosk.managers

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import uk.nktnet.webviewkiosk.WebviewKioskAdminReceiver
import uk.nktnet.webviewkiosk.config.awaitMainThreadCondition
import uk.nktnet.webviewkiosk.config.awaitMainThreadResult
import uk.nktnet.webviewkiosk.config.data.DeviceOwnerMode
import uk.nktnet.webviewkiosk.utils.tryLockTask

/** Exercises production version gates with a fake Dhizuku transport. */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk =
        [
            Build.VERSION_CODES.LOLLIPOP,
            Build.VERSION_CODES.LOLLIPOP_MR1,
            Build.VERSION_CODES.M,
            Build.VERSION_CODES.N,
            Build.VERSION_CODES.P,
        ],
    shadows = [LockTaskAuthorityShadow::class],
)
@LooperMode(LooperMode.Mode.PAUSED)
class DhizukuVersionCompatibilityTest {
    private val app = RuntimeEnvironment.getApplication()
    private val dpm =
        app.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private lateinit var original: DeviceOwnerManager.SharedOwnerBridge
    private lateinit var bridge: FakeBridge

    @Before
    fun setUp() {
        LockTaskAuthorityShadow.resetPolicy()
        original = DeviceOwnerManager.sharedOwnerBridge
        bridge = FakeBridge()
        DeviceOwnerManager.sharedOwnerBridge = bridge
        DeviceOwnerManager.initBlocking(app)
    }

    @After
    fun tearDown() {
        DeviceOwnerManager.sharedOwnerBridge = original
        DeviceOwnerManager.status.value = DeviceOwnerManager.Status()
    }

    @Test
    fun launchWithoutDhizukuDoesNotWaitForTheConnectionTimer() {
        // Leave the paused main looper's clock unchanged throughout discovery.
        bridge.initializations = 0
        val mode = awaitMainThreadResult {
            DeviceOwnerManager.withLockTaskOwner(app) {
                DeviceOwnerManager.status.value.mode
            }
        }
        assertEquals(DeviceOwnerMode.None, mode)
        assertEquals(1, bridge.initializations)
    }

    @Test
    fun lockWaitsForTheReconnectedOwnerBeforeStarting() {
        withPendingLock { activity, request ->
            reconnectAfter(350)
            assertTrue(awaitLock(request))
            assertEquals(true, activity.permittedAtStart)
        }
    }

    @Test
    fun repeatedReconnectsEndTheLockAttemptWithoutPinning() {
        withPendingLock { activity, request ->
            reconnectAfter(350)
            awaitOwnerCheck()
            reconnectAfter(100)
            assertFalse(awaitLock(request))
            assertNull(activity.permittedAtStart)
            assertEquals(0, LockTaskAuthorityShadow.packageWrites)

            ShadowSystemClock.advanceBy(Duration.ofMillis(1100))
            assertTrue(awaitMainThreadResult { tryLockTask(activity) })
            assertEquals(true, activity.permittedAtStart)
        }
    }

    @Test
    fun disconnectDuringTheWaitDoesNotStartScreenPinning() {
        withPendingLock { activity, request ->
            bridge.available = false
            DeviceOwnerManager.initBlocking(app)
            assertFalse(awaitLock(request))
            assertNull(activity.permittedAtStart)
            assertEquals(0, LockTaskAuthorityShadow.packageWrites)
        }
    }

    @Test
    fun disconnectDuringTheCapabilityCheckDoesNotStartScreenPinning() {
        withPendingLock { activity, request ->
            DeviceOwnerManager.sharedOwnerBridge =
                object : DeviceOwnerManager.SharedOwnerBridge by bridge {
                    private var checked = false

                    override fun permissionGranted(): Boolean {
                        // Discovery succeeds, but the service dies on the next read.
                        check(!checked) { "Dhizuku disconnected" }
                        checked = true
                        return true
                    }
                }
            assertFalse(awaitLock(request))
            assertNull(activity.permittedAtStart)
            assertEquals(0, LockTaskAuthorityShadow.packageWrites)
        }
    }

    private fun withPendingLock(check: (LockActivity, Deferred<Boolean>) -> Unit) {
        val controller = Robolectric.buildActivity(LockActivity::class.java).setup()
        val scope = MainScope()
        try {
            val activity = controller.get()
            shadowOf(dpm).setDeviceOwner(bridge.admin)
            bridge.available = true
            bridge.initializations = 0
            val request = scope.async { tryLockTask(activity) }
            awaitOwnerCheck()
            check(activity, request)
        } finally {
            scope.cancel()
            controller.pause().stop().destroy()
        }
    }

    private fun awaitOwnerCheck() {
        awaitMainThreadCondition {
            shadowOf(Looper.getMainLooper()).idleFor(25, TimeUnit.MILLISECONDS)
            bridge.initializations > 0
        }
        // Let discovery record the connection time before advancing the clock.
        awaitMainThreadResult { DeviceOwnerManager.withPolicy {} }
    }

    // Model background discovery replacing the connection during a lock request.
    private fun reconnectAfter(millis: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)
        bridge.available = false
        DeviceOwnerManager.initBlocking(app)
        bridge.available = true
        DeviceOwnerManager.initBlocking(app)
        bridge.initializations = 0
    }

    private fun awaitLock(request: Deferred<Boolean>): Boolean {
        awaitMainThreadCondition {
            shadowOf(Looper.getMainLooper()).idleFor(25, TimeUnit.MILLISECONDS)
            request.isCompleted
        }
        return awaitMainThreadResult { request.await() }
    }

    class LockActivity : Activity() {
        var permittedAtStart: Boolean? = null

        override fun startLockTask() {
            val manager =
                getSystemService(DEVICE_POLICY_SERVICE) as DevicePolicyManager
            permittedAtStart = manager.isLockTaskPermitted(packageName)
        }
    }

    @Test
    fun sharedDeviceOwnerPreservesFeatureGates() {
        connect()
        assertEquals(DeviceOwnerMode.Dhizuku, DeviceOwnerManager.status.value.mode)
        assertTrue(DeviceOwnerManager.hasOwnerPermission(app))
        assertTrue(
            DeviceOwnerManager.editLockTaskPackage(app, "existing.player", true),
        )
        assertTrue("existing.player" in DeviceOwnerManager.getLockTaskPackages(app))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            assertFalse(DeviceOwnerManager.getCapabilities(app).lockTaskFeatures)
        }
    }

    @Test
    fun permissionCanBeRequestedAndRechecked() {
        bridge.granted = false
        connect()
        var approved = 0
        DeviceOwnerManager.requestDhizukuPermission(app, onGranted = { approved++ })
        assertEquals(1, bridge.requests)
        bridge.granted = true
        bridge.listener!!(PackageManager.PERMISSION_GRANTED)
        assertEquals(1, approved)
        assertTrue(DeviceOwnerManager.hasOwnerPermission(app))
    }

    @Test
    fun permissionResultFromBeforeDisconnectIsIgnoredAfterReconnect() {
        bridge.granted = false
        connect()
        var callbacks = 0
        DeviceOwnerManager.requestDhizukuPermission(
            app,
            onGranted = { callbacks++ },
            onDenied = { callbacks++ },
        )
        val staleResult = checkNotNull(bridge.listener)
        bridge.available = false
        DeviceOwnerManager.initBlocking(app)
        assertEquals(DeviceOwnerMode.None, DeviceOwnerManager.status.value.mode)

        bridge.granted = true
        connect()
        assertTrue(DeviceOwnerManager.hasOwnerPermission(app))
        staleResult(PackageManager.PERMISSION_GRANTED)
        assertEquals(0, callbacks)
    }

    @Test
    fun nativeOwnershipStillTakesPrecedence() {
        shadowOf(dpm)
            .setDeviceOwner(
                ComponentName(app, WebviewKioskAdminReceiver::class.java),
            )
        bridge.available = true
        bridge.initializations = 0
        DeviceOwnerManager.initBlocking(app)
        assertEquals(
            DeviceOwnerMode.DeviceOwner,
            DeviceOwnerManager.status.value.mode,
        )
        assertEquals(0, bridge.initializations)
    }

    @Test
    @Config(
        sdk =
            [
                Build.VERSION_CODES.LOLLIPOP,
                Build.VERSION_CODES.LOLLIPOP_MR1,
                Build.VERSION_CODES.M,
                Build.VERSION_CODES.N,
            ],
    )
    fun platformBridgeHandlesMissingOwnerBeforeHiddenApiRestrictions() {
        assertFalse(original.init(app))
    }

    private fun connect() {
        shadowOf(dpm).setDeviceOwner(bridge.admin)
        bridge.available = true
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        DeviceOwnerManager.initBlocking(app)
        ShadowSystemClock.advanceBy(Duration.ofMillis(1100))
        DeviceOwnerManager.initBlocking(app)
    }

    private inner class FakeBridge : DeviceOwnerManager.SharedOwnerBridge {
        val admin = ComponentName("external.dpc", "external.dpc.Admin")
        var available = false
        var granted = true
        @Volatile var initializations = 0
        var requests = 0
        var listener: ((Int) -> Unit)? = null

        override fun init(context: Context): Boolean {
            initializations++
            return available
        }

        override fun ownerComponent() = admin

        override fun permissionGranted() = granted

        override fun requestPermission(listener: (Int) -> Unit) {
            requests++
            this.listener = listener
        }

        override fun policyManager(context: Context) = dpm
    }
}
