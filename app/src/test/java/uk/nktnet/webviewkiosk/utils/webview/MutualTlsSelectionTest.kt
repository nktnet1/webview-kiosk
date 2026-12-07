package uk.nktnet.webviewkiosk.utils.webview

import android.content.Context
import android.os.Build
import android.security.KeyChain
import androidx.room.Room
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.Executor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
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
        repository =
            MutualTlsAliasRepository(context, { database }, Executor { it.run() }) {}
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
                    Executor { it.run() },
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
            assertSame(credentials, valid)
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
        assertSame(credentials, result)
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
        assertSame(credentials, result)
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
                    Executor { tasks.addLast(it) },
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
            assertSame(credentials, selection.await())
            assertEquals("chosen", database.mutualTlsAliasDao().alias(rule.siteKey))
        }

    @Test
    fun unsuccessfulPersistenceCannotTriggerPdfRetry() = runBlocking {
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_remember BEFORE INSERT ON mutual_tls_aliases BEGIN SELECT RAISE(ABORT, 'test write failure'); END"
        )
        val result =
            selectMutualTlsCredentials(
                rule,
                repository,
                repository.revision,
                { true },
                { "chosen" },
                { credentials },
            )
        assertNull(result)
        assertFalse(repository.isAvailable)
        assertNull(database.mutualTlsAliasDao().alias(rule.siteKey))
    }
}
