package uk.nktnet.webviewkiosk.utils

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.Looper
import android.os.TransactionTooLargeException
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.toClipEntry
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import uk.nktnet.webviewkiosk.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class SystemSafeClipboardTest {
    private class FakeClipboard : Clipboard {
        var entry: ClipEntry? = null
        var writeFailure: Throwable? = null
        var readFailure: RuntimeException? = null
        var writeAttempts = 0

        override val nativeClipboard: ClipboardManager
            get() = error("Not used by these tests")

        override suspend fun getClipEntry(): ClipEntry? {
            readFailure?.let { throw it }
            return entry
        }

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            writeAttempts++
            writeFailure?.let { throw it }
            entry = clipEntry
        }
    }

    private val delegate = FakeClipboard()
    private val writeFailures = mutableListOf<RuntimeException>()
    private val restarts = mutableListOf<RuntimeException>()
    private val clipboard =
        SystemSafeClipboard(
            delegate = delegate,
            onSystemRestart = { restarts.add(it) },
            onWriteFailure = { writeFailures.add(it) },
            isSystemRestart = { it.message == "restart" },
        )

    @Test
    fun successfulWritesPreserveTheEntireClipAndAllowClearing() = runBlocking {
        val text = "data:image/png;base64," + "A".repeat(100_000)
        val entry = ClipData.newPlainText("image URL", text).toClipEntry()
        assertTrue(clipboard.trySetClipEntry(entry))
        assertSame(entry, delegate.entry)
        assertEquals(text, clipboard.getClipEntry()?.clipData?.getItemAt(0)?.text)
        clipboard.setClipEntry(null)
        assertNull(delegate.entry)
        assertEquals(2, delegate.writeAttempts)
        assertTrue(writeFailures.isEmpty())
    }

    @Test
    fun runtimeWriteFailuresAreReportedWithoutRetryingOrClearingTheClip() =
        runBlocking {
            val existing = ClipData.newPlainText("old", "old value").toClipEntry()
            val replacement = ClipData.newPlainText("new", "new value").toClipEntry()
            delegate.entry = existing
            val failures =
                listOf(
                    RuntimeException(),
                    RuntimeException(TransactionTooLargeException()),
                    SecurityException("denied"),
                    RuntimeException("restart"),
                )
            for (failure in failures) {
                delegate.writeFailure = failure
                assertFalse(clipboard.trySetClipEntry(replacement))
                assertSame(existing, delegate.entry)
                assertSame(failure, writeFailures.last())
            }
            // The Compose Clipboard interface also uses the guarded write path.
            clipboard.setClipEntry(replacement)
            assertEquals(failures + failures.last(), writeFailures)
            assertEquals(failures.size + 1, delegate.writeAttempts)
            assertSame(existing, delegate.entry)
            assertTrue(restarts.isEmpty())
        }

    @Test
    fun explicitCopyUsesTheExistingGuardWithoutDoubleReporting() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val failure = RuntimeException()
        delegate.writeFailure = failure
        val entry = ClipData.newPlainText("label", "value").toClipEntry()
        assertFalse(clipboard.trySetClipEntry(context, entry))
        assertEquals(listOf(failure), writeFailures)
        assertEquals(1, delegate.writeAttempts)
    }

    @Test
    fun explicitCopyWithoutAProvidedGuardReportsFailureAndCanSucceedLater() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val entry = ClipData.newPlainText("label", "value").toClipEntry()
            delegate.writeFailure = RuntimeException()
            assertFalse(delegate.trySetClipEntry(context, entry))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(
                ShadowToast.showedToast(
                    context.getString(R.string.ui_clipboard_update_failed),
                ),
            )
            delegate.writeFailure = null
            assertTrue(delegate.trySetClipEntry(context, entry))
            assertSame(entry, delegate.entry)
            assertEquals(2, delegate.writeAttempts)
        }

    @Test
    fun cancellationAndErrorsAreNotSwallowed() {
        for (failure in
            listOf(CancellationException("cancelled"), AssertionError())) {
            delegate.writeFailure = failure
            val thrown =
                assertThrows(failure.javaClass) {
                    runBlocking { clipboard.setClipEntry(null) }
                }
            assertSame(failure, thrown)
        }
        assertTrue(writeFailures.isEmpty())
    }

    @Test
    fun readFailurePolicyIsUnchanged() {
        val restart = RuntimeException("restart")
        delegate.readFailure = restart
        assertNull(runBlocking { clipboard.getClipEntry() })
        assertEquals(listOf(restart), restarts)
        val other = RuntimeException("other")
        delegate.readFailure = other
        assertSame(
            other,
            assertThrows(RuntimeException::class.java) {
                runBlocking { clipboard.getClipEntry() }
            },
        )
        assertTrue(writeFailures.isEmpty())
    }
}
