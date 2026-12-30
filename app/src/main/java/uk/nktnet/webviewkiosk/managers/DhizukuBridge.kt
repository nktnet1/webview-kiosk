package uk.nktnet.webviewkiosk.managers

import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.app.admin.IDevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.IBinder
import com.rosan.dhizuku.api.Dhizuku
import com.rosan.dhizuku.api.DhizukuBinderWrapper
import com.rosan.dhizuku.api.DhizukuLockTaskModeListener
import com.rosan.dhizuku.api.DhizukuRequestPermissionListener
import com.rosan.dhizuku.lollipop.api.Dhizuku as LollipopApi
import com.rosan.dhizuku.lollipop.api.DhizukuBinderWrapper as LollipopBinder
import com.rosan.dhizuku.lollipop.api.DhizukuRequestPermissionListener as LollipopPermissionListener
import com.rosan.dhizuku.marshmallow.api.Dhizuku as MarshmallowApi
import com.rosan.dhizuku.marshmallow.api.DhizukuBinderWrapper as MarshmallowBinder
import com.rosan.dhizuku.marshmallow.api.DhizukuLockTaskModeListener as MarshmallowLockTaskListener
import com.rosan.dhizuku.marshmallow.api.DhizukuRequestPermissionListener as MarshmallowPermissionListener
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Each client owns its own server connection, permission callbacks and Binder
 * wrappers.
 */
internal sealed class DhizukuBridge : DeviceOwnerManager.SharedOwnerBridge {
    companion object {
        val current: DhizukuBridge =
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.N -> NougatAndLater
                Build.VERSION.SDK_INT == Build.VERSION_CODES.M -> Marshmallow
                else -> Lollipop
            }
    }

    interface LockTaskListener {
        fun register()

        fun unregister()
    }

    // The Lollipop client predates Lock Task callbacks. Polling remains active.
    open fun lockTaskListener(onChanged: (Boolean) -> Unit): LockTaskListener? = null

    abstract fun wrapBinder(binder: IBinder): IBinder

    @SuppressLint("PrivateApi")
    final override fun policyManager(context: Context): DevicePolicyManager {
        val ownerContext =
            context.createPackageContext(
                ownerComponent().packageName,
                Context.CONTEXT_IGNORE_SECURITY,
            )
        val manager =
            ownerContext.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        val field = manager.javaClass.getDeclaredField("mService")
        field.isAccessible = true
        val binder = (field[manager] as IDevicePolicyManager).asBinder()
        val wrapped = wrapBinder(binder)
        if (wrapped !== binder) {
            field[manager] = IDevicePolicyManager.Stub.asInterface(wrapped)
        }
        return manager
    }

    private object Lollipop : DhizukuBridge() {
        // 2.5.3 clears its cached owner if discovery fails but keeps the live
        // Binder. Its next init then dereferences the missing owner.
        override fun init(context: Context): Boolean =
            LollipopApi.getOwnerComponent(context) != null &&
                LollipopApi.init(context)

        override fun ownerComponent(): ComponentName =
            LollipopApi.getOwnerComponent()

        override fun permissionGranted() = LollipopApi.isPermissionGranted()

        override fun requestPermission(listener: (Int) -> Unit) =
            LollipopApi.requestPermission(
                object : LollipopPermissionListener() {
                    override fun onRequestPermission(grantResult: Int) =
                        listener(grantResult)
                },
            )

        override fun wrapBinder(binder: IBinder): IBinder =
            binder as? LollipopBinder ?: LollipopApi.binderWrapper(binder)
    }

    private object Marshmallow : DhizukuBridge() {
        override fun init(context: Context) = MarshmallowApi.init(context)

        override fun ownerComponent(): ComponentName =
            MarshmallowApi.getOwnerComponent()

        override fun permissionGranted() = MarshmallowApi.isPermissionGranted()

        override fun requestPermission(listener: (Int) -> Unit) =
            MarshmallowApi.requestPermission(
                object : MarshmallowPermissionListener() {
                    override fun onRequestPermission(grantResult: Int) =
                        listener(grantResult)
                },
            )

        override fun wrapBinder(binder: IBinder): IBinder =
            binder as? MarshmallowBinder ?: MarshmallowApi.binderWrapper(binder)

        override fun lockTaskListener(
            onChanged: (Boolean) -> Unit,
        ): LockTaskListener =
            object : MarshmallowLockTaskListener(), LockTaskListener {
                override fun onLockTaskModeChanged(entering: Boolean, pkg: String?) =
                    onChanged(entering)

                override fun register() =
                    MarshmallowApi.addLockTaskModeListener(this)

                override fun unregister() =
                    MarshmallowApi.removeLockTaskModeListener(this)
            }
    }

    private object NougatAndLater : DhizukuBridge() {
        override fun init(context: Context): Boolean {
            // Non-SDK restrictions only apply from Android 9.
            val hiddenApisAvailable =
                Build.VERSION.SDK_INT < Build.VERSION_CODES.P ||
                    HiddenApiBypass.setHiddenApiExemptions("")
            return hiddenApisAvailable && Dhizuku.init(context)
        }

        override fun ownerComponent(): ComponentName = Dhizuku.getOwnerComponent()

        override fun permissionGranted() = Dhizuku.isPermissionGranted()

        override fun requestPermission(listener: (Int) -> Unit) =
            Dhizuku.requestPermission(
                object : DhizukuRequestPermissionListener() {
                    override fun onRequestPermission(grantResult: Int) =
                        listener(grantResult)
                },
            )

        override fun wrapBinder(binder: IBinder): IBinder =
            binder as? DhizukuBinderWrapper ?: Dhizuku.binderWrapper(binder)

        override fun lockTaskListener(
            onChanged: (Boolean) -> Unit,
        ): LockTaskListener =
            object : DhizukuLockTaskModeListener(), LockTaskListener {
                override fun onLockTaskModeChanged(entering: Boolean, pkg: String?) =
                    onChanged(entering)

                override fun register() = Dhizuku.addLockTaskModeListener(this)

                override fun unregister() = Dhizuku.removeLockTaskModeListener(this)
            }
    }
}
