package io.github.felixclements.ownwave.reach

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress

/** The addresses that begin with the same [bits] as [address]. */
class Range(address: InetAddress, private val bits: Int) : Comparable<Range> {
    private val start = address.address

    operator fun contains(address: InetAddress): Boolean {
        val other = address.address
        return other.size == start.size && (0 until bits).all { bit ->
            val mask = 0x80 shr (bit % 8)
            (start[bit / 8].toInt() and mask) == (other[bit / 8].toInt() and mask)
        }
    }

    /** The smaller one is more exact, and counts. */
    override fun compareTo(other: Range) = bits.compareTo(other.bits)
}

/** What a VPN takes, or leaves to the network below it. */
class VpnRoute(val range: Range, val isExcluded: Boolean = false)

/** The network that the app uses, as far as it says what is in the home network. */
class Links(
    /** Wi-Fi or a cable, also below a VPN. Over mobile data nothing is in the home network. */
    val isLan: Boolean,
    /** The IPv6 addresses that need no router: public ones too. */
    private val near: List<Range> = emptyList(),
    private val vpn: List<VpnRoute> = emptyList(),
) {
    /** As Android defines it (developer.android.com, "Local network definition"). */
    fun isLocal(address: InetAddress): Boolean {
        if (!isLan) return false
        val route = vpn.filter { address in it.range }.maxByOrNull { it.range }
        if (route != null && !route.isExcluded) return false
        return LOCAL.any { address in it } || near.any { address in it }
    }

    private companion object {
        val LOCAL = listOf(
            range(8, 10), range(12, 172, 16), range(16, 192, 168), range(16, 169, 254), range(10, 100, 64),
            // Link-local, and those that are for private networks only.
            range6(10, 0xfe, 0x80), range6(7, 0xfc),
        )

        private fun range(bits: Int, vararg start: Int) = Range(InetAddress.getByAddress(bytes(4, start)), bits)
        private fun range6(bits: Int, vararg start: Int) = Range(InetAddress.getByAddress(bytes(16, start)), bits)
        private fun bytes(size: Int, start: IntArray) = ByteArray(size) { start.getOrElse(it) { 0 }.toByte() }
    }
}

/**
 * Whether a missing permission keeps the app from its server. Since Android 17 an app needs one for the
 * addresses of the home network (ACCESS_LOCAL_NETWORK). Without it a connection there gets no answer, as
 * if the server were away, and nothing says why. So this is only asked after no answer came.
 */
class LocalNetwork(
    private val scope: CoroutineScope,
    private val isMissing: () -> Boolean,
    private val links: () -> Links,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** The addresses of a name. It is an address of the home network in one place, and one on the internet in another. */
    private val lookUp: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).asList() },
) {
    suspend fun keepsFrom(server: HttpUrl): Boolean {
        if (!isMissing()) return false
        val links = links()
        if (!links.isLan) return false
        // In the scope of the app: a lookup cannot be cut off, and without an answer nobody waits for it.
        val lookup = scope.async(io) {
            try {
                lookUp(server.host)
            } catch (_: IOException) {
                null
            }
        }
        val addresses = withTimeoutOrNull(LOOKUP_MS) { lookup.await() }
        // Names of the home network are asked for there, which needs the permission too.
        return addresses?.any(links::isLocal) ?: server.host.removeSuffix(".").endsWith(".local")
    }

    companion object {
        /** The permission, and null where Android has none for this. */
        @SuppressLint("InlinedApi")
        val PERMISSION: String? = Manifest.permission.ACCESS_LOCAL_NETWORK.takeIf { Build.VERSION.SDK_INT >= 37 }

        private const val LOOKUP_MS = 1_000L

        fun of(context: Context, scope: CoroutineScope): LocalNetwork {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            return LocalNetwork(
                scope,
                isMissing = { PERMISSION != null && ContextCompat.checkSelfPermission(context, PERMISSION) != PackageManager.PERMISSION_GRANTED },
                links = { manager.links() },
            )
        }

        private fun ConnectivityManager.links(): Links {
            val network = activeNetwork
            val capabilities = getNetworkCapabilities(network) ?: return Links(isLan = false)
            val isLan = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            val properties = getLinkProperties(network) ?: return Links(isLan)
            // What goes through a VPN is not in the home network, and its own addresses are not either.
            return if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) Links(isLan, vpn = properties.vpnRoutes()) else Links(isLan, near = properties.near())
        }

        private fun LinkProperties.near() = linkAddresses.filter { it.address is Inet6Address && it.prefixLength > 0 }.map { Range(it.address, it.prefixLength) }

        // Without this permission Android is 17 or newer, so the type of a route is there.
        @SuppressLint("NewApi")
        private fun LinkProperties.vpnRoutes() = routes.map { VpnRoute(Range(it.destination.address, it.destination.prefixLength), isExcluded = it.type == RouteInfo.RTN_THROW) }
    }
}
