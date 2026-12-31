package uk.nktnet.webviewkiosk.utils

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import uk.nktnet.webviewkiosk.MainActivity
import uk.nktnet.webviewkiosk.config.awaitMainThreadResult

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P])
class IntentUtilsTest {
    @Test
    @Config(
        sdk =
            [
                Build.VERSION_CODES.LOLLIPOP,
                Build.VERSION_CODES.LOLLIPOP_MR1,
                Build.VERSION_CODES.M,
                Build.VERSION_CODES.P,
            ],
    )
    fun unlockedPackageLaunchWorksAcrossSupportedAndroidVersions() {
        val app = RuntimeEnvironment.getApplication()
        val manager =
            app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(manager).setLockTaskModeState(ActivityManager.LOCK_TASK_MODE_NONE)
        awaitMainThreadResult {
            openPackageAsync(
                app,
                app.packageName,
                intent = Intent(app, MainActivity::class.java),
            )
        }
        val launched = shadowOf(app).nextStartedActivity
        assertNotNull(launched)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, requireNotNull(launched).flags)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    @Config(
        sdk =
            [
                Build.VERSION_CODES.LOLLIPOP,
                Build.VERSION_CODES.LOLLIPOP_MR1,
                Build.VERSION_CODES.M,
                Build.VERSION_CODES.O_MR1,
            ],
    )
    fun lockedPackageLaunchStillRequiresAndroid9() {
        val app = RuntimeEnvironment.getApplication()
        val manager =
            app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(manager).setLockTaskModeState(ActivityManager.LOCK_TASK_MODE_LOCKED)
        awaitMainThreadResult {
            openPackageAsync(
                app,
                app.packageName,
                intent = Intent(app, MainActivity::class.java),
            )
        }
        assertNull(shadowOf(app).nextStartedActivity)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun viewAcceptsOnlyTheRegisteredBrowserAndAttachmentSchemes() {
        val webUrl = "https://example.com/path?q=1"
        assertEquals(
            IntentResult(url = webUrl),
            handleMainIntent(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl))),
        )
        assertEquals(
            IntentResult(url = "http://localhost:8080/"),
            handleMainIntent(
                Intent(Intent.ACTION_VIEW, Uri.parse("http://localhost:8080/")),
            ),
        )
        val attachment = Uri.parse("content://other.app/documents/42")
        assertEquals(
            IntentResult(uploadUri = attachment),
            handleMainIntent(Intent(Intent.ACTION_VIEW, attachment)),
        )
    }

    @Test
    fun explicitViewIntentsCannotPassActiveOrUnsupportedSchemesToWebview() {
        for (url in
            listOf(
                "javascript:alert(document.domain)",
                "data:text/html,<script>alert(1)</script>",
                "intent://scan/#Intent;scheme=zxing;end",
                "file:///sdcard/private.html",
                "http:///no-host",
                "https:///no-host",
            )) {
            assertEquals(
                url,
                IntentResult(),
                handleMainIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url))),
            )
        }
    }

    @Test
    fun sharedTextIsValidatedAndTrimmedAndFilesRequireLocalUriScheme() {
        assertEquals(
            IntentResult(url = "https://example.com/"),
            handleMainIntent(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, " https://example.com/ ")
                },
            ),
        )
        val attachment = Uri.parse("content://other.app/image/2")
        assertEquals(
            IntentResult(uploadUri = attachment),
            handleMainIntent(
                Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, attachment)
                },
            ),
        )
        assertEquals(
            IntentResult(),
            handleMainIntent(
                Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    data = Uri.parse("https://example.com/not-an-attachment")
                },
            ),
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.TIRAMISU])
    fun emptySharedTextDoesNotHideAnAttachedDocument() {
        val uri = Uri.parse("content://other.app/docs/notes.txt")
        val share =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "")
                putExtra(Intent.EXTRA_STREAM, uri)
            }

        assertEquals(IntentResult(uploadUri = uri), handleMainIntent(share))
    }

    @Test
    fun sharedPlainTextFileFallsBackToItsContentStream() {
        val attachment = Uri.parse("content://other.app/docs/notes.txt")
        assertEquals(
            IntentResult(uploadUri = attachment),
            handleMainIntent(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, attachment)
                },
            ),
        )
        assertEquals(
            IntentResult(uploadUri = attachment),
            handleMainIntent(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, "not a URL")
                    putExtra(Intent.EXTRA_STREAM, attachment)
                },
            ),
        )
    }

    @Test
    fun malformedExtrasFailClosedInsteadOfCrashingOnTypeMismatch() {
        val badText =
            object : Intent(ACTION_SEND) {
                    override fun getStringExtra(name: String): String? {
                        throw ClassCastException("EXTRA_TEXT is not a string")
                    }
                }
                .apply { type = "text/plain" }
        assertEquals(IntentResult(), handleMainIntent(badText))

        val badBoolean =
            object : Intent() {
                override fun getBooleanExtra(
                    name: String,
                    defaultValue: Boolean,
                ): Boolean {
                    throw ClassCastException("flag is not a boolean")
                }
            }
        assertFalse(badBoolean.getBooleanExtraSafely("flag", false))
        assertTrue(badBoolean.getBooleanExtraSafely("flag", true))

        assertEquals(
            IntentResult(),
            handleMainIntent(
                Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, 25)
                },
            ),
        )
    }
}
