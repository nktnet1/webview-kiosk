package uk.nktnet.webviewkiosk.utils.webview.handlers

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import android.webkit.GeolocationPermissions
import android.widget.CheckBox
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import uk.nktnet.webviewkiosk.R
import uk.nktnet.webviewkiosk.config.Constants
import uk.nktnet.webviewkiosk.config.SystemSettings
import uk.nktnet.webviewkiosk.config.UserSettings
import uk.nktnet.webviewkiosk.states.UserInteractionStateSingleton
import uk.nktnet.webviewkiosk.utils.handleKeyEvent
import uk.nktnet.webviewkiosk.utils.hasPermissionForResource
import uk.nktnet.webviewkiosk.utils.webview.WebViewDialogController

@SuppressLint("SetTextI18n")
fun handleGeolocationRequest(
    context: Context,
    origin: String,
    callback: GeolocationPermissions.Callback?,
    systemSettings: SystemSettings,
    userSettings: UserSettings,
    dialogs: WebViewDialogController,
) {
    fun isAllowed() =
        userSettings.allowLocation &&
            hasPermissionForResource(context, Constants.GEOLOCATION_RESOURCE)

    var resolved = false
    fun respond(allow: Boolean = false): Boolean {
        if (resolved) {
            return false
        }
        resolved = true
        val granted = allow && dialogs.isActive() && isAllowed()
        return try {
            callback?.invoke(origin, granted, false)
            granted
        } catch (e: Exception) {
            Log.w(
                Constants.APP_SCHEME,
                "Unable to complete WebView location request",
                e,
            )
            false
        }
    }
    if (!dialogs.isActive()) {
        respond()
        return
    }

    fun handleRemembered(remembered: Set<String>) {
        if (!isAllowed()) {
            val prompt =
                AlertDialog.Builder(context)
                    .setTitle(context.getString(R.string.ui_permission_blocked))
                    .setMessage(
                        context.getString(
                            R.string.ui_location_permission_not_available,
                            origin,
                            context.getString(R.string.app_name),
                        ),
                    )
                    .setPositiveButton(context.getString(R.string.ui_close)) { _, _
                        ->
                        respond()
                    }
                    .create()
            val dialog =
                dialogs.show(prompt, WebViewDialogController.GEOLOCATION_PROMPT) {
                    resolveRequest ->
                    if (resolveRequest) {
                        respond()
                    } else {
                        resolved = true
                    }
                    UserInteractionStateSingleton.onUserInteraction()
                } ?: return
            dialog.setOnKeyListener { _, _, event ->
                handleKeyEvent(context, event)
            }
            return
        }

        if (remembered.contains(Constants.GEOLOCATION_RESOURCE)) {
            respond(true)
            return
        }

        val checkBox =
            CheckBox(context).apply {
                text = context.getString(R.string.ui_remember_my_choice)
                isEnabled = systemSettings.sitePermissions.isAvailable
            }
        checkBox.setOnClickListener {
            UserInteractionStateSingleton.onUserInteraction()
        }

        val layout =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(80, 20, 40, 0)
                addView(checkBox)
            }

        val prompt =
            AlertDialog.Builder(context)
                .setTitle(context.getString(R.string.ui_permission_request))
                .setMessage(
                    context.getString(
                        R.string.ui_value_is_requesting_access_to_your_location,
                        origin,
                    ),
                )
                .setView(layout)
                .setPositiveButton(context.getString(R.string.ui_allow)) { _, _ ->
                    val granted = respond(true)
                    if (granted && checkBox.isChecked) {
                        systemSettings.sitePermissions.enqueueGrant(
                            origin,
                            setOf(Constants.GEOLOCATION_RESOURCE),
                        )
                    }
                }
                .setNegativeButton(context.getString(R.string.ui_deny)) { _, _ ->
                    respond()
                }
                .setOnCancelListener {
                    respond()
                }
                .create()

        val dialog =
            dialogs.show(prompt, WebViewDialogController.GEOLOCATION_PROMPT) {
                resolveRequest ->
                if (resolveRequest) {
                    respond()
                } else {
                    resolved = true
                }
                UserInteractionStateSingleton.onUserInteraction()
            } ?: return

        dialog.setOnKeyListener { _, _, event ->
            handleKeyEvent(context, event)
        }
    }
    dialogs.resolve(
        key = WebViewDialogController.GEOLOCATION_PROMPT,
        onDismiss = { resolveRequest ->
            if (resolveRequest) {
                respond()
            } else {
                resolved = true
            }
        },
        start = { complete ->
            systemSettings.sitePermissions.lookup(origin, complete)
        },
        onResult = ::handleRemembered,
    )
}
