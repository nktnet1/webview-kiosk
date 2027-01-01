package uk.nktnet.webviewkiosk.managers

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import com.rosan.dhizuku.aidl.IDhizukuClient
import com.rosan.dhizuku.aidl.IDhizukuLockTaskModeListener
import com.rosan.dhizuku.aidl.IDhizukuRequestPermissionListener
import com.rosan.dhizuku.shared.DhizukuVariables
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowDevicePolicyManager

/** Exercise the packaged clients against a local stand-in for the Dhizuku server. */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk =
        [
            Build.VERSION_CODES.LOLLIPOP,
            Build.VERSION_CODES.LOLLIPOP_MR1,
            Build.VERSION_CODES.M,
            Build.VERSION_CODES.N,
        ],
    shadows = [DhizukuResolver::class],
)
class DhizukuBridgeTest {
    private val app = RuntimeEnvironment.getApplication()
    private val owner =
        ComponentName(
            "com.rosan.dhizuku",
            "com.rosan.dhizuku.server.DhizukuDAReceiver",
        )
    private val resolver = Shadow.extract<DhizukuResolver>(app.contentResolver)
    private val bridge = DhizukuBridge.current

    @After
    fun disconnect() {
        resolver.disconnect()
    }

    @Test
    fun mergedManifestRequestsOnlyTheGeneralDhizukuPermission() {
        val info =
            app.packageManager.getPackageInfo(
                app.packageName,
                PackageManager.GET_PERMISSIONS,
            )
        assertEquals(
            listOf("com.rosan.dhizuku.permission.API"),
            info.requestedPermissions.orEmpty().filter {
                it.startsWith("com.rosan.dhizuku.permission.")
            },
        )
    }

    @Test
    fun rediscoverOwnerWhileServerStaysAlive() {
        val dpm =
            app.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        shadowOf(dpm).setDeviceOwner(owner)
        assertTrue(bridge.init(app))

        // Remove the owner role without killing the Dhizuku process.
        ShadowDevicePolicyManager.reset()
        assertFalse(bridge.init(app))
        shadowOf(dpm).setDeviceOwner(owner)
        assertTrue(bridge.init(app))
        assertEquals(owner, bridge.ownerComponent())
        checkPermissionRequest()
    }

    @Test
    fun selectedClientUsesTheServerProtocolForPermissionsAndPolicyCalls() {
        val dpm =
            app.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        shadowOf(dpm).setDeviceOwner(owner)
        assertTrue(bridge.init(app))
        assertEquals(owner, bridge.ownerComponent())
        val version =
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.N ->
                    DhizukuVariables.CLIENT_VERSION_CODE
                Build.VERSION.SDK_INT == Build.VERSION_CODES.M -> 15 // 2.8.0
                else -> 1 // 2.5.3 predates per-release client codes
            }
        // Read through the original AIDL interface just as the server does.
        assertEquals(
            version,
            IDhizukuClient.Stub.asInterface(resolver.client).versionCode,
        )
        checkPermissionRequest()
        checkBinderForwarding()
        checkLockTaskCallbacks()
    }

    private fun checkPermissionRequest() {
        assertFalse(bridge.permissionGranted())
        var result: Int? = null
        bridge.requestPermission { result = it }
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(owner.packageName, intent.`package`)
        assertEquals("com.rosan.dhizuku.action.request.permission", intent.action)
        val callback = intent.extras!!.getBinder("request_permission_binder")
        resolver.granted = true
        IDhizukuRequestPermissionListener.Stub.asInterface(callback)
            .onRequestPermission(PackageManager.PERMISSION_GRANTED)
        assertEquals(PackageManager.PERMISSION_GRANTED, result)
        assertTrue(bridge.permissionGranted())
    }

    private fun checkBinderForwarding() {
        val target = Binder()
        val wrapper = bridge.wrapBinder(target)
        assertSame(wrapper, bridge.wrapBinder(wrapper))
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            assertTrue(wrapper.transact(42, data, reply, 0))
            assertSame(target, resolver.forwarded)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun checkLockTaskCallbacks() {
        var locked = false
        val listener = bridge.lockTaskListener { locked = it }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            assertNull(listener)
        } else {
            checkNotNull(listener).register()
            IDhizukuLockTaskModeListener.Stub.asInterface(resolver.lockTask)
                .onLockTaskModeChanged(true, app.packageName)
            assertTrue(locked)
            listener.unregister()
            assertNull(resolver.lockTask)
        }
    }
}

@Implements(ContentResolver::class)
class DhizukuResolver : ShadowContentResolver() {
    lateinit var client: IBinder
    @Volatile var granted = false
    var forwarded: IBinder? = null
    var lockTask: IBinder? = null
    @Volatile private var connected = true

    // The client caches a live Binder across tests using the same SDK sandbox.
    fun disconnect() {
        connected = false
    }

    @Implementation
    override fun call(
        uri: Uri,
        method: String,
        arg: String?,
        extras: Bundle?,
    ): Bundle? {
        if (uri.authority != "com.rosan.dhizuku.server.provider") {
            return super.call(uri, method, arg, extras)
        }
        assertEquals("client", method)
        client = checkNotNull(extras?.getBinder("client"))
        return Bundle().apply { putBinder("dhizuku_binder", server) }
    }

    // Accept only the public Binder transactions used by the kiosk.
    private val server =
        object : Binder() {
            init {
                // Force a proxy even though the server is in the test process.
                attachInterface(null, "com.rosan.dhizuku.aidl.IDhizuku")
            }

            override fun pingBinder() = connected

            override fun isBinderAlive() = connected

            override fun onTransact(
                code: Int,
                data: Parcel,
                reply: Parcel?,
                flags: Int,
            ): Boolean {
                if (code == FIRST_CALL_TRANSACTION + 10) {
                    data.enforceInterface("com.rosan.dhizuku.server")
                    forwarded = data.readStrongBinder()
                    assertEquals(42, data.readInt())
                    return true
                }
                data.enforceInterface("com.rosan.dhizuku.aidl.IDhizuku")
                checkNotNull(reply).writeNoException()
                when (code - FIRST_CALL_TRANSACTION) {
                    0 -> reply.writeInt(8) // First server with Lock Task callbacks
                    2 ->
                        reply.writeInt(
                            if (granted) {
                                1
                            } else {
                                0
                            },
                        )
                    17 -> lockTask = data.readStrongBinder()
                    18 -> {
                        assertSame(lockTask, data.readStrongBinder())
                        lockTask = null
                    }
                    else -> error("Unexpected transaction $code")
                }
                return true
            }
        }
}
