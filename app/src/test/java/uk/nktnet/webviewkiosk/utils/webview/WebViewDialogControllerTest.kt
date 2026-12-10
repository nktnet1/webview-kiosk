package uk.nktnet.webviewkiosk.utils.webview

import android.Manifest
import android.app.Dialog
import android.content.ContextWrapper
import android.net.Uri
import android.os.Looper
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.utils.webview.handlers.handleGeolocationRequest
import uk.nktnet.webviewkiosk.utils.webview.handlers.handlePermissionRequest

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class WebViewDialogControllerTest {
    private lateinit var activityController: ActivityController<ComponentActivity>
    private lateinit var activity: ComponentActivity
    private lateinit var controller: WebViewDialogController
    private var ownerActive = true

    @Before
    fun setUp() {
        activityController =
            Robolectric.buildActivity(ComponentActivity::class.java).setup()
        activity = activityController.get()
        controller =
            WebViewDialogController(ContextWrapper(ContextWrapper(activity))) {
                ownerActive
            }
    }

    @After
    fun tearDown() {
        controller.dispose()
        if (!activity.isDestroyed) {
            activityController.pause().stop().destroy()
        }
    }

    @Test
    fun mediaPromptChecksTheCurrentAppPolicyWhenApproved() {
        activity.setTheme(R.style.Theme_WebviewKiosk)
        shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(Manifest.permission.CAMERA)
        val settings = UserSettings(activity).apply { allowCamera = true }
        val decisions = mutableListOf<Boolean>()
        val request =
            object : PermissionRequest() {
                override fun getOrigin(): Uri = Uri.parse("https://example.com")

                override fun getResources() = arrayOf(RESOURCE_VIDEO_CAPTURE)

                override fun grant(resources: Array<out String>) {
                    decisions += true
                }

                override fun deny() {
                    decisions += false
                }
            }

        val dialog = permissionPrompt {
            handlePermissionRequest(
                activity,
                request,
                SystemSettings(activity),
                settings,
                controller,
            )
        }
        settings.allowCamera = false
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(false), decisions)
    }

    @Test
    fun locationPromptChecksTheCurrentAndroidPermissionWhenApproved() {
        activity.setTheme(R.style.Theme_WebviewKiosk)
        val app = shadowOf(RuntimeEnvironment.getApplication())
        app.grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val settings = UserSettings(activity).apply { allowLocation = true }
        val decisions = mutableListOf<Boolean>()
        val dialog = permissionPrompt {
            handleGeolocationRequest(
                activity,
                "https://example.com",
                GeolocationPermissions.Callback { _, allowed, _ ->
                    decisions += allowed
                },
                SystemSettings(activity),
                settings,
                controller,
            )
        }
        app.denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(false), decisions)
    }

    private fun permissionPrompt(start: () -> Unit): AlertDialog = runBlocking {
        val before = ShadowDialog.getLatestDialog()
        start()
        withTimeout(5.seconds) {
            var dialog = ShadowDialog.getLatestDialog() as? AlertDialog
            while (dialog == null || dialog === before || !dialog.isShowing) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(1)
                dialog = ShadowDialog.getLatestDialog() as? AlertDialog
            }
            dialog
        }
    }

    @Test
    fun replacingDialogWithSameKeyResolvesPreviousRequestExactlyOnce() {
        val callbacks = mutableListOf<String>()
        val first = Dialog(activity)
        val second = Dialog(activity)

        assertSame(
            first,
            controller.show(first, key = "location") { callbacks.add("first:$it") },
        )
        assertSame(
            second,
            controller.show(second, key = "location") {
                callbacks.add("second:$it")
            },
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf("first:true"), callbacks)
        assertFalse(first.isShowing)
        assertTrue(second.isShowing)

        second.dismiss()
        shadowOf(Looper.getMainLooper()).idle()
        controller.dismiss("location")

        assertEquals(listOf("first:true", "second:true"), callbacks)
    }

    @Test
    fun webViewCancellationDismissesUiWithoutResolvingNativeRequest() {
        val callbacks = mutableListOf<Boolean>()
        val dialog = Dialog(activity)
        controller.show(dialog, key = "http-auth", onDismiss = callbacks::add)

        controller.dismiss("http-auth", resolveRequest = false)
        shadowOf(Looper.getMainLooper()).idle()
        controller.dispose()

        assertFalse(dialog.isShowing)
        assertEquals(listOf(false), callbacks)
    }

    @Test
    fun activityDestructionDisposesAllPendingDialogsOnlyOnce() {
        val callbacks = mutableListOf<Boolean>()
        val first = Dialog(activity)
        val second = Dialog(activity)
        controller.show(first, key = "permission", onDismiss = callbacks::add)
        controller.show(second, key = "ssl", onDismiss = callbacks::add)

        activityController.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
        controller.dispose()

        assertFalse(controller.isActive())
        assertFalse(first.isShowing)
        assertFalse(second.isShowing)
        assertEquals(listOf(true, true), callbacks)
    }

    @Test
    fun disposedControllerCannotShowDialogButCompletesRequest() {
        val callbacks = mutableListOf<Boolean>()
        controller.dispose()
        val dialog = Dialog(activity)

        assertNull(controller.show(dialog, onDismiss = callbacks::add))
        assertFalse(dialog.isShowing)
        assertEquals(listOf(true), callbacks)
    }

    @Test
    fun cancelledLookupCannotGrantPermissionOrShowDialog() {
        lateinit var finish: (Set<String>) -> Unit
        val dismissals = mutableListOf<Boolean>()
        val results = mutableListOf<Set<String>>()
        controller.resolve(
            "permission",
            dismissals::add,
            { finish = it },
            results::add,
        )
        controller.dismiss("permission", resolveRequest = false)
        finish(setOf("camera"))
        assertEquals(listOf(false), dismissals)
        assertTrue(results.isEmpty())
    }

    @Test
    fun retiredWebViewCannotCompletePendingPermissionLookupBeforeDisposal() {
        lateinit var finish: (Set<String>) -> Unit
        val dismissals = mutableListOf<Boolean>()
        val results = mutableListOf<Set<String>>()
        controller.resolve(
            "permission",
            dismissals::add,
            { finish = it },
            results::add,
        )

        // The Activity is still live while its outgoing WebView loses ownership.
        ownerActive = false
        assertFalse(activity.isDestroyed)
        assertFalse(controller.isActive())
        finish(setOf("camera"))
        controller.dispose()

        assertEquals(listOf(true), dismissals)
        assertTrue(results.isEmpty())
    }

    @Test
    fun inactiveOwnerCannotStartLookupOrShowDialog() {
        ownerActive = false
        val dismissals = mutableListOf<Boolean>()
        var started = false
        controller.resolve<Boolean>(
            "permission",
            dismissals::add,
            { started = true },
            { throw AssertionError("Inactive owner received a lookup result") },
        )
        val dialog = Dialog(activity)

        assertNull(controller.show(dialog, onDismiss = dismissals::add))
        assertFalse(started)
        assertFalse(dialog.isShowing)
        assertEquals(listOf(true, true), dismissals)
    }

    @Test
    fun replacedGeolocationLookupCannotCompleteNewRequest() {
        lateinit var first: (Boolean) -> Unit
        lateinit var second: (Boolean) -> Unit
        val dismissals = mutableListOf<String>()
        val results = mutableListOf<String>()
        val key = WebViewDialogController.GEOLOCATION_PROMPT
        controller.resolve(
            key,
            { dismissals.add("first:$it") },
            { first = it },
            { results.add("first:$it") },
        )
        controller.resolve(
            key,
            { dismissals.add("second:$it") },
            { second = it },
            { results.add("second:$it") },
        )
        first(true)
        second(true)
        assertEquals(listOf("first:true"), dismissals)
        assertEquals(listOf("second:true"), results)
    }

    @Test
    fun replacementDuringDismissalKeepsTheNewestGeolocationRequest() {
        val key = WebViewDialogController.GEOLOCATION_PROMPT
        val dismissed = mutableListOf<String>()
        val completed = mutableListOf<String>()
        lateinit var finishNewest: (String) -> Unit
        controller.resolve<String>(
            key,
            {
                dismissed.add("first")
                controller.resolve(
                    key,
                    { dismissed.add("newest") },
                    { finishNewest = it },
                    completed::add,
                )
            },
            {},
            completed::add,
        )

        controller.resolve<String>(
            key,
            { dismissed.add("middle") },
            { it("middle") },
            completed::add,
        )
        finishNewest("newest")

        assertEquals(listOf("first", "middle"), dismissed)
        assertEquals(listOf("newest"), completed)
    }

    @Test
    fun disposingControllerDeniesPendingLookupExactlyOnce() {
        lateinit var finish: (Boolean) -> Unit
        val dismissals = mutableListOf<Boolean>()
        val results = mutableListOf<Boolean>()
        controller.resolve(
            "permission",
            dismissals::add,
            { finish = it },
            results::add,
        )
        controller.dispose()
        finish(true)
        controller.dispose()
        assertEquals(listOf(true), dismissals)
        assertTrue(results.isEmpty())
    }
}
