package uk.nktnet.webviewkiosk

import android.app.Application
import uk.nktnet.webviewkiosk.config.ManagedRestrictions

class WebviewKioskApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ManagedRestrictions.get(this)
    }
}
