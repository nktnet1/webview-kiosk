package uk.nktnet.webviewkiosk.managers

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

internal data class NetworkAvailability(
    val connected: Boolean,
    val internetValidated: Boolean,
) {
    fun recoveredSince(previous: NetworkAvailability?): Boolean =
        previous != null &&
            ((connected && !previous.connected) ||
                (internetValidated && !previous.internetValidated))
}

object NetworkManager {
    internal fun availability(context: Context): Flow<NetworkAvailability> =
        callbackFlow {
            val connectivityManager =
                context.applicationContext.getSystemService(
                    Context.CONNECTIVITY_SERVICE,
                ) as ConnectivityManager

            // ConnectivityManager delivers this registration's callbacks serially.
            val networks = mutableMapOf<Network, Boolean>()
            val initial =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    connectivityManager.activeNetwork?.let { active ->
                        networks[active] =
                            connectivityManager
                                .getNetworkCapabilities(active)
                                .hasValidatedInternet()
                    }
                    NetworkAvailability(
                        networks.isNotEmpty(),
                        networks.containsValue(true),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    NetworkAvailability(
                        connectivityManager.activeNetworkInfo?.isConnected == true,
                        internetValidated = false,
                    )
                }
            trySend(initial)

            fun sendAvailability() {
                trySend(
                    NetworkAvailability(
                        networks.isNotEmpty(),
                        networks.containsValue(true),
                    ),
                )
            }

            val callback =
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        // On Oreo and newer the initial capabilities follow
                        // onAvailable.
                        if (
                            Build.VERSION.SDK_INT < Build.VERSION_CODES.O &&
                                network !in networks
                        ) {
                            networks[network] = false
                            sendAvailability()
                        }
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities,
                    ) {
                        networks[network] =
                            networkCapabilities.hasValidatedInternet()
                        sendAvailability()
                    }

                    override fun onLost(network: Network) {
                        networks.remove(network)
                        sendAvailability()
                    }
                }

            // A LAN can reach the kiosk's page without being configured for Internet
            // access.
            val request =
                NetworkRequest.Builder()
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()

            connectivityManager.registerNetworkCallback(
                request,
                callback,
            )

            awaitClose {
                connectivityManager.unregisterNetworkCallback(callback)
            }
        }
        .distinctUntilChanged()

    private fun NetworkCapabilities?.hasValidatedInternet(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            this != null &&
            hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}
