package uk.nktnet.webviewkiosk.utils

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.Looper
import android.os.TransactionTooLargeException
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
            // Compose must not continue as if the write succeeded.
            val failedWrite = launch {
                clipboard.setClipEntry(replacement)
                error("Failed clipboard write returned normally")
            }
            failedWrite.join()
            assertTrue(failedWrite.isCancelled)
            assertTrue(isActive)
            assertEquals(failures + failures.last(), writeFailures)
            assertEquals(failures.size + 1, delegate.writeAttempts)
            assertSame(existing, delegate.entry)
            assertTrue(restarts.isEmpty())
        }

    @Test
    fun composeCutPreservesTextAndSelectionOnFailureAndAllowsRetry() = runBlocking {
        val original = TextFieldValue("before selected after", TextRange(7, 15))
        var value = original
        val existing = ClipData.newPlainText("old", "old value").toClipEntry()
        delegate.entry = existing
        // Exercise Compose Foundation's actual value-based text field Cut logic.
        // It is internal to Compose, so use reflection only in this regression test.
        val type =
            Class.forName(
                "androidx.compose.foundation.text.selection.TextFieldSelectionManager",
            )
        val manager = type.getDeclaredConstructor().newInstance()
        val setValue =
            type.getMethod(
                $$"setValue$foundation_release",
                TextFieldValue::class.java,
            )
        setValue.invoke(manager, original)
        val onValueChange: (TextFieldValue) -> Unit = {
            value = it
            setValue.invoke(manager, it)
        }
        type
            .getMethod(
                $$"setOnValueChange$foundation_release",
                Function1::class.java,
            )
            .invoke(manager, onValueChange)
        type
            .getMethod($$"setClipboard$foundation_release", Clipboard::class.java)
            .invoke(manager, clipboard)
        type
            .getMethod(
                $$"setCoroutineScope$foundation_release",
                CoroutineScope::class.java,
            )
            .invoke(manager, this)
        val cut = type.getMethod($$"cut$foundation_release")

        val failure = RuntimeException(TransactionTooLargeException())
        delegate.writeFailure = failure
        val failedCut = cut.invoke(manager) as Job
        failedCut.join()
        assertTrue(failedCut.isCancelled)
        assertTrue(isActive)
        assertEquals(original, value)
        assertSame(existing, delegate.entry)
        assertEquals(listOf(failure), writeFailures)
        assertEquals(1, delegate.writeAttempts)

        delegate.writeFailure = null
        val successfulCut = cut.invoke(manager) as Job
        successfulCut.join()
        assertFalse(successfulCut.isCancelled)
        assertEquals("before  after", value.text)
        assertEquals(TextRange(7), value.selection)
        assertEquals("selected", delegate.entry?.clipData?.getItemAt(0)?.text)
        assertEquals(listOf(failure), writeFailures)
        assertEquals(2, delegate.writeAttempts)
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
            assertSame(
                failure,
                assertThrows(failure.javaClass) {
                    runBlocking { clipboard.trySetClipEntry(null) }
                },
            )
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
