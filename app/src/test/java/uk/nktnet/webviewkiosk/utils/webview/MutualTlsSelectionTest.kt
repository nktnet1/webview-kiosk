package uk.nktnet.webviewkiosk.utils.webview

import android.content.Context
import android.os.Build
import android.security.KeyChain
import androidx.room.Room
import java.security.PrivateKey
import java.security.cert.X509Certificate
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import uk.nktnet.webviewkiosk.data.WebviewKioskDatabase
import uk.nktnet.webviewkiosk.data.mutualtls.MutualTlsAliasRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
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
            val rejected =
                selectMutualTlsCredentials(
                    configured,
                    unusedStorage,
                    unusedStorage.revision,
                    { true },
                    { preselected ->
                        assertEquals("configured", preselected)
                        "different"
                    },
                    { null },
                )
            assertNull(rejected)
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

    @Test
    fun inaccessibleRememberedAliasIsRemovedAndPickerCanReplaceIt() = runBlocking {
        repository.remember(rule.siteKey, "expired", repository.revision).await()
        val result =
            selectMutualTlsCredentials(
                rule,
                repository,
                repository.revision,
                { true },
                { preselected ->
                    assertEquals("expired", preselected)
                    assertNull(database.mutualTlsAliasDao().alias(rule.siteKey))
                    "replacement"
                },
                { alias -> credentials.takeIf { alias == "replacement" } },
            )
        assertSame(credentials, result?.credentials)
        assertEquals("replacement", database.mutualTlsAliasDao().alias(rule.siteKey))
    }

    @Test
    fun logsRememberedAliasFallbackWithoutRevealingAliasOrSite() = runBlocking {
        ShadowLog.clear()
        val saved = "sensitive-alias"
        repository.remember(rule.siteKey, saved, repository.revision).await()
        var lookups = 0
        val result =
            selectMutualTlsCredentials(
                rule,
                repository,
                repository.revision,
                { true },
                { saved },
                {
                    lookups++
                    credentials.takeIf { lookups == 2 }
                },
            )
        assertSame(credentials, result?.credentials)
        val logs = ShadowLog.getLogsForTag("MutualTls").map { it.msg }
        assertTrue(logs.any { it.contains("aliasSource=remembered") })
        assertTrue(
            logs.any { it.contains("forget remembered alias completed=true") },
        )
        assertTrue(logs.any { it.contains("picker requested preselected=true") })
        assertTrue(logs.any { it.contains("picker result=same-alias") })
        assertTrue(logs.any { it.contains("aliasSource=picker") })
        assertTrue(logs.any { it.contains("aliasSaved=true") })
        assertTrue(logs.all { !it.contains(saved) && !it.contains(rule.host) })
        assertEquals(1, logs.map { it.substringBefore(' ') }.distinct().size)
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
