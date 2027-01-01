package uk.nktnet.webviewkiosk.states

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import uk.nktnet.webviewkiosk.config.data.DeviceOwnerMode
import uk.nktnet.webviewkiosk.config.data.ManagementOwner
import uk.nktnet.webviewkiosk.config.option.LockStateType
import uk.nktnet.webviewkiosk.managers.DeviceOwnerManager
import uk.nktnet.webviewkiosk.managers.MqttManager
import uk.nktnet.webviewkiosk.utils.getIsLocked

object LockStateSingleton {
    private val _isLocked = mutableStateOf(false)
    val isLocked: State<Boolean> = _isLocked

    private var monitoringJob: Job? = null
    private var isStarted = false
    private var callbackGeneration = 0L

    /** Called by the native DPC receiver or Dhizuku's forwarded DPC callback. */
    @Synchronized
    fun onLockTaskModeChanged(entering: Boolean) {
        callbackGeneration++
        setLockState(
            entering,
            if (entering) {
                LockStateType.LOCK_TASK
            } else {
                LockStateType.NONE
            },
        )
    }

    @Synchronized
    private fun setLockState(locked: Boolean, type: LockStateType) {
        if (_isLocked.value == locked) {
            return
        }
        _isLocked.value = locked
        if (MqttManager.isConnected()) {
            if (locked) {
                MqttManager.publishLockEvent(type)
            } else {
                MqttManager.publishUnlockEvent()
            }
        }
    }

    internal fun refreshFromActivityManager(manager: ActivityManager) {
        val generation = synchronized(this) { callbackGeneration }
        val type = LockStateType.fromActivityManager(manager)
        val locked =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                type != LockStateType.NONE
            } else {
                getIsLocked(manager)
            }
        synchronized(this) {
            // A Binder query can return a snapshot taken before a newer callback.
            // Discard it without holding the state lock during the system call.
            if (callbackGeneration == generation) {
                setLockState(locked, type)
            }
        }
    }

    fun startMonitoring(application: Application) {
        if (isStarted) {
            return
        }
        isStarted = true
        val activityManager =
            application.getSystemService(Application.ACTIVITY_SERVICE)
                as ActivityManager

        val scope = CoroutineScope(Dispatchers.Default)
        monitoringJob = scope.coroutineContext.job
        scope.launch {
            // Keep this independent of Dhizuku registration and callbacks.
            while (isActive) {
                refreshFromActivityManager(activityManager)
                delay(1000.milliseconds)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            scope.launch(Dispatchers.IO) {
                val monitor =
                    DhizukuLockTaskModeMonitor(onChanged = ::onLockTaskModeChanged)
                try {
                    while (isActive) {
                        val status = DeviceOwnerManager.status.value
                        monitor.refresh(
                            status.mode == DeviceOwnerMode.Dhizuku &&
                                (status.owner == ManagementOwner.DeviceOwner ||
                                    status.owner == ManagementOwner.ProfileOwner),
                        )
                        delay(1000.milliseconds)
                    }
                } finally {
                    monitor.refresh(allowed = false)
                }
            }
        }
    }

    // Robolectric replaces the application while keeping this process singleton.
    // Stop both workers before clearing state, without publishing an unlock event.
    @VisibleForTesting(otherwise = VisibleForTesting.NONE)
    internal suspend fun stopMonitoringForTest() {
        monitoringJob?.cancelAndJoin()
        monitoringJob = null
        isStarted = false
        _isLocked.value = false
    }
}
