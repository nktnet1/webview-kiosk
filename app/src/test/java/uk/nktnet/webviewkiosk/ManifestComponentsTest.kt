package uk.nktnet.webviewkiosk

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
class ManifestComponentsTest {
    @Test
    @Config(sdk = [Build.VERSION_CODES.P, Build.VERSION_CODES.S])
    fun applicationOptsOutOfAndroidBackup() {
        val flags = RuntimeEnvironment.getApplication().applicationInfo.flags
        assertEquals(0, flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun deviceTransferExcludesAllAppDataDomains() {
        val resources = RuntimeEnvironment.getApplication().resources
        val excludedDomains = buildSet {
            resources.getXml(R.xml.data_extraction_rules).use { xml ->
                var inDeviceTransfer = false
                while (xml.next() != XmlPullParser.END_DOCUMENT) {
                    if (xml.eventType != XmlPullParser.START_TAG) {
                        continue
                    }
                    if (xml.depth == 2) {
                        inDeviceTransfer = xml.name == "device-transfer"
                    }
                    if (inDeviceTransfer && xml.depth == 3) {
                        assertEquals("exclude", xml.name)
                        assertEquals(".", xml.getAttributeValue(null, "path"))
                        add(xml.getAttributeValue(null, "domain"))
                    }
                }
            }
        }
        assertEquals(
            setOf(
                "root",
                "file",
                "database",
                "sharedpref",
                "external",
                "device_root",
                "device_file",
                "device_database",
                "device_sharedpref",
            ),
            excludedDomains,
        )
    }

    @Test
    fun registeredKioskActivitiesArePublicConcreteActivityClasses() {
        val context = RuntimeEnvironment.getApplication()
        listOf(
                MainActivity::class.java,
                HomeActivity::class.java,
                Android6KioskActivity::class.java,
            )
            .forEach { type ->
                val info =
                    context.packageManager.getActivityInfo(
                        ComponentName(context, type),
                        0,
                    )
                val registered = Class.forName(info.name)
                assertEquals(type, registered)
                assertTrue(Activity::class.java.isAssignableFrom(registered))
                assertTrue(Modifier.isPublic(registered.modifiers))
                assertFalse(Modifier.isAbstract(registered.modifiers))
                assertTrue(Modifier.isPublic(registered.getConstructor().modifiers))
            }
    }

    @Test
    fun homeAndLauncherUseSeparateTasksAndIntentEntryPoints() {
        val context = RuntimeEnvironment.getApplication()
        val packageManager = context.packageManager
        val main =
            packageManager.getActivityInfo(
                ComponentName(context, MainActivity::class.java),
                0,
            )
        val home =
            packageManager.getActivityInfo(
                ComponentName(context, HomeActivity::class.java),
                0,
            )
        assertEquals("${context.packageName}.BROWSER", main.taskAffinity)
        assertEquals("${context.packageName}.HOME", home.taskAffinity)
        assertFalse(main.taskAffinity == home.taskAffinity)
        assertFalse(main.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)

        fun targets(category: String): Set<String> =
            packageManager
                .queryIntentActivities(
                    Intent(Intent.ACTION_MAIN)
                        .addCategory(category)
                        .setPackage(context.packageName),
                    0,
                )
                .map { it.activityInfo.name }
                .toSet()

        assertEquals(
            setOf(MainActivity::class.java.name),
            targets(Intent.CATEGORY_LAUNCHER),
        )
        assertEquals(
            setOf(HomeActivity::class.java.name),
            targets(Intent.CATEGORY_HOME),
        )
    }

    @Test
    fun appFileProviderKeepsTheExistingAuthorityAndSharingPaths() {
        val context = RuntimeEnvironment.getApplication()
        val authority = "${context.packageName}.provider"
        val info =
            context.packageManager.getProviderInfo(
                ComponentName(context, WebviewKioskFileProvider::class.java),
                PackageManager.GET_META_DATA,
            )
        assertEquals(authority, info.authority)
        assertFalse(info.exported)
        assertTrue(info.grantUriPermissions)
        val file =
            File(context.cacheDir, "capture/shared.txt").apply {
                parentFile!!.mkdirs()
                writeText("Shared contents")
            }
        val uri = FileProvider.getUriForFile(context, authority, file)
        assertEquals("content", uri.scheme)
        assertEquals(authority, uri.authority)
        assertEquals("/captures/shared.txt", uri.path)
        assertEquals(
            "Shared contents",
            context.contentResolver.openInputStream(uri)!!.bufferedReader().use {
                it.readText()
            },
        )
    }
}
