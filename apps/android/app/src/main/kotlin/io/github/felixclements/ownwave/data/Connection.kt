package io.github.felixclements.ownwave.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The network that the app uses, by its handle, or null while there is none or Android keeps the app off
 * it. It is another one after a change of Wi-Fi or VPN. That a server can be reached there is not said.
 */
fun Context.currentNetwork(): StateFlow<Long?> {
    val manager = getSystemService(ConnectivityManager::class.java)
    // The callback comes a moment later. Until then the app would seem to be offline.
    val current = MutableStateFlow(manager.activeNetwork?.networkHandle)
    manager.registerDefaultNetworkCallback(
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                current.value = network.networkHandle
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                current.value = network.networkHandle.takeUnless { blocked }
            }

            override fun onLost(network: Network) {
                current.value = null
            }
        },
    )
    return current
}

/** What a network costs. */
data class Net(val id: Long, val metered: Boolean, val roaming: Boolean)

/** As [currentNetwork], with what downloads have to know about it. It changes when the network is set to metered. */
fun Context.currentNet(): StateFlow<Net?> {
    val current = MutableStateFlow<Net?>(null)
    getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
        object : ConnectivityManager.NetworkCallback() {
            private var last: Net? = null
            private var isBlocked = false

            override fun onAvailable(network: Network) {
                // What it costs comes right after this.
                current.value = null
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                last = Net(
                    network.networkHandle,
                    metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                    roaming = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING),
                )
                current.value = last.takeUnless { isBlocked }
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                isBlocked = blocked
                current.value = last?.takeIf { !blocked && it.id == network.networkHandle }
            }

            override fun onLost(network: Network) {
                current.value = null
            }
        },
    )
    return current
}
