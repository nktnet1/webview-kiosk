package uk.nktnet.webviewkiosk

import android.app.ActivityManager
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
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
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAppTask
import org.robolectric.util.ReflectionHelpers
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.awaitMainThreadCondition
import uk.nktnet.webviewkiosk.config.awaitMainThreadResult
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.states.LockStateSingleton
import uk.nktnet.webviewkiosk.utils.launchAndroid6KioskTask
import uk.nktnet.webviewkiosk.utils.tryLockTask

/**
 * Runs the Android 6 routing and activity-owner policy against production callbacks.
 * The launch content cases use the API 23 runtime. The other cases override the SDK
 * gate on API 28 to exercise the routing and ownership callbacks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
@LooperMode(LooperMode.Mode.PAUSED)
class Android6KioskLifecycleTest {
    private lateinit var app: Application
    private lateinit var settings: UserSettings
    private val activities = mutableListOf<ActivityController<out MainActivity>>()
    private var originalSdk = Build.VERSION_CODES.P
    private var savedMonitoringJob: Job? = null
    private var savedMonitoringStarted = false

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(UserSettingsKeys.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        app.getSharedPreferences("system_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        settings =
            UserSettings(app).apply {
                mqttEnabled = false
                lockOnLaunch = false
                homeUrl = "about:blank"
                resetOnLaunch = false
                resetOnInactivitySeconds = 0
                supportPdfRendering = false
            }
        savedMonitoringJob =
            monitoringField("monitoringJob").get(LockStateSingleton) as Job?
        savedMonitoringStarted =
            monitoringField("isStarted").getBoolean(LockStateSingleton)
        originalSdk = Build.VERSION.SDK_INT
        setSdk(Build.VERSION_CODES.M)
    }

    @After
    fun tearDown() {
        try {
            activities.asReversed().forEach { controller ->
                val state = controller.get().lifecycle.currentState
                if (state.isAtLeast(Lifecycle.State.RESUMED)) {
                    controller.pause()
                }
                if (
                    controller
                        .get()
                        .lifecycle
                        .currentState
                        .isAtLeast(Lifecycle.State.STARTED)
                ) {
                    controller.stop()
                }
                controller.destroy()
            }
        } finally {
            val currentMonitoringJob =
                monitoringField("monitoringJob").get(LockStateSingleton) as Job?
            if (currentMonitoringJob !== savedMonitoringJob) {
                currentMonitoringJob?.cancel()
            }
            monitoringField("monitoringJob")
                .set(LockStateSingleton, savedMonitoringJob)
            monitoringField("isStarted")
                .setBoolean(LockStateSingleton, savedMonitoringStarted)
            setSdk(originalSdk)
        }
    }

    @Test
    fun android9LockOnLaunchWaitsUntilResumedAndWindowFocused() {
        setSdk(Build.VERSION_CODES.P)
        settings.lockOnLaunch = true
        val controller = mainActivity().start()
        awaitOwnerPreparation(controller.get())

        assertFalse(shadowLockTaskStarted(controller.get()))
        controller.get().onWindowFocusChanged(true)
        assertFalse(
            "must not lock before resume",
            shadowLockTaskStarted(controller.get()),
        )

        controller.resume()
        awaitMainThreadCondition { shadowLockTaskStarted(controller.get()) }
        assertTrue(shadowLockTaskStarted(controller.get()))
    }

    @Test
    fun android9LockOnLaunchDoesNotRelockWhenFocusReturns() {
        setSdk(Build.VERSION_CODES.P)
        settings.lockOnLaunch = true
        val controller = mainActivity().start().resume()
        awaitOwnerPreparation(controller.get())

        assertFalse(
            "must not lock before focus",
            shadowLockTaskStarted(controller.get()),
        )
        controller.get().onWindowFocusChanged(true)
        awaitMainThreadCondition { shadowLockTaskStarted(controller.get()) }
        assertTrue(shadowLockTaskStarted(controller.get()))

        controller.get().onWindowFocusChanged(false)
        controller.get().stopLockTask()
        controller.get().onWindowFocusChanged(true)
        assertFalse(
            "must not relock after manual unlock",
            shadowLockTaskStarted(controller.get()),
        )
        controller.pause().resume()
        assertFalse(
            "must not relock on resume",
            shadowLockTaskStarted(controller.get()),
        )
    }

    @Test
    fun launcherDoesNotRedirectWhenLockOnLaunchIsDisabled() {
        val controller = mainActivity(launcherIntent()).start().resume()
        awaitOwnerPreparation(controller.get())

        assertNull(shadowOf(controller.get()).nextStartedActivity)
        assertTrue(controller.get().isApplicationEventHost())
    }

    @Test
    fun homeLaunchRedirectsOnlyAfterResumeIntoAnUnrequestedPrivateTask() {
        val controller = homeActivity(homeIntent()).start()
        assertNull(shadowOf(controller.get()).nextStartedActivity)

        controller.resume()
        assertPrivateTaskIntent(
            controller.get(),
            fromHome = true,
            lockRequested = false,
        )
        assertNull(shadowOf(controller.get()).nextStartedActivity)
    }

    @Test
    fun lockOnLaunchRedirectsLauncherButNeverLocksTheRoutingTask() {
        settings.lockOnLaunch = true
        val controller = mainActivity(launcherIntent()).start().resume()

        assertPrivateTaskIntent(
            controller.get(),
            fromHome = false,
            lockRequested = true,
        )
        assertNull(shadowOf(controller.get()).nextStartedActivity)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M])
    fun returningToTheLauncherDoesNotRepeatTheKiosksReset() {
        settings.resetOnLaunch = true
        checkLockRedirect(launcherIntent(), link = settings.homeUrl)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M])
    fun lockOnLaunchOpensBrowserLinkInPrivateTask() {
        val link = "https://example.org/plan?id=7#today"
        settings.resetOnLaunch = true
        checkLockRedirect(Intent(Intent.ACTION_VIEW, link.toUri()), link = link)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M])
    fun lockOnLaunchOpensTextShareInExistingPrivateTask() {
        val link = "https://example.org/meeting"
        val share =
            Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, link)
        checkLockRedirect(share, link = link, existing = true)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M])
    fun lockOnLaunchTransfersAnUnopenedLinkAfterUpgrade() {
        val link = "https://example.org/pending"
        SystemSettings(app).intentUrl = link
        checkLockRedirect(launcherIntent(), link = link)
        assertEquals("", SystemSettings(app).intentUrl)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M])
    fun lockOnLaunchTransfersSharedDocumentToPrivateTask() {
        val file = "content://example.org/agenda.txt".toUri()
        val share =
            Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, file)
        checkLockRedirect(share, attachment = file)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M])
    fun lockOnLaunchTransfersViewedDocumentToExistingPrivateTask() {
        val file = "content://example.org/agenda.pdf".toUri()
        checkLockRedirect(
            Intent(Intent.ACTION_VIEW, file),
            attachment = file,
            existing = true,
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M])
    fun lockRedirectUsesTheLatestLinkInsteadOfTheOriginalAttachment() {
        val file = "content://example.org/old.pdf".toUri()
        val link = "https://example.org/latest"
        checkLockRedirect(
            Intent(Intent.ACTION_VIEW, file),
            link = link,
            replacement = Intent(Intent.ACTION_VIEW, link.toUri()),
        )
    }

    private fun checkLockRedirect(
        launch: Intent,
        link: String? = null,
        attachment: Uri? = null,
        existing: Boolean = false,
        replacement: Intent? = null,
    ) {
        val previous =
            if (existing) {
                val task = privateActivity().start().resume()
                awaitMainThreadCondition { task.get().launchLockReady }
                task.get().consumeWebViewStartUrl()
                task.pause().stop()
            } else {
                null
            }

        settings.lockOnLaunch = true
        val browser = mainActivity(launch).start()
        replacement?.let { browser.newIntent(it) }
        browser.resume()
        val redirect =
            assertPrivateTaskIntent(
                browser.get(),
                fromHome = false,
                lockRequested = true,
            )
        assertFalse(shadowLockTaskStarted(browser.get()))
        browser.pause().stop()

        val kiosk =
            previous?.start()?.newIntent(redirect)?.resume()
                ?: privateActivity(redirect).start().resume()
        val visible = kiosk.get()
        awaitMainThreadCondition {
            shadowLockTaskStarted(visible) && visible.launchLockReady
        }
        assertEquals(attachment, pendingAttachment(visible))
        assertEquals(link, visible.consumeWebViewStartUrl())
        assertNull(visible.consumeWebViewStartUrl())
        if (attachment != null) {
            assertEquals(attachment, redirect.clipData?.getItemAt(0)?.uri)
            assertTrue(redirect.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        }

        // Returning to the browser must not import the document again, replay
        // the link or reset the page that just opened in the kiosk.
        visible.stopLockTask()
        kiosk.pause().stop()
        browser.start().resume()
        assertNull(pendingAttachment(browser.get()))
        assertNull(browser.get().consumeWebViewStartUrl())
        assertNull(shadowOf(browser.get()).nextStartedActivity)
    }

    private fun pendingAttachment(activity: MainActivity): Uri? =
        ReflectionHelpers.callInstanceMethod(activity, "getUploadingFileUri")

    class RejectingRedirectActivity : MainActivity() {
        override fun startActivity(intent: Intent) {
            throw ActivityNotFoundException()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.M])
    fun rejectedLockRedirectKeepsTheLinkInTheBrowser() {
        val link = "https://example.org/retry"
        val controller =
            Robolectric.buildActivity(
                    RejectingRedirectActivity::class.java,
                    Intent(Intent.ACTION_VIEW, link.toUri()),
                )
                .create()
                .start()
                .resume()
        activities.add(controller)
        val browser = controller.get()
        awaitMainThreadCondition { browser.launchLockReady }
        assertThrows(ActivityNotFoundException::class.java) {
            launchAndroid6KioskTask(browser, lockRequested = true)
        }
        assertEquals(link, browser.consumeWebViewStartUrl())
        assertNull(browser.consumeWebViewStartUrl())
    }

    @Test
    fun homeLaunchTakesPrecedenceOverLockOnLaunch() {
        settings.lockOnLaunch = true
        val controller = homeActivity(homeIntent()).start().resume()

        assertPrivateTaskIntent(
            controller.get(),
            fromHome = true,
            lockRequested = false,
        )
    }

    @Test
    fun explicitLockOnRoutingActivityTargetsThePrivateTask() {
        val controller = mainActivity(launcherIntent()).start().resume()
        assertTrue(awaitMainThreadResult { tryLockTask(controller.get()) })

        assertPrivateTaskIntent(
            controller.get(),
            fromHome = false,
            lockRequested = true,
        )
    }

    @Test
    fun explicitLockOnHomeActivityUsesThePrivateTaskOnAndroid6() {
        val controller = homeActivity(homeIntent()).start()
        assertTrue(awaitMainThreadResult { tryLockTask(controller.get()) })
        assertPrivateTaskIntent(
            controller.get(),
            fromHome = false,
            lockRequested = true,
        )
    }

    @Test
    fun android6HomeRedirectHidesOnlyTheHomeTaskFromRecents() {
        val home = homeActivity(homeIntent()).start()
        val homeTask = trackTaskForRecents(home.get())
        home.resume()
        assertTrue(shadowOf(homeTask).isExcludedFromRecents)

        val launcher = mainActivity(launcherIntent()).start().resume()
        val launcherTask = trackTaskForRecents(launcher.get())
        assertTrue(awaitMainThreadResult { tryLockTask(launcher.get()) })
        assertPrivateTaskIntent(
            launcher.get(),
            fromHome = false,
            lockRequested = true,
        )
        assertFalse(
            "normal LAUNCHER tasks must remain eligible for Recents",
            shadowOf(launcherTask).isExcludedFromRecents,
        )
    }

    @Test
    fun homeLaunchDoesNotOverridePendingNormalAppLockRequest() {
        settings.lockOnLaunch = true
        val launcher = mainActivity(launcherIntent()).start()
        val home = homeActivity(homeIntent()).start().resume()

        assertPrivateTaskIntent(home.get(), fromHome = true, lockRequested = false)
        launcher.resume()
        assertPrivateTaskIntent(
            launcher.get(),
            fromHome = false,
            lockRequested = true,
        )
    }

    @Test
    fun repeatedHomeIntentsCoalesceIntoOneRedirectOnResume() {
        val controller = homeActivity(homeIntent()).start().resume()
        assertPrivateTaskIntent(
            controller.get(),
            fromHome = true,
            lockRequested = false,
        )
        controller.newIntent(homeIntent())
        controller.newIntent(homeIntent())
        assertNull(shadowOf(controller.get()).nextStartedActivity)

        controller.pause().resume()
        assertPrivateTaskIntent(
            controller.get(),
            fromHome = true,
            lockRequested = false,
        )
        assertNull(shadowOf(controller.get()).nextStartedActivity)
    }

    @Test
    fun android6HomeRedirectDoesNotTakeOwnershipFromThePrivateKioskHost() {
        val home = homeActivity(homeIntent()).start().resume()
        assertPrivateTaskIntent(home.get(), fromHome = true, lockRequested = false)
        val private = privateActivity().start().resume()

        home.newIntent(homeIntent())
        home.pause().resume()

        assertPrivateTaskIntent(home.get(), fromHome = true, lockRequested = false)
        assertFalse(home.get().isApplicationEventHost())
        assertTrue(private.get().isApplicationEventHost())
        assertSame(private.get(), authenticationActivity())
    }

    @Test
    fun returningToTheRoutingActivityDoesNotRepeatItsConsumedLockRequest() {
        settings.lockOnLaunch = true
        val controller = mainActivity(launcherIntent()).start().resume()
        assertPrivateTaskIntent(
            controller.get(),
            fromHome = false,
            lockRequested = true,
        )

        controller.pause().stop().start().resume()
        awaitOwnerPreparation(controller.get())
        assertNull(shadowOf(controller.get()).nextStartedActivity)
    }

    @Test
    fun privateHostConsumesExplicitLockExtraBeforeASecondLaunch() {
        val launch =
            Intent(app, Android6KioskActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                putExtra(Constants.INTENT_ANDROID6_LOCK_TASK, true)
            }
        val controller = privateActivity(launch).start().resume()

        assertFalse(
            controller.get().intent.hasExtra(Constants.INTENT_ANDROID6_LOCK_TASK),
        )
        awaitMainThreadCondition { shadowLockTaskStarted(controller.get()) }
        assertTrue(shadowLockTaskStarted(controller.get()))
        controller
            .get()
            .stopLockTask() // Model the user deliberately unlocking the private
        // task.
        assertFalse(shadowLockTaskStarted(controller.get()))
        assertNull(shadowOf(controller.get()).nextStartedActivity)
        controller.pause().stop().start().resume()
        awaitOwnerPreparation(controller.get())
        assertFalse(
            "an old lock request must not replay",
            shadowLockTaskStarted(controller.get()),
        )
        assertNull(shadowOf(controller.get()).nextStartedActivity)
    }

    @Test
    fun privateHostDoesNotRedirectItselfOnHomeNewIntent() {
        val controller = privateActivity().start().resume()
        controller.newIntent(homeIntent())
        controller.pause().resume()

        assertNull(shadowOf(controller.get()).nextStartedActivity)
    }

    @Test
    fun latestStartedHostOwnsAndroid6ApplicationEvents() {
        val routing = mainActivity().start().resume()
        val private = privateActivity().start().resume()

        assertFalse(routing.get().isApplicationEventHost())
        assertTrue(private.get().isApplicationEventHost())
    }

    @Test
    fun stoppingCurrentHostTransfersOwnershipToAnotherStartedHost() {
        val routing = mainActivity().start().resume()
        val private = privateActivity().start().resume()

        private.pause().stop()

        assertTrue(
            "the remaining started host must own events",
            routing.get().isApplicationEventHost(),
        )
        assertFalse(
            "a stopped host must not keep ownership",
            private.get().isApplicationEventHost(),
        )
    }

    @Test
    fun onlyTheRemainingStartedHostCanClaimMqttAfterTheActiveHostStops() {
        val routing = mainActivity().start().resume()
        val private = privateActivity().start().resume()
        // Enable the claim gate after the starts so no transport is opened by this
        // policy test.
        settings.mqttEnabled = true
        assertFalse(canClaimMqtt(routing.get()))
        assertTrue(canClaimMqtt(private.get()))

        private.pause().stop()

        assertTrue(canClaimMqtt(routing.get()))
        assertFalse(canClaimMqtt(private.get()))
    }

    @Test
    fun stoppingAnInactiveHostCannotStealTheCurrentOwnersEvents() {
        val routing = mainActivity().start().resume()
        val private = privateActivity().start().resume()

        routing.pause().stop()

        assertFalse(routing.get().isApplicationEventHost())
        assertTrue(private.get().isApplicationEventHost())
    }

    @Test
    fun stoppedHostRemainsEventOwnerWhenNoOtherHostIsStarted() {
        val private = privateActivity().start().resume()
        private.pause().stop()

        assertTrue(private.get().isApplicationEventHost())
    }

    @Test
    fun restartingAnOlderHostRestoresItsOwnership() {
        val routing = mainActivity().start().resume()
        val private = privateActivity().start().resume()
        private.pause().stop()
        assertTrue(routing.get().isApplicationEventHost())

        private.start().resume()
        assertFalse(routing.get().isApplicationEventHost())
        assertTrue(private.get().isApplicationEventHost())
    }

    @Test
    fun destroyingCurrentHostSelectsRemainingStartedHost() {
        val routing = mainActivity().start().resume()
        val private = privateActivity().start().resume()
        private.pause().stop().destroy()
        activities.remove(private)

        assertTrue(routing.get().isApplicationEventHost())
    }

    @Test
    fun normalAndHomeTasksHaveOneActiveEventHostOnAndroid9() {
        setSdk(Build.VERSION_CODES.P)
        val launcher = mainActivity(launcherIntent()).start().resume()
        val home = homeActivity(homeIntent()).start().resume()

        assertFalse(launcher.get().isApplicationEventHost())
        assertTrue(home.get().isApplicationEventHost())
        assertNull(shadowOf(home.get()).nextStartedActivity)

        home.pause().stop()
        assertTrue(launcher.get().isApplicationEventHost())
        assertFalse(home.get().isApplicationEventHost())
        home.start().resume()
        assertFalse(launcher.get().isApplicationEventHost())
        assertTrue(home.get().isApplicationEventHost())
    }

    @Test
    fun stoppingHomeRebindsAuthenticationToTheRemainingStartedLauncher() {
        setSdk(Build.VERSION_CODES.P)
        val launcher = mainActivity(launcherIntent()).start().resume()
        val home = homeActivity(homeIntent()).start().resume()

        assertSame(home.get(), authenticationActivity())
        home.pause().stop()

        assertTrue(launcher.get().isApplicationEventHost())
        assertSame(launcher.get(), authenticationActivity())
    }

    @Test
    fun resumingAnAlreadyStartedLauncherRestoresUiAndAuthenticationOwnership() {
        setSdk(Build.VERSION_CODES.P)
        val launcher = mainActivity(launcherIntent()).start().resume()
        launcher.pause()
        val home = homeActivity(homeIntent()).start().resume()
        home.pause()

        launcher.resume()

        assertTrue(launcher.get().isApplicationEventHost())
        assertFalse(home.get().isApplicationEventHost())
        assertSame(launcher.get(), authenticationActivity())
    }

    @Test
    fun ownershipDoesNotChangeWhenTheSdkGateChanges() {
        val routing = mainActivity().start().resume()
        val private = privateActivity().start().resume()
        assertFalse(routing.get().isApplicationEventHost())
        setSdk(Build.VERSION_CODES.P)
        try {
            assertFalse(routing.get().isApplicationEventHost())
            assertTrue(private.get().isApplicationEventHost())
        } finally {
            setSdk(Build.VERSION_CODES.M)
        }
    }

    private fun mainActivity(
        intent: Intent = launcherIntent(),
    ): ActivityController<MainActivity> =
        Robolectric.buildActivity(MainActivity::class.java, intent).create().also {
            activities.add(it)
        }

    private fun homeActivity(
        intent: Intent = homeIntent(),
    ): ActivityController<HomeActivity> =
        Robolectric.buildActivity(HomeActivity::class.java, intent).create().also {
            activities.add(it)
        }

    private fun privateActivity(
        intent: Intent = Intent(app, Android6KioskActivity::class.java),
    ): ActivityController<Android6KioskActivity> =
        Robolectric.buildActivity(Android6KioskActivity::class.java, intent)
            .create()
            .also {
                activities.add(it)
            }

    private fun launcherIntent() =
        Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setClass(app, MainActivity::class.java)
        }

    private fun homeIntent() =
        Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            setClass(app, HomeActivity::class.java)
        }

    private fun assertPrivateTaskIntent(
        activity: MainActivity,
        fromHome: Boolean,
        lockRequested: Boolean,
    ): Intent {
        awaitMainThreadCondition {
            shadowOf(activity).peekNextStartedActivity() != null
        }
        val redirect = shadowOf(activity).nextStartedActivity
        assertNotNull("private kiosk redirect", redirect)
        requireNotNull(redirect)
        assertEquals(
            Android6KioskActivity::class.java.name,
            redirect.component?.className,
        )
        assertEquals(Intent.ACTION_MAIN, redirect.action)
        assertTrue(redirect.hasCategory(Intent.CATEGORY_LAUNCHER))
        assertFalse(redirect.hasCategory(Intent.CATEGORY_HOME))
        assertTrue(redirect.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(redirect.flags and Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED != 0)
        assertEquals(
            fromHome,
            redirect.getBooleanExtra(Constants.INTENT_HOME_LAUNCH, false),
        )
        assertEquals(
            lockRequested,
            redirect.getBooleanExtra(Constants.INTENT_ANDROID6_LOCK_TASK, false),
        )
        return redirect
    }

    @Suppress(
        "DEPRECATION",
    ) // RecentTaskInfo.id is used on API 23.
    private fun trackTaskForRecents(
        activity: MainActivity,
    ): ActivityManager.AppTask {
        val task = ShadowAppTask.newInstance()
        shadowOf(task)
            .setTaskInfo(
                ActivityManager.RecentTaskInfo().apply { id = activity.taskId },
            )
        val manager =
            app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(manager).setAppTasks(listOf(task))
        return task
    }

    private fun authenticationActivity(): MainActivity? =
        ReflectionHelpers.getField<Any>(AuthenticationManager, "activity")
            as? MainActivity

    private fun canClaimMqtt(activity: MainActivity): Boolean =
        ReflectionHelpers.callInstanceMethod(activity, "canHandleMqttMessages")

    private fun awaitOwnerPreparation(activity: MainActivity) {
        awaitMainThreadCondition {
            ReflectionHelpers.getField(activity, "ownerReadyForLock") &&
                ReflectionHelpers.getField<Job?>(activity, "launchLockJob")
                    ?.isActive != true
        }
    }

    @Suppress(
        "DEPRECATION",
    ) // Robolectric's lock-task flag has no non-deprecated shadow accessor.
    private fun shadowLockTaskStarted(activity: MainActivity): Boolean =
        shadowOf(activity).isLockTask

    private fun setSdk(sdk: Int) =
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)

    private fun monitoringField(name: String) =
        LockStateSingleton.javaClass.getDeclaredField(name).apply {
            isAccessible = true
        }
}
