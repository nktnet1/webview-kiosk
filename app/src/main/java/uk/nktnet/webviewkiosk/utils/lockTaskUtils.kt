package uk.nktnet.webviewkiosk.utils

import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.annotation.WorkerThread
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.Android6KioskActivity
import uk.nktnet.webviewkiosk.HomeActivity
import uk.nktnet.webviewkiosk.MainActivity
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.ManagedRestrictions
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.data.DeviceOwnerMode
import uk.nktnet.webviewkiosk.config.data.ManagementOwner
import uk.nktnet.webviewkiosk.config.option.UnlockAuthRequirementOption
import uk.nktnet.webviewkiosk.managers.AuthenticationManager
import uk.nktnet.webviewkiosk.managers.DeviceOwnerManager
import uk.nktnet.webviewkiosk.managers.ToastManager
import uk.nktnet.webviewkiosk.states.WaitingForUnlockStateSingleton

private fun tryLockAction(
    activity: Activity,
    lockAction: Activity.() -> Unit,
    onSuccess: () -> Unit = {},
    onFailed: (String) -> Unit,
): Boolean {
    return try {
        lockAction(activity)
        onSuccess()
        true
    } catch (e: SecurityException) {
        Log.e(Constants.APP_SCHEME, "Lock action error (security)", e)
        onFailed("[SecurityException] ${e.message}")
        false
    } catch (e: IllegalArgumentException) {
        Log.e(Constants.APP_SCHEME, "Lock action error (illegal argument)", e)
        onFailed("[IllegalArgumentException] ${e.message}")
        false
    } catch (e: Exception) {
        Log.e(Constants.APP_SCHEME, "Lock action error (unknown)", e)
        onFailed("[UnknownException] ${e.message}")
        false
    }
}

private fun canUseLockActivity(
    activity: Activity,
    canDispatch: () -> Boolean,
    canUseActivity: () -> Boolean,
): Boolean =
    !activity.isFinishing &&
        !activity.isDestroyed &&
        canDispatch() &&
        canUseActivity()

private suspend fun <T> prepareLockTaskPolicy(
    activity: Activity,
    @StringRes failureMessage: Int,
    request: DeviceOwnerManager.LockTaskRequest? = null,
    approved: () -> Boolean,
    action: (canDispatch: () -> Boolean) -> T,
): T? =
    try {
        suspend fun prepare(canDispatch: () -> Boolean): T? =
            if (request != null) {
                DeviceOwnerManager.withLockTaskOwner(activity, request) {
                    action(canDispatch)
                }
            } else {
                DeviceOwnerManager.withPolicy { action(canDispatch) }
            }

        // Explicit Android 6 kiosk redirects do not depend on managed features.
        if (request != null && Build.VERSION.SDK_INT == Build.VERSION_CODES.M) {
            prepare(approved)
        } else {
            ManagedRestrictions.get(activity).withPolicyApproval(approved, ::prepare)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(Constants.APP_SCHEME, "Unable to prepare lock task policy", e)
        ToastManager.show(activity, activity.getString(failureMessage, e.message))
        null
    }

@WorkerThread
fun applyLockTaskFeatures(context: Context) {
    applyLockTaskFeatures(context) { true }
}

// A refresh can interrupt the worker at any time. Report that separately
// so a saved edit can be retried without retrying rejected platform writes.
internal enum class FeatureUpdate {
    COMPLETE,
    REFRESH_PENDING,
    FAILED,
}

@WorkerThread
internal fun applyLockTaskFeatures(
    context: Context,
    canDispatch: () -> Boolean,
): FeatureUpdate {
    if (!canDispatch()) {
        return FeatureUpdate.FAILED
    }
    if (
        Build.VERSION.SDK_INT < Build.VERSION_CODES.P ||
            !DeviceOwnerManager.getCapabilities(context).lockTaskFeatures
    ) {
        return FeatureUpdate.COMPLETE
    }

    // Other callers, including the admin receiver, may also reach this
    // worker while Android is replacing the managed configuration.
    val restrictions = ManagedRestrictions.get(context)
    if (!restrictions.isReady) {
        return FeatureUpdate.REFRESH_PENDING
    }
    // Let the caller observe an interruption during capability discovery too.
    // Its original approval may need to retry outside the owner lock.
    if (!canDispatch()) {
        return FeatureUpdate.FAILED
    }
    val approved = restrictions.captureConfigurationApproval()
    val userSettings = UserSettings(context)
    var features = DevicePolicyManager.LOCK_TASK_FEATURE_NONE

    if (userSettings.lockTaskFeatureHome) {
        features = features or DevicePolicyManager.LOCK_TASK_FEATURE_HOME

        if (userSettings.lockTaskFeatureOverview) {
            features = features or DevicePolicyManager.LOCK_TASK_FEATURE_OVERVIEW
        }

        if (userSettings.lockTaskFeatureNotifications) {
            features =
                features or DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS
        }
    }

    if (userSettings.lockTaskFeatureGlobalActions) {
        features = features or DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS
    }

    if (userSettings.lockTaskFeatureSystemInfo) {
        features = features or DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO
    }
    if (userSettings.lockTaskFeatureKeyguard) {
        features = features or DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD
    }
    if (
        userSettings.lockTaskFeatureBlockActivityStartInTask &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    ) {
        features =
            features or
                DevicePolicyManager.LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK
    }

    if (!canDispatch()) {
        return FeatureUpdate.FAILED
    }
    if (!approved()) {
        return FeatureUpdate.REFRESH_PENDING
    }
    return try {
        DeviceOwnerManager.DPM.setLockTaskFeatures(DeviceOwnerManager.DAR, features)
        FeatureUpdate.COMPLETE
    } catch (e: Exception) {
        Log.e(Constants.APP_SCHEME, "Failed to set lock task features", e)
        FeatureUpdate.FAILED
    }
}

private enum class Android6LockTaskPreparation {
    CONTINUE,
    ALREADY_LOCKED,
    UNPIN_REQUIRED,
    FAILED,
}

@RequiresApi(Build.VERSION_CODES.M)
fun launchAndroid6KioskTask(
    activity: Activity,
    fromHome: Boolean = false,
    lockRequested: Boolean = false,
) {
    Log.d(
        Constants.APP_SCHEME,
        "Android 6 kiosk redirect: activity=${activity.javaClass.simpleName} " +
            "taskId=${activity.taskId} fromHome=$fromHome lockRequested=$lockRequested",
    )
    val launchIntent =
        Intent(activity, Android6KioskActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED,
            )
            putExtra(Constants.INTENT_HOME_LAUNCH, fromHome)
            putExtra(Constants.INTENT_ANDROID6_LOCK_TASK, lockRequested)
        }
    if (lockRequested && activity is MainActivity) {
        activity.startAndroid6LockTask(launchIntent)
    } else {
        activity.startActivity(launchIntent)
    }

    // Only the HOME routing task belongs outside Recents. After splitting HOME
    // from LAUNCHER, excluding MainActivity's task would make ordinary app
    // launches disappear from Recents again after an API 23 lock request.
    // The private kiosk task remains independently available after unlocking.
    if (activity is HomeActivity) {
        try {
            val activityManager =
                activity.getSystemService(Context.ACTIVITY_SERVICE)
                    as ActivityManager
            @Suppress(
                "DEPRECATION",
            ) // RecentTaskInfo.taskId is not available on API 23.
            val routingTask =
                activityManager.appTasks.firstOrNull {
                    it.taskInfo?.id == activity.taskId
                }
            routingTask?.setExcludeFromRecents(true)
        } catch (e: Exception) {
            Log.w(
                Constants.APP_SCHEME,
                "Failed to hide Android 6 routing task from Recents",
                e,
            )
        }
    }
}

private fun logAndroid6LockAction(activity: Activity, action: String) {
    if (Build.VERSION.SDK_INT != Build.VERSION_CODES.M) {
        return
    }
    val activityManager =
        activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    Log.d(
        Constants.APP_SCHEME,
        "Android 6 $action: activity=${activity.javaClass.simpleName} " +
            "taskId=${activity.taskId} state=${activityManager.lockTaskModeState}",
    )
}

@RequiresApi(Build.VERSION_CODES.M)
private suspend fun prepareAndroid6LockTask(
    activity: Activity,
    canDispatch: () -> Boolean,
    canUseActivity: () -> Boolean,
): Android6LockTaskPreparation {
    val lockTaskPermitted = DeviceOwnerManager.withPolicy {
        if (!canDispatch()) {
            return@withPolicy false
        }
        val isDeviceOwner =
            try {
                DeviceOwnerManager.DPM.isDeviceOwnerApp(activity.packageName)
            } catch (e: Exception) {
                Log.w(
                    Constants.APP_SCHEME,
                    "Failed to check Android 6 device owner state",
                    e,
                )
                false
            }

        if (!isDeviceOwner) {
            return@withPolicy null
        }
        try {
            if (!DeviceOwnerManager.DPM.isLockTaskPermitted(activity.packageName)) {
                if (!canDispatch()) {
                    return@withPolicy false
                }
                setupLockTaskPackage(activity, canDispatch)
            }
            DeviceOwnerManager.DPM.isLockTaskPermitted(activity.packageName)
        } catch (e: Exception) {
            Log.e(
                Constants.APP_SCHEME,
                "Failed to verify Android 6 lock task permission",
                e,
            )
            false
        }
    }

    if (!canUseLockActivity(activity, canDispatch, canUseActivity)) {
        return Android6LockTaskPreparation.FAILED
    }
    if (lockTaskPermitted == null) {
        return Android6LockTaskPreparation.CONTINUE
    }

    if (!lockTaskPermitted) {
        ToastManager.show(
            activity,
            activity.getString(
                R.string.ui_failed_to_lock_app_is_not_permitted_for_lock_task_mode,
            ),
        )
        return Android6LockTaskPreparation.FAILED
    }

    val activityManager =
        activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

    return when (activityManager.lockTaskModeState) {
        ActivityManager.LOCK_TASK_MODE_LOCKED ->
            Android6LockTaskPreparation.ALREADY_LOCKED
        ActivityManager.LOCK_TASK_MODE_PINNED ->
            Android6LockTaskPreparation.UNPIN_REQUIRED
        else -> Android6LockTaskPreparation.CONTINUE
    }
}

// A toolbar tap belongs to the current resumed session. A stopped activity
// can still own process-wide events, including remote lock commands.
internal fun CoroutineScope.requestManualLock(
    activity: Activity?,
    canUseActivity: () -> Boolean,
): Job {
    val approval = (activity as? MainActivity)?.captureResumedSessionApproval()
    return launch {
        tryLockTask(
            activity,
            canDispatch = { approval?.invoke() != false },
            canUseActivity = canUseActivity,
        )
    }
}

// canDispatch may run on the policy worker. canUseActivity is evaluated on the UI.
internal suspend fun tryLockTask(
    activity: Activity?,
    canDispatch: () -> Boolean = { true },
    canUseActivity: () -> Boolean = { true },
    request: DeviceOwnerManager.LockTaskRequest =
        DeviceOwnerManager.LockTaskRequest(),
): Boolean {
    if (activity == null) {
        return false
    }
    // Wait outside the policy worker. Skipping the write and locking with
    // the previous Home flags would defeat an edit made before this tap.
    val restrictions = ManagedRestrictions.get(activity)
    val featureApproval =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            if (!restrictions.awaitCurrentForPolicy()) {
                return false
            }
            restrictions.captureConfigurationApproval()
        } else {
            null
        }
    val caller = currentCoroutineContext()
    val canProceed = {
        caller.isActive &&
            canDispatch() &&
            featureApproval?.invoke() != false &&
            (activity as? MainActivity)?.isPolicyEventHost() != false
    }
    suspend fun canContinue(): Boolean {
        val usable = { canUseLockActivity(activity, canProceed, canUseActivity) }
        return if (featureApproval == null) {
            usable()
        } else {
            restrictions.awaitApproval(usable)
        }
    }
    if (!canContinue()) {
        return false
    }

    // External DPC allowlisting works without shared owner permission. If this
    // app manages the policy, do not silently pin after an allowlisting failure.
    val permitted =
        prepareLockTaskPolicy(
            activity,
            R.string.ui_failed_to_lock_value,
            request = request,
            approved = canProceed,
        ) { permittedNow ->
            if (!permittedNow()) {
                return@prepareLockTaskPolicy false
            }
            val capabilities = DeviceOwnerManager.getCapabilities(activity)
            val platformDpm =
                activity.getSystemService(Context.DEVICE_POLICY_SERVICE)
                    as DevicePolicyManager
            val status = DeviceOwnerManager.status.value
            when {
                !permittedNow() -> false
                capabilities.lockTaskPackages ->
                    platformDpm.isLockTaskPermitted(activity.packageName) ||
                        (permittedNow() &&
                            setupLockTaskPackage(activity, permittedNow))
                status.mode == DeviceOwnerMode.DeviceOwner ||
                    status.owner == ManagementOwner.DeviceOwner ->
                    // A native or shared device owner with an unreadable policy
                    // must not fall back to ordinary screen pinning.
                    platformDpm.isLockTaskPermitted(activity.packageName)
                // Dhizuku can disappear between launch retries or during the
                // capability check. An existing platform allowlist still works.
                status.mode == DeviceOwnerMode.None &&
                    request.sawDhizuku &&
                    !platformDpm.isLockTaskPermitted(activity.packageName) -> null
                else -> true
            }
        } ?: return false
    if (!canContinue()) {
        return false
    }
    if (!permitted) {
        ToastManager.show(
            activity,
            activity.getString(
                R.string.ui_failed_to_lock_app_is_not_permitted_for_lock_task_mode,
            ),
        )
        return false
    }
    var unpinFirst = false
    if (Build.VERSION.SDK_INT == Build.VERSION_CODES.M) {
        if (
            activity.javaClass == MainActivity::class.java ||
                activity.javaClass == HomeActivity::class.java
        ) {
            // The HOME and normal launcher routing tasks must never be locked
            // directly on API 23. Redirect both to the private kiosk task.
            return tryLockAction(
                activity,
                lockAction = { launchAndroid6KioskTask(this, lockRequested = true) },
                onFailed = {
                    ToastManager.show(
                        activity,
                        activity.getString(R.string.ui_failed_to_lock_value, it),
                    )
                },
            )
        }

        when (prepareAndroid6LockTask(activity, canProceed, canUseActivity)) {
            Android6LockTaskPreparation.ALREADY_LOCKED -> {
                AuthenticationManager.resetAuthentication()
                return true
            }
            Android6LockTaskPreparation.UNPIN_REQUIRED -> unpinFirst = true
            Android6LockTaskPreparation.FAILED -> return false
            Android6LockTaskPreparation.CONTINUE -> Unit
        }
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val prepared =
            prepareLockTaskPolicy(
                activity,
                R.string.ui_failed_to_lock_value,
                approved = canProceed,
            ) { permittedNow ->
                applyLockTaskFeatures(activity, permittedNow)
            }
        if (prepared != FeatureUpdate.COMPLETE) {
            return false
        }
    }
    if (!canContinue()) {
        return false
    }
    logAndroid6LockAction(activity, "startLockTask")
    // Once the API 23 transition starts, unpin and relock in the same main
    // turn. No policy-worker wait may leave the kiosk temporarily unlocked.
    if (
        unpinFirst &&
            !tryLockAction(
                activity,
                lockAction = Activity::stopLockTask,
                onFailed = {
                    ToastManager.show(
                        activity,
                        activity.getString(
                            R.string.ui_failed_to_leave_screen_pinning_value,
                            it,
                        ),
                    )
                },
            )
    ) {
        return false
    }
    return tryLockAction(
        activity,
        lockAction = Activity::startLockTask,
        onSuccess = {
            AuthenticationManager.resetAuthentication()
            // Handled MQTT publish in LockStateSingleton
        },
        onFailed = {
            ToastManager.show(
                activity,
                activity.getString(R.string.ui_failed_to_lock_value, it),
            )
        },
    )
}

// canPrepare additionally rechecks policy-dependent unauthenticated unlocks on IO.
suspend fun tryUnlockTask(
    activity: Activity?,
    canDispatch: () -> Boolean = { true },
    canUseActivity: () -> Boolean = { true },
    canPrepare: () -> Boolean = { true },
): Boolean {
    val caller = currentCoroutineContext()
    if (activity == null || activity.isFinishing || activity.isDestroyed) {
        return false
    }
    val restrictions = ManagedRestrictions.get(activity)
    if (!restrictions.isReady && !restrictions.awaitCurrentForPolicy()) {
        return false
    }
    val configurationApproval = restrictions.captureConfigurationApproval()
    val canProceed = {
        caller.isActive &&
            configurationApproval() &&
            canDispatch() &&
            (activity as? MainActivity)?.isPolicyEventHost() != false
    }
    val usable = { canUseLockActivity(activity, canProceed, canUseActivity) }
    if (!restrictions.awaitApproval(usable)) {
        return false
    }
    logAndroid6LockAction(activity, "stopLockTask")
    val prepared =
        prepareLockTaskPolicy(
            activity,
            R.string.ui_failed_to_unlock_value,
            approved = canProceed,
        ) { permittedNow ->
            if (!permittedNow()) {
                return@prepareLockTaskPolicy false
            }
            DeviceOwnerManager.initBlocking(activity.applicationContext)
            val capabilities = DeviceOwnerManager.getCapabilities(activity)
            if (!canPrepare() || !permittedNow()) {
                return@prepareLockTaskPolicy false
            }
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    capabilities.lockTaskPackages
            ) {
                fun reportPolicyFailure(e: Exception) {
                    Log.w(
                        Constants.APP_SCHEME,
                        "Lock task packages or features operation failed",
                        e,
                    )
                    ToastManager.show(
                        activity,
                        activity.getString(
                            R.string.ui_dpm_value_error_value,
                            DeviceOwnerManager.status.value.mode,
                            e.message,
                        ),
                    )
                }
                val savedPolicy =
                    try {
                        val savedPackages =
                            DeviceOwnerManager.DPM.getLockTaskPackages(
                                DeviceOwnerManager.DAR,
                            )
                        val savedFeatures =
                            if (
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                                    capabilities.lockTaskFeatures
                            ) {
                                DeviceOwnerManager.DPM.getLockTaskFeatures(
                                    DeviceOwnerManager.DAR,
                                )
                            } else {
                                null
                            }
                        savedPackages to savedFeatures
                    } catch (e: Exception) {
                        reportPolicyFailure(e)
                        null
                    }
                if (!canPrepare() || !permittedNow()) {
                    return@prepareLockTaskPolicy false
                }
                if (savedPolicy != null) {
                    val [savedPackages, savedFeatures] = savedPolicy
                    try {
                        try {
                            DeviceOwnerManager.DPM.setLockTaskPackages(
                                DeviceOwnerManager.DAR,
                                arrayOf(activity.packageName),
                            )
                        } finally {
                            DeviceOwnerManager.DPM.setLockTaskPackages(
                                DeviceOwnerManager.DAR,
                                savedPackages,
                            )
                            if (
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                                    savedFeatures != null
                            ) {
                                DeviceOwnerManager.DPM.setLockTaskFeatures(
                                    DeviceOwnerManager.DAR,
                                    savedFeatures,
                                )
                            }
                        }
                    } catch (e: Exception) {
                        reportPolicyFailure(e)
                    }
                }
            }
            true
        } ?: return false
    return prepared &&
        restrictions.awaitApproval(usable) &&
        tryLockAction(
            activity,
            lockAction = {
                activity.stopLockTask()
            },
            onSuccess = {
                // Handled MQTT publish in LockStateSingleton
            },
            onFailed = {
                ToastManager.show(
                    activity,
                    activity.getString(R.string.ui_failed_to_unlock_value, it),
                )
            },
        )
}

@WorkerThread
fun setupLockTaskPackage(context: Context): Boolean =
    setupLockTaskPackage(context) { true }

@WorkerThread
internal fun setupLockTaskPackage(
    context: Context,
    canDispatch: () -> Boolean,
): Boolean {
    try {
        if (!canDispatch()) {
            return false
        }
        val dpm =
            context.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as DevicePolicyManager
        if (
            !dpm.isLockTaskPermitted(context.packageName) &&
                !DeviceOwnerManager.editLockTaskPackage(
                    context,
                    context.packageName,
                    true,
                    canDispatch,
                )
        ) {
            return false
        }
        applyLockTaskFeatures(context, canDispatch)
        return canDispatch() && dpm.isLockTaskPermitted(context.packageName)
    } catch (e: Exception) {
        Log.e(Constants.APP_SCHEME, "Failed to setup lock task packages", e)
        return false
    }
}

fun getIsLocked(activityManager: ActivityManager): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        return activityManager.lockTaskModeState !=
            ActivityManager.LOCK_TASK_MODE_NONE
    } else {
        @Suppress("DEPRECATION")
        return activityManager.isInLockTaskMode
    }
}

fun requireAuthForUnlock(context: Context, userSettings: UserSettings): Boolean =
    requireAuthForUnlock(context, userSettings.unlockAuthRequirement)

private fun requireAuthForUnlock(
    context: Context,
    requirement: UnlockAuthRequirementOption,
): Boolean {
    if (requirement == UnlockAuthRequirementOption.OFF) {
        return false
    }
    if (requirement == UnlockAuthRequirementOption.REQUIRE) {
        return true
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        val activityManager =
            context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        when (activityManager.lockTaskModeState) {
            ActivityManager.LOCK_TASK_MODE_LOCKED -> return true
            ActivityManager.LOCK_TASK_MODE_PINNED -> return false
        }
    }
    val dpm =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE)
            as DevicePolicyManager
    return dpm.isLockTaskPermitted(context.packageName)
}

fun unlockWithAuthIfRequired(activity: Activity) {
    val scope =
        (activity as? LifecycleOwner)?.lifecycleScope
            ?: CoroutineScope(Dispatchers.Main)
    scope.launch { unlockWithAuthIfRequiredAsync(activity) }
}

internal suspend fun unlockWithAuthIfRequiredAsync(activity: Activity) {
    val session = (activity as? MainActivity)?.captureResumedSessionApproval()
    val restrictions = ManagedRestrictions.get(activity)
    if (!restrictions.awaitCurrentForPolicy()) {
        return
    }
    val configurationApproval = restrictions.captureConfigurationApproval()
    val userSettings = UserSettings(activity)
    val lifecycleState = (activity as? LifecycleOwner)?.lifecycle?.currentStateFlow
    val isResumed = {
        lifecycleState?.value?.isAtLeast(Lifecycle.State.RESUMED) != false
    }
    val canUseActivity = {
        (activity as? MainActivity)?.isApplicationEventHost() != false && isResumed()
    }

    val [requirement, needsAuth] =
        prepareLockTaskPolicy(
            activity,
            R.string.ui_failed_to_unlock_value,
            approved = configurationApproval,
        ) {
            val requirement = userSettings.unlockAuthRequirement
            requirement to requireAuthForUnlock(activity, requirement)
        } ?: return
    val canDispatch = {
        isResumed() &&
            session?.invoke() != false &&
            configurationApproval() &&
            userSettings.unlockAuthRequirement == requirement
    }
    if (
        !restrictions.awaitApproval {
            canUseLockActivity(activity, canDispatch, canUseActivity)
        }
    ) {
        return
    }
    if (needsAuth) {
        AuthenticationManager.showUnlockAuthenticationPrompt(
            title = activity.getString(R.string.ui_authentication_required),
            description =
                activity.getString(
                    R.string.ui_unlock_authenticate,
                    activity.getString(R.string.app_name),
                ),
        )
    } else if (
        tryUnlockTask(
            activity,
            canDispatch = canDispatch,
            canUseActivity = canUseActivity,
            canPrepare = { !requireAuthForUnlock(activity, requirement) },
        )
    ) {
        // A rejected stopLockTask must not dismiss the controls as if the kiosk
        // unlocked.
        WaitingForUnlockStateSingleton.emitUnlockSuccess()
    }
}
