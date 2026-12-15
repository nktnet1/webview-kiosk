package uk.nktnet.webviewkiosk.activities

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import uk.nktnet.webviewkiosk.utils.wakeScreen

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.CINNAMON_BUN])
class ScreenWakeActivityTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private val power
        get() = app.getSystemService(Context.POWER_SERVICE) as PowerManager

    @Test
    fun sleepingDeviceStartsThePrivateWakeActivity() {
        shadowOf(power).turnScreenOn(false)
        ShadowPowerManager.clearWakeLocks()
        wakeScreen(app)

        val intent = requireNotNull(shadowOf(app).nextStartedActivity)
        val component = requireNotNull(intent.component)
        assertEquals(ScreenWakeActivity::class.java.name, component.className)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertFalse(app.packageManager.getActivityInfo(component, 0).exported)
        assertNull(ShadowPowerManager.getLatestWakeLock())
    }

    @Test
    fun awakeDeviceNeedsNoActivity() {
        shadowOf(power).turnScreenOn(true)
        wakeScreen(app)

        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun wakeActivityCanShowOverKeyguardAndFinishesAfterWake() {
        shadowOf(power).turnScreenOn(false)
        val controller =
            Robolectric.buildActivity(ScreenWakeActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertTrue(shadowOf(activity).turnScreenOn)
            assertTrue(shadowOf(activity).showWhenLocked)
            assertFalse(activity.isFinishing)

            shadowOf(power).turnScreenOn(true)
            activity.onWindowFocusChanged(true)
            assertTrue(activity.isFinishing)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M, Build.VERSION_CODES.TIRAMISU])
    fun olderAndroidUsesTheWakeLock() {
        ShadowPowerManager.clearWakeLocks()
        wakeScreen(app)

        val wakeLock = requireNotNull(ShadowPowerManager.getLatestWakeLock())
        assertEquals("${app.packageName}::WakeScreen", shadowOf(wakeLock).tag)
        assertFalse(wakeLock.isHeld)
        assertNull(shadowOf(app).nextStartedActivity)
    }
}
