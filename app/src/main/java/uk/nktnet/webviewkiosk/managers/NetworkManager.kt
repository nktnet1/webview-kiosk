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
    val connected: Set<Network>,
    val internetValidated: Set<Network>,
) {
    fun recoveredSince(previous: NetworkAvailability?): Boolean =
        previous != null &&
            (connected.any { it !in previous.connected } ||
                internetValidated.any { it !in previous.internetValidated })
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
            // Seed the registration with existing usable networks, rather than
            // only the default network. Initial callbacks for an already-connected
            // secondary network must not be mistaken for a recovery.
            @Suppress("DEPRECATION")
            for (network in connectivityManager.allNetworks) {
                val capabilities =
                    connectivityManager.getNetworkCapabilities(network) ?: continue
                if (
                    capabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_TRUSTED,
                    ) &&
                        capabilities.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED,
                        )
                ) {
                    networks[network] = capabilities.hasValidatedInternet()
                }
            }

            fun sendAvailability() {
                trySend(
                    NetworkAvailability(
                        networks.keys.toSet(),
                        networks.filterValues { it }.keys.toSet(),
                    ),
                )
            }

            sendAvailability()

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
