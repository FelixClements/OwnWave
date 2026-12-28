package io.github.felixclements.ownwave.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The network that the app uses, by its handle, or null while there is none or Android keeps the app off
 * it. It is another one after a change of Wi-Fi or VPN. That a server can be reached there is not said.
 */
fun Context.currentNetwork(): StateFlow<Long?> {
    val current = MutableStateFlow<Long?>(null)
    getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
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
