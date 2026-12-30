package uk.nktnet.webviewkiosk.utils.webview

import android.content.Context
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.security.KeyChain
import androidx.room.Room
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.data.mutualtls.MutualTlsAliasRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.M, Build.VERSION_CODES.P])
@LooperMode(LooperMode.Mode.PAUSED)
class MutualTlsSelectionTest {
    private lateinit var context: Context
    private lateinit var database: WebviewKioskDatabase
    private lateinit var repository: MutualTlsAliasRepository
    private val rule = MutualTlsRule("example.com", 443, null)
    // Selection tests exercise ordering and policy rather than KeyChain
    // cryptography.
    private val credentials =
        object : PrivateKey {
            override fun getAlgorithm() = "RSA"

            override fun getFormat() = "PKCS#8"

            override fun getEncoded() = byteArrayOf()
        } to emptyArray<X509Certificate>()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context
            .getSharedPreferences("system_settings", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        database =
            Room.inMemoryDatabaseBuilder(context, WebviewKioskDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        repository = MutualTlsAliasRepository(context, { database }, { it.run() }) {}
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun configuredAliasBypassesRememberedStorageAndCannotBeSubstituted() =
        runBlocking {
            val configured = rule.copy(alias = "configured")
            val unusedStorage =
                MutualTlsAliasRepository(
                    context,
                    { error("Configured alias must not query Room") },
                    { it.run() },
                ) {
                    error("Unexpected storage failure")
                }
            val valid =
                selectMutualTlsCredentials(
                    configured,
                    unusedStorage,
                    unusedStorage.revision,
                    { true },
                    { error("Should not prompt") },
                    { alias ->
                        assertEquals("configured", alias)
                        credentials
                    },
                )
            assertSame(credentials, valid?.credentials)
            val main = shadowOf(Looper.getMainLooper())
            main.idleFor(Duration.ofHours(1))
            var attempts = 0
            val rejected =
                selectOnMain(
                    configured,
                    unusedStorage,
                    chooseAlias = { preselected ->
                        assertEquals("configured", preselected)
                        "different"
                    },
                ) {
                    attempts++
                    null
                }
            main.idleFor(Duration.ofSeconds(10))
            assertTrue(rejected.isCompleted)
            assertNull(rejected.await())
            assertEquals(5, attempts)
        }

    @Test
    fun rememberedAliasIsLoadedWithoutPrompt() = runBlocking {
        repository.remember(rule.siteKey, "saved", repository.revision).await()
        rejectAliasWrites()
        val result =
            selectMutualTlsCredentials(
                rule,
                repository,
                repository.revision,
                { true },
                { error("Should not prompt") },
                { alias ->
                    assertEquals("saved", alias)
                    credentials
                },
            )
        assertSame(credentials, result?.credentials)
        assertTrue(repository.isAvailable)
    }

    // Run retries on the paused main looper so the tests can advance virtual time.
    private fun CoroutineScope.selectOnMain(
        site: MutualTlsRule = rule,
        aliases: MutualTlsAliasRepository = repository,
        chooseAlias: suspend (String?) -> String? = { error("Should not prompt") },
        loadAlias: suspend (String) -> MutualTlsCredentials?,
    ) =
        async(Dispatchers.Main.immediate) {
            selectMutualTlsCredentials(
                site,
                aliases,
                aliases.revision,
                { true },
                chooseAlias,
                loadAlias,
            )
        }

    @Test
    fun navigationDuringRetryDoesNotPromptForThePreviousSite() = runBlocking {
        repository.remember(rule.siteKey, "saved", repository.revision).await()
        val navigation = WebViewNavigationSession { true }
        val loads = mutableListOf<String>()
        var prompts = 0
        try {
            navigation.beginLoad("https://example.com/", null, null)
            val requests = navigation.documentCertificateScope(this)
            val selections =
                listOf(rule, rule.copy(alias = "configured")).map { site ->
                    requests.selectOnMain(
                        site,
                        chooseAlias = {
                            prompts++
                            null
                        },
                    ) { alias ->
                        loads.add(alias)
                        null
                    }
                }

            assertEquals(listOf("saved", "configured"), loads)
            navigation.beginLoad("https://elsewhere.example/", null, null)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))

            assertTrue(selections.all { it.isCancelled })
            assertEquals(listOf("saved", "configured"), loads)
            assertEquals(0, prompts)
            assertEquals("saved", database.mutualTlsAliasDao().alias(rule.siteKey))
            val nextSite = rule.copy(host = "elsewhere.example", alias = "next")
            val next =
                navigation.documentCertificateScope(this).selectOnMain(nextSite) {
                    credentials
                }
            assertSame(credentials, next.await()?.credentials)
        } finally {
            navigation.dispose()
        }
    }

    @Test
    fun supersededPickerResultCannotSaveAnAliasOnTheNextPage() = runBlocking {
        val navigation = WebViewNavigationSession { true }
        val picker = CompletableDeferred<String>()
        var loaded = false
        try {
            navigation.beginLoad("https://example.com/", null, null)
            val selection =
                navigation.documentCertificateScope(this).selectOnMain(
                    chooseAlias = { picker.await() },
                ) {
                    loaded = true
                    credentials
                }
            assertTrue(selection.isActive)
            navigation.mainFrameNavigation(
                "https://other.example/",
                isRedirect = false,
            )
            picker.complete("late")
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(selection.isCancelled)
            assertFalse(loaded)
            assertNull(database.mutualTlsAliasDao().alias(rule.siteKey))
        } finally {
            navigation.dispose()
        }
    }

    @Test
    fun knownAliasesRecoverAfterBootWithoutForgettingOrPrompting() = runBlocking {
        verifyKnownAliasesRecover()
    }

    @Test
    fun firstUnlockHoursAfterBootStillRetriesSavedAndConfiguredAliases() =
        runBlocking {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofHours(2))
            verifyKnownAliasesRecover()
        }

    private suspend fun CoroutineScope.verifyKnownAliasesRecover() {
        repository.remember(rule.siteKey, "saved", repository.revision).await()
        rejectAliasWrites()
        val main = shadowOf(Looper.getMainLooper())
        val cases =
            listOf(rule to 10_000L, rule.copy(alias = "configured") to 1_000L)
        for ([site, waitMs] in cases) {
            val readyAt = SystemClock.elapsedRealtime() + waitMs
            val selection =
                selectOnMain(site) { alias ->
                    assertEquals(site.alias ?: "saved", alias)
                    credentials.takeIf { SystemClock.elapsedRealtime() >= readyAt }
                }
            main.idleFor(Duration.ofMillis(waitMs - 1))
            assertEquals("saved", database.mutualTlsAliasDao().alias(rule.siteKey))
            assertFalse(selection.isCompleted)
            main.idleFor(Duration.ofMillis(1))
            assertTrue(selection.isCompleted)
            assertSame(credentials, selection.await()?.credentials)
            assertTrue(repository.isAvailable)
        }
    }

    @Test
    fun slowKeyChainCallsCountTowardsTheRetryWindow() = runBlocking {
        val startedAt = SystemClock.elapsedRealtime()
        val attempts = mutableListOf<Long>()
        val selection =
            selectOnMain(rule.copy(alias = "configured")) {
                attempts.add(SystemClock.elapsedRealtime() - startedAt)
                if (attempts.size == 1) {
                    delay(5_500.milliseconds)
                    null
                } else {
                    credentials
                }
            }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
        assertEquals(listOf(0L, 6_000L), attempts)
        assertTrue(selection.isCompleted)
        assertSame(credentials, selection.await()?.credentials)
    }

    @Test
    fun invalidationDuringKeyChainRetryStopsBeforeAnotherLookupOrPrompt() =
        runBlocking {
            repository.remember(rule.siteKey, "saved", repository.revision).await()
            var loads = 0
            val selection = selectOnMain {
                loads++
                null
            }
            assertEquals(1, loads)
            repository.retain(setOf(rule.siteKey)).await()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            assertTrue(selection.isCompleted)
            assertNull(selection.await())
            assertEquals(1, loads)
            assertEquals("saved", database.mutualTlsAliasDao().alias(rule.siteKey))
        }

    @Test
    fun interruptedRetryCannotForgetAliasIfPolicyRecovers() = runBlocking {
        repository.remember(rule.siteKey, "saved", repository.revision).await()
        var unavailable = false
        val result =
            selectMutualTlsCredentials(
                rule,
                repository,
                repository.revision,
                isActive = {
                    val current = !unavailable
                    unavailable = false
                    current
                },
                chooseAlias = { error("Interrupted lookup must not prompt") },
                loadAlias = {
                    unavailable = true
                    null
                },
            )
        assertNull(result)
        assertEquals("saved", database.mutualTlsAliasDao().alias(rule.siteKey))
    }

    @Test
    fun cancellingDuringRetryLeavesTheRememberedAliasIntact() = runBlocking {
        repository.remember(rule.siteKey, "saved", repository.revision).await()
        var loads = 0
        val selection = selectOnMain {
            loads++
            null
        }
        selection.cancelAndJoin()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertEquals(1, loads)
        assertEquals("saved", database.mutualTlsAliasDao().alias(rule.siteKey))
    }

    @Test
    fun inaccessibleRememberedAliasIsRemovedAndPickerCanReplaceIt() = runBlocking {
        repository.remember(rule.siteKey, "expired", repository.revision).await()
        var prompts = 0
        val selection =
            selectOnMain(
                chooseAlias = { preselected ->
                    prompts++
                    assertEquals("expired", preselected)
                    assertNull(database.mutualTlsAliasDao().alias(rule.siteKey))
                    "replacement"
                },
                loadAlias = { alias ->
                    credentials.takeIf { alias == "replacement" }
                },
            )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertTrue(selection.isCompleted)
        assertSame(credentials, selection.await()?.credentials)
        assertEquals(1, prompts)
        assertEquals("replacement", database.mutualTlsAliasDao().alias(rule.siteKey))
    }

    @Test
    fun cancelledOrDeniedPickerDoesNotSaveAnAlias() = runBlocking {
        for (denied in listOf(null, "", KeyChain.KEY_ALIAS_SELECTION_DENIED)) {
            val result =
                selectMutualTlsCredentials(
                    rule,
                    repository,
                    repository.revision,
                    { true },
                    { denied },
                    { error("Should not load denied selection") },
                )
            assertNull(result)
            assertNull(database.mutualTlsAliasDao().alias(rule.siteKey))
        }
    }

    @Test
    fun closedViewerOrClearedPreferencesInvalidateAnInFlightPicker() = runBlocking {
        var active = true
        val closed =
            selectMutualTlsCredentials(
                rule,
                repository,
                repository.revision,
                { active },
                {
                    active = false
                    "late"
                },
                { error("Should not load a cancelled request") },
            )
        assertNull(closed)
        assertNull(database.mutualTlsAliasDao().alias(rule.siteKey))
        val cleared =
            selectMutualTlsCredentials(
                rule,
                repository,
                repository.revision,
                { true },
                {
                    repository.clear().await()
                    "late"
                },
                { error("Should not load an invalidated selection") },
            )
        assertNull(cleared)
        assertNull(database.mutualTlsAliasDao().alias(rule.siteKey))
    }

    @Test
    fun selectedAliasMustBeCommittedBeforeCredentialsAreReturnedForPdfRetry() =
        runBlocking {
            val tasks = ArrayDeque<Runnable>()
            val queued =
                MutualTlsAliasRepository(
                    context,
                    { database },
                    { tasks.addLast(it) },
                ) {}
            val selection =
                async(start = CoroutineStart.UNDISPATCHED) {
                    selectMutualTlsCredentials(
                        rule,
                        queued,
                        queued.revision,
                        { true },
                        { "chosen" },
                        { credentials },
                    )
                }
            assertFalse(selection.isCompleted)
            tasks.removeFirst().run()
            yield()
            assertFalse(selection.isCompleted)
            assertNull(database.mutualTlsAliasDao().alias(rule.siteKey))
            tasks.removeFirst().run()
            assertSame(credentials, selection.await()?.credentials)
            assertEquals("chosen", database.mutualTlsAliasDao().alias(rule.siteKey))
        }

    @Test
    fun cancelledRequestDoesNotPersistItsPendingAliasWrite() = runBlocking {
        val tasks = ArrayDeque<Runnable>()
        val queued =
            MutualTlsAliasRepository(
                context,
                { database },
                { tasks.addLast(it) },
            ) {}
        val selection =
            async(start = CoroutineStart.UNDISPATCHED) {
                selectMutualTlsCredentials(
                    rule,
                    queued,
                    queued.revision,
                    { true },
                    { "chosen" },
                    { credentials },
                )
            }
        tasks.removeFirst().run()
        yield()
        assertEquals(1, tasks.size)

        selection.cancelAndJoin()
        tasks.removeFirst().run()

        assertNull(database.mutualTlsAliasDao().alias(rule.siteKey))
    }

    @Test
    fun aFreshPickerChoiceWorksWithoutStorageAndAllowsTheSamePdfToRetry() =
        runBlocking {
            rejectAliasWrites()
            val result =
                selectMutualTlsCredentials(
                    rule,
                    repository,
                    repository.revision,
                    { true },
                    { "chosen" },
                    { credentials },
                )
            assertSame(credentials, result?.credentials)
            assertEquals("chosen", result?.retryAlias)
            assertFalse(repository.isAvailable)
            assertNull(database.mutualTlsAliasDao().alias(rule.siteKey))
        }

    private fun rejectAliasWrites() {
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_remember BEFORE INSERT ON mutual_tls_aliases BEGIN SELECT RAISE(ABORT, 'test write failure'); END",
        )
    }
}
