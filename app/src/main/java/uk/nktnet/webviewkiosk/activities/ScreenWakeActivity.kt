package uk.nktnet.webviewkiosk.activities

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/**
 * Wakes the display from a temporary activity while preserving the browser task and
 * keyguard.
 */
class ScreenWakeActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val finishAfterWake = Runnable { finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            finish()
            return
        }
        // Android can wake for a resumed activity that can be shown above keyguard.
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        handler.postDelayed(finishAfterWake, 2_000L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (
            hasFocus &&
                (getSystemService(POWER_SERVICE) as PowerManager).isInteractive
        ) {
            finish()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(finishAfterWake)
        super.onDestroy()
    }
}
