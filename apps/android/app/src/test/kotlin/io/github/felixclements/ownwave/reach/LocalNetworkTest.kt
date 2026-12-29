package io.github.felixclements.ownwave.reach

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch

/** When it is the missing permission of Android 17 that keeps the app from its server. */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalNetworkTest {
    private var isMissing = true
    private var links = Links(isLan = true)
    private val names = mutableMapOf<String, List<String>>()
    private val looked = mutableListOf<String>()

    private fun address(text: String) = InetAddress.getByName(text)
    private fun range(text: String) = Range(address(text.substringBefore("/")), text.substringAfter("/").toInt())

    private fun TestScope.local() = LocalNetwork(backgroundScope, { isMissing }, { links }, StandardTestDispatcher(testScheduler)) { host ->
        looked += host
        names[host]?.map(::address) ?: if (host.any(Char::isLetter) && ':' !in host) throw UnknownHostException(host) else listOf(address(host))
    }

    private suspend fun TestScope.keepsFrom(host: String) = local().keepsFrom("https://$host/".toHttpUrl())

    @Test fun `the addresses that Android counts as local need it`() = runTest {
        val hosts = listOf(
            "10.0.0.5", "172.16.0.1", "172.31.255.254", "192.168.1.20", "169.254.10.1", "100.64.0.1", "100.127.255.254",
            "[fe80::1]", "[fd12:3456::1]", "[fc00::1]",
        )
        assertEquals(hosts, hosts.filter { keepsFrom(it) })
    }

    @Test fun `an address on the internet and the phone itself do not`() = runTest {
        val hosts = listOf(
            "203.0.113.7", "9.255.255.255", "11.0.0.1", "172.15.0.1", "172.32.0.1", "192.167.0.1", "192.169.0.1", "100.63.0.1", "100.128.0.1",
            "[2001:db8::1]", "127.0.0.1", "[::1]",
        )
        assertEquals(emptyList<String>(), hosts.filter { keepsFrom(it) })
    }

    @Test fun `with the permission, or on an older Android, nothing is looked up`() = runTest {
        isMissing = false
        assertFalse(keepsFrom("192.168.1.20"))
        assertFalse(keepsFrom("nas.local"))
        assertEquals(emptyList<String>(), looked)
    }

    @Test fun `a name counts by the address it has now`() = runTest {
        names["music.example.com"] = listOf("203.0.113.7")
        assertFalse(keepsFrom("music.example.com"))
        // The router at home gives the same name another address.
        names["music.example.com"] = listOf("192.168.1.20")
        assertTrue(keepsFrom("music.example.com"))
        names["music.example.com"] = listOf("2001:db8::1", "192.168.1.20")
        assertTrue(keepsFrom("music.example.com"))
    }

    @Test fun `a local name cannot even be looked up without it`() = runTest {
        assertTrue(keepsFrom("nas.local"))
        assertTrue(keepsFrom("nas.local."))
        assertFalse(keepsFrom("gone.example.com"))
        assertFalse(keepsFrom("notlocal"))
    }

    @Test fun `over mobile data nothing is local`() = runTest {
        links = Links(isLan = false)
        assertFalse(keepsFrom("192.168.1.20"))
        assertFalse(keepsFrom("nas.local"))
    }

    @Test fun `a public IPv6 address in the same network is local`() = runTest {
        links = Links(isLan = true, near = listOf(range("2001:db8:1:2::55/64")))
        assertTrue(keepsFrom("[2001:db8:1:2::20]"))
        assertFalse(keepsFrom("[2001:db8:1:3::20]"))
        links = Links(isLan = true, near = listOf(range("2001:db8:1:2::55/60")))
        assertTrue(keepsFrom("[2001:db8:1:3::20]"))
        assertFalse(keepsFrom("[2001:db8:1:13::20]"))
    }

    @Test fun `what goes through a VPN does not need it`() = runTest {
        links = Links(isLan = true, vpn = listOf(VpnRoute(range("100.64.0.0/10"))))
        assertFalse(keepsFrom("100.100.1.1"))
        // The rest goes past this VPN, to the Wi-Fi.
        assertTrue(keepsFrom("192.168.1.20"))
        links = Links(isLan = true, vpn = listOf(VpnRoute(range("0.0.0.0/0")), VpnRoute(range("192.168.1.0/24"), isExcluded = true)))
        assertFalse(keepsFrom("10.0.0.5"))
        assertTrue(keepsFrom("192.168.1.20"))
    }

    @Test fun `it does not wait long for a name`() = runTest {
        val never = CountDownLatch(1)
        val local = LocalNetwork(backgroundScope, { true }, { links }, Dispatchers.IO) { never.await(); emptyList() }
        assertFalse(local.keepsFrom("https://music.example.com/".toHttpUrl()))
        assertTrue("$currentTime", currentTime <= 1_000)
        never.countDown()
    }
}
