package uk.nktnet.webviewkiosk.ui.screens

import android.content.ClipboardManager
import android.os.Build
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import java.time.Duration
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.shadows.ShadowDialog
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Screen
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.UserSettingsKeys
import uk.nktnet.webviewkiosk.config.awaitMainThreadCondition
import uk.nktnet.webviewkiosk.config.option.SettingsAuthRequirementOption
import uk.nktnet.webviewkiosk.managers.MqttManager
import uk.nktnet.webviewkiosk.ui.components.setting.LocalSettingsSearchTarget
import uk.nktnet.webviewkiosk.ui.components.setting.SETTINGS_SEARCH_FLASH_DELAY_MS
import uk.nktnet.webviewkiosk.ui.components.setting.SettingsSearchTarget

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], qualifiers = "w400dp-h480dp")
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsSearchScrollTest {
    private lateinit var controller: ActivityController<AppCompatActivity>
    private lateinit var view: ComposeView
    private lateinit var recomposer: Recomposer
    private val roots = mutableListOf<ViewRootForTest>()
    private val clock = BroadcastFrameClock()
    private var frameTime = 0L
    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        // Android grants this declared signature permission to the app's UID.
        shadowOf(context)
            .grantPermissions(
                "${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
            )
        ViewRootForTest.onViewCreatedCallback = { roots += it }
        controller =
            Robolectric.buildActivity(AppCompatActivity::class.java)
                .setup()
                .visible()
        val activity = controller.get()
        recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        view = ComposeView(activity)
        view.setParentCompositionContext(recomposer)
        activity.setContentView(view)
    }

    @After
    fun tearDown() {
        view.disposeComposition()
        recomposer.cancel()
        scope.cancel()
        controller.pause().stop().destroy()
        ViewRootForTest.onViewCreatedCallback = null
    }

    @Test
    fun openingALateSettingBringsTheActualRowIntoTheViewport() {
        val activity = controller.get()
        val title =
            activity.getString(R.string.appearance_show_loading_progress_bar_title)
        view.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalSettingsSearchTarget provides
                        SettingsSearchTarget(
                            UserSettingsKeys.Appearance.SHOW_LOADING_PROGRESS_BAR,
                        ) {},
                ) {
                    SettingsAppearanceScreen(NavController(activity))
                }
            }
        }
        repeat(30) { renderFrame(advanceTime = false) }

        val nodes =
            roots
                .filter { it.view.isAttachedToWindow }
                .flatMap {
                    it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
                }
        val label = nodes.first { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any {
                it.text == title
            } == true
        }
        val scroll =
            nodes
                .first {
                    it.config.getOrNull(
                        SemanticsProperties.VerticalScrollAxisRange,
                    ) != null
                }
                .config[SemanticsProperties.VerticalScrollAxisRange]

        assertTrue("A late setting must require scrolling", scroll.maxValue() > 0f)
        assertTrue("The destination should scroll past the top", scroll.value() > 0f)
        assertTrue(
            "The target should be within the screen: ${label.boundsInRoot}",
            label.boundsInRoot.bottom <= 480f && label.boundsInRoot.top >= 0f,
        )
    }

    @Test
    fun flashesOnlyOnceAfterScrollingAndWaiting() {
        assertEquals(
            "Wait a full second before flashing",
            1_000L,
            SETTINGS_SEARCH_FLASH_DELAY_MS,
        )
        val activity = controller.get()
        var consumed = 0
        view.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalSettingsSearchTarget provides
                        SettingsSearchTarget(
                            UserSettingsKeys.Appearance.SHOW_LOADING_PROGRESS_BAR,
                        ) {
                            consumed++
                        },
                ) {
                    SettingsAppearanceScreen(NavController(activity))
                }
            }
        }

        repeat(15) { renderFrame(advanceTime = true) }
        assertEquals("Do not flash before the scroll and delay", 0, consumed)

        repeat(130) { renderFrame(advanceTime = true) }
        assertEquals(
            "The highlight must finish and consume its request",
            1,
            consumed,
        )

        repeat(20) { renderFrame(advanceTime = true) }
        assertEquals("The same selection must not flash again", 1, consumed)
    }

    @Test
    fun actualScreenRowsAgreeWithTheRegistryForEverySetting() {
        val activity = controller.get()
        // Topic previews need the same static configuration as the app startup.
        // Avoid creating or connecting a broker client in this UI test.
        MqttManager.updateConfig(activity, rebuildClient = false)
        for (page in settingsPages.filter { it.settings.isNotEmpty() }) {
            view.setContent {
                MaterialTheme { page.content(NavController(activity)) }
            }
            repeat(5) { renderFrame(advanceTime = false) }
            val actual =
                roots
                    .asSequence()
                    .filter { it.view.isAttachedToWindow }
                    .flatMap {
                        it.semanticsOwner.getAllSemanticsNodes(
                            mergingEnabled = false,
                        )
                    }
                    .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
                    .filter { it.startsWith("settings_target:") }
                    .map { it.removePrefix("settings_target:") }
                    .toSet()
            assertEquals(
                "Incorrect searchable rows on ${page.route}",
                page.settings.map { it.key }.toSet(),
                actual,
            )
            view.disposeComposition()
        }
    }

    @Test
    fun informationAndActionTargetsExistOnTheirActualScreens() {
        for (screen in listOf(Screen.SettingsAbout, Screen.SettingsMoreActions)) {
            val page = settingsPages.single { it.screen == screen }
            view.setContent {
                MaterialTheme { page.content(NavController(controller.get())) }
            }
            val expected =
                page.items.map { (titleRes, kind) ->
                    settingsItemTargetId(controller.get(), kind, titleRes)
                }
            fun actualTargets() =
                roots
                    .filter { it.view.isAttachedToWindow }
                    .flatMap {
                        it.semanticsOwner.getAllSemanticsNodes(
                            mergingEnabled = false,
                        )
                    }
                    .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
                    .toSet()

            // System information for the About page is loaded on a worker.
            // Pump frames until every real search target has been composed.
            awaitMainThreadCondition {
                renderFrame(advanceTime = false)
                val actual = actualTargets()
                expected.all { "settings_target:$it" in actual }
            }
            val actual = actualTargets()
            for (id in expected) {
                assertTrue(
                    "Missing target $id on ${page.route}",
                    "settings_target:$id" in actual,
                )
            }
            view.disposeComposition()
        }
    }

    @Test
    fun everySearchablePageExistsInTheActualNavigationGraph() {
        lateinit var navigation: NavHostController
        view.setContent {
            MaterialTheme {
                navigation = rememberNavController()
                SetupNavHost(navigation) { Text("Webview") }
            }
        }
        repeat(5) { renderFrame(advanceTime = false) }
        val settingsGraph =
            navigation.graph.findNode("settings_list")
                as androidx.navigation.NavGraph
        for (page in settingsPages) {
            assertEquals(page.route, settingsGraph.findNode(page.route)?.route)
        }
    }

    @Test
    fun settingsSearchKeepsRowsStableAndDelaysProgressWhileTyping() {
        val activity = controller.get()
        val tasks = ArrayDeque<Runnable>()
        val dispatcher =
            object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    tasks.addLast(block)
                }
            }
        var builds = 0
        val session =
            SettingsSearchSession(dispatcher) {
                builds++
                SettingsSearchIndex(activity)
            }
        val navigation = NavController(activity)
        val firstKey = UserSettingsKeys.WebBrowsing.ALLOW_PULL_TO_REFRESH
        val secondKey = UserSettingsKeys.UnifiedPush.VAPID_PUBLIC_KEY
        val firstTitle = activity.getString(settingDefinition(firstKey).titleRes)
        val secondTitle = activity.getString(settingDefinition(secondKey).titleRes)
        val noResults = activity.getString(R.string.settings_search_no_results)
        val homeTitle = activity.getString(R.string.settings_web_content_title)

        view.setContent {
            MaterialTheme { SettingsListScreen(navigation, session) }
        }

        fun render() {
            repeat(5) { renderFrame(advanceTime = false) }
        }

        fun advanceTime(millis: Long) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
            render()
        }

        fun enterQuery(query: String) {
            val field =
                mergedNodes().single {
                    it.config.getOrNull(SemanticsProperties.TestTag) ==
                        "settings_search_field"
                }
            assertTrue(
                field.config[SemanticsActions.SetText]
                    .action
                    ?.invoke(
                        AnnotatedString(query),
                    ) == true,
            )
            render()
        }

        fun row(text: String) =
            mergedNodes().firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any {
                    it.text == text
                } == true
            }

        fun hasText(text: String) = row(text) != null

        fun isDisabled(text: String) =
            SemanticsProperties.Disabled in requireNotNull(row(text)).config

        fun isLoading(): Boolean =
            mergedNodes().any {
                it.config.getOrNull(SemanticsProperties.TestTag) ==
                    "settings_search_loading"
            }

        fun finishSearches() {
            while (tasks.isNotEmpty()) {
                tasks.removeFirst().run()
            }
            render()
        }

        render()
        assertTrue(hasText(homeTitle))
        assertTrue(tasks.isEmpty())
        assertEquals(0, builds)

        val homeBounds = requireNotNull(row(homeTitle)).boundsInRoot
        enterQuery(firstKey)
        assertFalse("Fast searches must not flash the progress bar", isLoading())
        assertEquals(homeBounds, row(homeTitle)?.boundsInRoot)
        assertTrue(isDisabled(homeTitle))
        assertFalse(hasText(noResults))
        advanceTime(150)
        enterQuery(secondKey.dropLast(1))
        assertFalse(isLoading())
        advanceTime(150)
        assertTrue(isLoading())
        assertEquals(homeBounds, row(homeTitle)?.boundsInRoot)
        finishSearches()
        assertTrue(hasText(secondTitle))
        assertFalse(hasText(firstTitle))
        assertFalse(isLoading())
        assertEquals(1, builds)

        val resultBounds = requireNotNull(row(secondTitle)).boundsInRoot
        enterQuery(secondKey)
        assertFalse(isLoading())
        assertEquals(resultBounds, row(secondTitle)?.boundsInRoot)
        assertTrue(isDisabled(secondTitle))
        finishSearches()
        assertFalse(isDisabled(secondTitle))

        enterQuery(firstKey)
        enterQuery("unlikely-setting-query-123456")
        assertFalse(isLoading())
        assertTrue(hasText(secondTitle))
        assertFalse(hasText(noResults))
        finishSearches()
        assertTrue(hasText(noResults))
        assertFalse(hasText(firstTitle))
        assertFalse(hasText(secondTitle))

        enterQuery(firstKey)
        assertFalse(isLoading())
        enterQuery("")
        assertTrue(hasText(homeTitle))
        finishSearches()
        advanceTime(300)
        assertTrue(hasText(homeTitle))
        assertFalse(isDisabled(homeTitle))
        assertFalse(hasText(firstTitle))
        assertFalse(hasText(noResults))
        assertFalse(isLoading())

        enterQuery(firstKey)
        assertFalse(isLoading())
        finishSearches()
        advanceTime(300)
        assertTrue(hasText(firstTitle))
        assertFalse(isLoading())
        assertEquals(1, builds)
    }

    @Test
    fun duplicateTranslatedLabelsStillTargetOnlyTheSelectedKey() {
        var consumed = 0
        view.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalSettingsSearchTarget provides
                        SettingsSearchTarget("selected") { consumed++ },
                ) {
                    androidx.compose.foundation.layout.Column {
                        uk.nktnet.webviewkiosk.ui.components.setting.fields
                            .GenericSettingFieldItem(
                                settingKey = "other",
                                label = "Same label",
                                value = "",
                                restricted = false,
                                onClick = {},
                            ) {
                                Text(it)
                            }
                        uk.nktnet.webviewkiosk.ui.components.setting.fields
                            .GenericSettingFieldItem(
                                settingKey = "selected",
                                label = "Same label",
                                value = "",
                                restricted = false,
                                onClick = {},
                            ) {
                                Text(it)
                            }
                    }
                }
            }
        }
        repeat(150) { renderFrame(advanceTime = true) }
        assertEquals(
            "Only the selected stable identity consumes the request",
            1,
            consumed,
        )
    }

    @Test
    fun importAndExportResultsOpenTheExistingDialogAndConsumeTheRequest() {
        for (title in listOf(R.string.ui_import, R.string.ui_export)) {
            val target = mutableStateOf<SettingsSearchTarget?>(null)
            var consumed = 0
            val id =
                settingsItemTargetId(
                    controller.get(),
                    SettingsSearchResultKind.ACTION,
                    title,
                )
            val navigation = NavController(controller.get())
            view.setContent {
                MaterialTheme {
                    CompositionLocalProvider(
                        LocalSettingsSearchTarget provides target.value,
                    ) {
                        SettingsListScreen(navigation)
                    }
                }
            }
            // Search navigation reuses an already measured activity window.
            repeat(4) { renderFrame(advanceTime = false) }
            val previousDialog = ShadowDialog.getLatestDialog()
            target.value =
                SettingsSearchTarget(id) {
                    consumed++
                    target.value = null
                }
            // Verify dialog creation and one-shot consumption before platform
            // traversal. Rendering the existing tabbed dialogs is independent
            // of search and stalls in Robolectric's intrinsic text measurement.
            repeat(3) {
                Snapshot.sendApplyNotifications()
                frameTime += 16_000_000L
                clock.sendFrame(frameTime)
            }
            assertEquals(1, consumed)
            val dialog = ShadowDialog.getLatestDialog()
            assertTrue(
                "Search must open a fresh tool dialog",
                dialog != null && dialog !== previousDialog && dialog.isShowing,
            )
            view.disposeComposition()
        }
    }

    @Test
    fun tapCountSearchResultRejectsInvalidPastedNumbers() {
        val activity = controller.get()
        val settings = UserSettings(activity)
        settings.settingsAuthRequirement = SettingsAuthRequirementOption.OFF
        settings.kioskControlPanelRequiredTaps = 23
        val title =
            activity.getString(R.string.web_browsing_kiosk_control_panel_taps_title)
        val save = activity.getString(R.string.ui_save)
        view.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalSettingsSearchTarget provides
                        SettingsSearchTarget(
                            UserSettingsKeys.WebBrowsing.KIOSK_CONTROL_PANEL_TAPS,
                        ) {},
                ) {
                    SettingsWebBrowsingScreen(NavController(activity))
                }
            }
        }
        repeat(30) { renderFrame(advanceTime = false) }

        click(title)
        for (value in listOf("1.9", "-19")) {
            enterText(value)
            click(save)
            assertEquals(23, settings.kioskControlPanelRequiredTaps)
            assertTrue(ShadowDialog.getLatestDialog()?.isShowing == true)
        }

        enterText("19")
        click(save)
        assertEquals(19, settings.kioskControlPanelRequiredTaps)
    }

    @Test
    fun willTopicRejectsAnEmptyExpansionButClearingRestoresTheDefault() {
        val activity = controller.get()
        val settings = UserSettings(activity)
        settings.settingsAuthRequirement = SettingsAuthRequirementOption.OFF
        settings.mqttWillTopic = "test/will"
        settings.mqttUsername = ""
        MqttManager.updateConfig(activity, rebuildClient = false)
        val save = activity.getString(R.string.ui_save)

        openTopicSetting(UserSettingsKeys.Mqtt.Will.TOPIC)
        enterText($$"${USERNAME}")
        click(save)
        assertEquals("test/will", settings.mqttWillTopic)
        assertTrue(ShadowDialog.getLatestDialog()?.isShowing == true)

        enterText("")
        click(save)
        assertEquals("wk/will", settings.mqttWillTopic)
    }

    @Test
    fun clientIdPreviewUsesTheSavedUsernameBeforeReconnect() {
        showMqttTemplate(clientId = true)
        assertMqttPreview("client-updated")
    }

    @Test
    fun copiedClientIdUsesTheSavedUsernameBeforeReconnect() {
        showMqttTemplate(clientId = true)
        val activity = controller.get()
        val title =
            activity.getString(
                settingDefinition(UserSettingsKeys.Mqtt.Connection.CLIENT_ID)
                    .titleRes,
            )
        val row =
            mergedNodes().first { node ->
                node.config.getOrNull(SemanticsActions.OnLongClick) != null &&
                    node.config.getOrNull(SemanticsProperties.Text)?.any {
                        it.text == title
                    } == true
            }
        assertTrue(row.config[SemanticsActions.OnLongClick].action?.invoke() == true)
        repeat(6) { renderFrame(advanceTime = false) }
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        assertEquals(
            "client-updated",
            clipboard.primaryClip?.getItemAt(0)?.text?.toString(),
        )
    }

    @Test
    fun clientIdPreviewRefreshesWhenUsernameIsSavedOnTheSamePage() {
        showMqttTemplate(clientId = true)
        val activity = controller.get()
        click(
            activity.getString(
                settingDefinition(UserSettingsKeys.Mqtt.Connection.USERNAME)
                    .titleRes,
            ),
        )
        enterText("next")
        click(activity.getString(R.string.ui_save))
        assertEquals("next", UserSettings(activity).mqttUsername)
        assertMqttPreview("client-next")
    }

    @Test
    fun willPayloadPreviewUsesTheSavedUsernameBeforeReconnect() {
        showMqttTemplate(clientId = false)
        assertMqttPreview("offline-updated")
    }

    private fun assertMqttPreview(expected: String) {
        val labels =
            mergedNodes().flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map {
                    it.text
                }
            }
        assertTrue("Expected $expected in $labels", expected in labels)
    }

    private fun showMqttTemplate(clientId: Boolean) {
        val activity = controller.get()
        val settings = UserSettings(activity)
        settings.settingsAuthRequirement = SettingsAuthRequirementOption.OFF
        settings.mqttUsername = "previous"
        MqttManager.updateConfig(activity, rebuildClient = false)
        settings.mqttUsername = "updated"
        settings.mqttClientId = $$"client-${USERNAME}"
        settings.mqttWillPayload = $$"offline-${USERNAME}"
        val key =
            if (clientId) {
                UserSettingsKeys.Mqtt.Connection.CLIENT_ID
            } else {
                UserSettingsKeys.Mqtt.Will.PAYLOAD
            }
        val setting = settingDefinition(key)
        val page = settingsPages.single { setting in it.settings }
        view.setContent {
            MaterialTheme { page.content(NavController(activity)) }
        }
        repeat(10) { renderFrame(advanceTime = false) }
    }

    @Test
    fun topicEditorsValidateWithTheSavedUsernameAndKeepValidTemplatesRaw() {
        val activity = controller.get()
        val settings = UserSettings(activity)
        settings.settingsAuthRequirement = SettingsAuthRequirementOption.OFF
        settings.mqttUsername = "previous"
        MqttManager.updateConfig(activity, rebuildClient = false)
        settings.mqttUsername = "person+tag@example.com"
        val save = activity.getString(R.string.ui_save)
        val valid = $$"wk/${APP_VERSION}/test"
        for (key in
            listOf(
                UserSettingsKeys.Mqtt.Will.TOPIC,
                UserSettingsKeys.Mqtt.Topics.Publish.Event.TOPIC,
                UserSettingsKeys.Mqtt.Topics.Publish.Response.TOPIC,
                UserSettingsKeys.Mqtt.Topics.Subscribe.Command.TOPIC,
                UserSettingsKeys.Mqtt.Topics.Subscribe.Request.TOPIC,
                UserSettingsKeys.Mqtt.Topics.Subscribe.Settings.TOPIC,
            )) {
            val initial = settings.exportJson().getString(key)
            openTopicSetting(key)
            enterText($$"wk/${USERNAME}/test")
            click(save)
            assertEquals(key, initial, settings.exportJson().getString(key))
            assertTrue(key, ShadowDialog.getLatestDialog()?.isShowing == true)

            enterText(valid)
            click(save)
            assertEquals(key, valid, settings.exportJson().getString(key))
            view.disposeComposition()
        }
    }

    private fun openTopicSetting(key: String) {
        val activity = controller.get()
        val setting = settingDefinition(key)
        val page = settingsPages.single { setting in it.settings }
        view.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalSettingsSearchTarget provides SettingsSearchTarget(key) {},
                ) {
                    page.content(NavController(activity))
                }
            }
        }
        repeat(10) { renderFrame(advanceTime = false) }
        click(activity.getString(setting.titleRes))
    }

    private fun mergedNodes() =
        roots
            .filter { it.view.isAttachedToWindow }
            .flatMap {
                it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
            }

    private fun click(text: String) {
        val node =
            mergedNodes().first { candidate ->
                candidate.config.getOrNull(SemanticsActions.OnClick) != null &&
                    candidate.config.getOrNull(SemanticsProperties.Text)?.any {
                        it.text == text
                    } == true
            }
        assertTrue(
            node.config[SemanticsActions.OnClick].action?.invoke() == true,
        )
        repeat(6) { renderFrame(advanceTime = false) }
    }

    private fun enterText(text: String) {
        val editor =
            mergedNodes().first {
                it.config.getOrNull(SemanticsActions.SetText) != null
            }
        assertTrue(
            editor.config[SemanticsActions.SetText]
                .action
                ?.invoke(AnnotatedString(text)) == true,
        )
        repeat(6) { renderFrame(advanceTime = false) }
    }

    private fun renderFrame(advanceTime: Boolean) {
        Snapshot.sendApplyNotifications()
        if (advanceTime) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        } else {
            shadowOf(Looper.getMainLooper()).idle()
        }
        frameTime += 16_000_000L
        clock.sendFrame(frameTime)
        shadowOf(Looper.getMainLooper()).idle()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, 400, 480)
        roots
            .filter { it.view.isAttachedToWindow }
            .forEach { it.measureAndLayoutForTest() }
    }
}
