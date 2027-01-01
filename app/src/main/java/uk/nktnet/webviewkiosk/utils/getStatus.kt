package uk.nktnet.webviewkiosk.utils

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.option.LockStateType
import uk.nktnet.webviewkiosk.states.UserInteractionStateSingleton

@Serializable
data class WebviewKioskStatus(
    val currentUrl: String,
    val isLocked: Boolean,
    val lockStateType: LockStateType,
    val lastInteractionTime: Long,
    val batteryPercentage: Int,
    val appBrightnessPercentage: Int,
    val systemBrightness: Int,
    val isDeviceInteractive: Boolean,
    val mediaVolumePercentage: Int,
)

suspend fun getStatus(context: Context): WebviewKioskStatus {
    val systemSettings = SystemSettings(context)
    systemSettings.history.awaitReady()
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    val bm =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            context.getSystemService(BatteryManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        }

    val activityManager =
        context.getSystemService(Application.ACTIVITY_SERVICE) as ActivityManager

    val systemBrightness =
        Settings.System.getInt(
            context.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS,
            255,
        )

    return WebviewKioskStatus(
        currentUrl = systemSettings.currentUrl,
        isLocked = getIsLocked(activityManager),
        lockStateType = LockStateType.fromActivityManager(activityManager),
        lastInteractionTime =
            UserInteractionStateSingleton.lastInteractionState.value,
        batteryPercentage =
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                .coerceIn(0, 100),
        appBrightnessPercentage =
            if (context is Activity) {
                withContext(Dispatchers.Main.immediate) {
                    getWindowBrightness(context)
                }
            } else {
                -1
            },
        systemBrightness = systemBrightness,
        isDeviceInteractive = pm.isInteractive,
        mediaVolumePercentage = getMediaVolumePercentage(context),
    )
}
