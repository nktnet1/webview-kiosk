package uk.nktnet.webviewkiosk.managers

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.config.data.DeviceOwnerMode

/**
 * Recovers an unattended device from a lost network (setting:
 * [uk.nktnet.webviewkiosk.config.UserSettingsKeys.Device.Owner.NETWORK_WATCHDOG]).
 *
 * Android can leave a device offline until someone touches it: a transient
 * authentication failure while an access point restarts may be recorded as
 * "incorrect password", which permanently disables the saved network. Neither
 * turning Wi-Fi off and on nor restarting the device clears that.
 *
 * While the device has no validated internet connection, the watchdog takes one
 * action at a time, at least [STEP_MS] apart:
 * 1. rejoin: turn Wi-Fi on if it is off, re-enable every saved network, reconnect;
 * 2. restart Wi-Fi (off, on, then rejoin);
 * 3. rejoin;
 * 4. restart the device, only after those three attempts, never within
 *    [MIN_UPTIME_BEFORE_REBOOT_MS] of boot, at most [MAX_REBOOTS_PER_DAY] times in
 *    24 hours, and only when this app is the home app (so the kiosk comes back by
 *    itself); otherwise it keeps alternating rejoin and Wi-Fi restart.
 *
 * Wi-Fi changes and restarts need this app to be the native Device Owner. The work
 * runs on its own thread so a slow Wi-Fi service can't stall the kiosk.
 */
object NetworkWatchdog {
    private const val TAG = "NetworkWatchdog"
    private const val TICK_MS = 30_000L
    private const val STEP_MS = 5 * 60_000L
    private const val WIFI_OFF_HOLD_MS = 5_000L
    private const val WIFI_ON_WAIT_MS = 15_000L
    private const val MIN_UPTIME_BEFORE_REBOOT_MS = 20 * 60_000L
    private const val ATTEMPTS_BEFORE_REBOOT = 3
    private const val MAX_REBOOTS_PER_DAY = 2
    private const val DAY_MS = 24 * 60 * 60_000L

    // Saved-network ids to try when Android won't list them (listing needs
    // location access). Ids are allocated upwards from 0; enabling an id that
    // doesn't exist does nothing.
    private const val FALLBACK_NETWORK_ID_COUNT = 256
    private const val PREFS = "network_watchdog"
    private const val PREF_REBOOTS = "reboot_times_wall_ms"

    private lateinit var appContext: Context
    private lateinit var worker: Handler
    private var started = false

    // Touched only on the worker thread.
    private var unhealthySinceMs: Long? = null
    private var lastActionAtMs = 0L
    private var attempts = 0
    private var rejoins = 0
    private var wifiRestarts = 0

    private val tick =
        object : Runnable {
            override fun run() {
                try {
                    check()
                } catch (e: Exception) {
                    Log.w(TAG, "Check failed", e)
                }
                worker.postDelayed(this, TICK_MS)
            }
        }

    @Synchronized
    fun start(context: Context) {
        // ConnectivityManager.getActiveNetwork needs API 23.
        if (started || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return
        }
        started = true
        appContext = context.applicationContext
        worker = Handler(HandlerThread(TAG).apply { start() }.looper)
        worker.postDelayed(tick, TICK_MS)
    }

    private fun check() {
        if (!UserSettings(appContext).networkWatchdog || !isNativeDeviceOwner()) {
            reset()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (hasValidatedInternet()) {
            unhealthySinceMs?.let { since ->
                Log.i(
                    TAG,
                    "Back online after ${(now - since) / 1000} s; " +
                        "rejoins: $rejoins, Wi-Fi restarts: $wifiRestarts",
                )
            }
            reset()
            return
        }
        val since =
            unhealthySinceMs
                ?: now.also {
                    unhealthySinceMs = it
                    lastActionAtMs = it
                    Log.i(TAG, "No validated internet; watching")
                }
        if (now - lastActionAtMs < STEP_MS) {
            return
        }
        lastActionAtMs = now
        attempts += 1
        when {
            attempts > ATTEMPTS_BEFORE_REBOOT && rebootAllowed() -> rebootDevice()
            attempts % 2 == 0 -> restartWifi()
            else -> rejoin()
        }
        Log.i(TAG, "Offline ${(now - since) / 1000} s")
    }

    private fun reset() {
        unhealthySinceMs = null
        attempts = 0
        rejoins = 0
        wifiRestarts = 0
    }

    private fun isNativeDeviceOwner(): Boolean =
        DeviceOwnerManager.status.value.mode == DeviceOwnerMode.DeviceOwner &&
            DeviceOwnerManager.hasOwnerPermission(appContext)

    private fun hasValidatedInternet(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true
        }
        val cm =
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun wifiManager(): WifiManager =
        appContext.applicationContext.getSystemService(Context.WIFI_SERVICE)
            as WifiManager

    @Suppress("DEPRECATION")
    private fun rejoin() {
        val wm = wifiManager()
        if (!wm.isWifiEnabled) {
            val on = wm.setWifiEnabled(true)
            Log.i(
                TAG,
                "Wi-Fi was off; turning it on: $on, on now: ${awaitWifiOn(wm)}",
            )
        }
        val enabled = enableSavedNetworks(wm)
        val reconnect = wm.reconnect()
        Log.i(
            TAG,
            "Rejoin: re-enabled $enabled saved network(s); reconnect: $reconnect",
        )
        rejoins += 1
    }

    @Suppress("DEPRECATION")
    private fun restartWifi() {
        val wm = wifiManager()
        val off = wm.setWifiEnabled(false)
        Log.i(TAG, "Restarting Wi-Fi: off: $off")
        wifiRestarts += 1
        // This runs on the watchdog's own thread, so holding it here is safe.
        Thread.sleep(WIFI_OFF_HOLD_MS)
        val on = wm.setWifiEnabled(true)
        Log.i(TAG, "Restarting Wi-Fi: on: $on, on now: ${awaitWifiOn(wm)}")
        val enabled = enableSavedNetworks(wm)
        Log.i(
            TAG,
            "Re-enabled $enabled saved network(s); reconnect: ${wm.reconnect()}",
        )
    }

    private fun awaitWifiOn(wm: WifiManager): Boolean {
        val deadline = SystemClock.elapsedRealtime() + WIFI_ON_WAIT_MS
        while (wm.wifiState != WifiManager.WIFI_STATE_ENABLED) {
            if (SystemClock.elapsedRealtime() > deadline) {
                return false
            }
            Thread.sleep(250)
        }
        return true
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun enableSavedNetworks(wm: WifiManager): Int {
        val listed =
            try {
                wm.configuredNetworks?.map { it.networkId }.orEmpty()
            } catch (_: SecurityException) {
                emptyList()
            }
        val ids = listed.ifEmpty { (0 until FALLBACK_NETWORK_ID_COUNT).toList() }
        return ids.count { id ->
            runCatching { wm.enableNetwork(id, false) }.getOrDefault(false)
        }
    }

    private fun prefs() =
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun recordedReboots(): List<Long> =
        prefs().getString(PREF_REBOOTS, "").orEmpty().split(',').mapNotNull {
            it.toLongOrNull()
        }

    // A restart counts while it is less than a day old by the current clock. One
    // dated in the future (the clock moved backwards) keeps counting, so a clock
    // correction can't hand out extra restarts.
    private fun recentReboots(nowWall: Long): List<Long> =
        recordedReboots().filter { it > nowWall - DAY_MS }

    private fun isHomeApp(): Boolean {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved =
            appContext.packageManager.resolveActivity(
                home,
                PackageManager.MATCH_DEFAULT_ONLY,
            )
        return resolved?.activityInfo?.packageName == appContext.packageName
    }

    private fun rebootAllowed(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            SystemClock.elapsedRealtime() >= MIN_UPTIME_BEFORE_REBOOT_MS &&
            isHomeApp() &&
            recentReboots(System.currentTimeMillis()).size < MAX_REBOOTS_PER_DAY

    private fun saveReboots(times: List<Long>): Boolean =
        prefs().edit().putString(PREF_REBOOTS, times.joinToString(",")).commit()

    private fun rebootDevice() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            restartWifi()
            return
        }
        val nowWall = System.currentTimeMillis()
        val before = recentReboots(nowWall)
        val times = before + nowWall
        // Restart only once the restart is on record, so the daily cap holds.
        if (!saveReboots(times)) {
            Log.w(TAG, "Could not record the restart; restarting Wi-Fi instead")
            restartWifi()
            return
        }
        Log.i(
            TAG,
            "Restarting the device (restart ${times.size} of $MAX_REBOOTS_PER_DAY in " +
                "24 h) after $rejoins rejoin(s) and $wifiRestarts Wi-Fi restart(s)",
        )
        try {
            DeviceOwnerManager.DPM.reboot(DeviceOwnerManager.DAR)
        } catch (e: IllegalStateException) {
            // Refused (for example during a call): give the slot back.
            saveReboots(before)
            Log.w(TAG, "Device restart refused; restarting Wi-Fi instead", e)
            restartWifi()
        } catch (e: SecurityException) {
            saveReboots(before)
            Log.w(TAG, "Device restart not permitted; restarting Wi-Fi instead", e)
            restartWifi()
        }
    }
}
