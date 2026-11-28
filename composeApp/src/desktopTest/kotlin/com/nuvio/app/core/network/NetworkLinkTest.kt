package com.nuvio.app.core.network

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkLinkTest {
    private fun usable(
        vararg addresses: String,
        up: Boolean = true,
        loopback: Boolean = false,
        pointToPoint: Boolean = false,
        carriesDefaultRoute: Boolean = false,
    ): Boolean =
        isUsableLink(
            up = up,
            loopback = loopback,
            pointToPoint = pointToPoint,
            carriesDefaultRoute = carriesDefaultRoute,
            addresses = addresses.map { literal -> InetAddress.getByName(literal) },
        )

    @Test
    fun `a connected wifi or ethernet link counts`() {
        assertTrue(usable("100.84.27.181"))
        assertTrue(usable("fe80::1", "2001:db8::1"))
    }

    @Test
    fun `a vpn tunnel left up without wifi does not count`() {
        assertFalse(usable("10.5.0.2", pointToPoint = true))
    }

    @Test
    fun `a tunnel that carries the default route counts`() {
        assertTrue(usable("10.5.0.2", pointToPoint = true, carriesDefaultRoute = true))
        assertFalse(usable("10.5.0.2", pointToPoint = true, carriesDefaultRoute = true, up = false))
    }

    @Test
    fun `the default route's interfaces come from the main route table`() {
        val header = "Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT"
        val wifi = "wlo1\t00000000\tFEFF5764\t0003\t0\t0\t600\t00000000\t0\t0\t0"
        val wifiSubnet = "wlo1\t00005464\t00000000\t0001\t0\t0\t600\t0000FCFF\t0\t0\t0"
        val tunnel = "wg-nuvio\t00000000\t00000000\t0001\t0\t0\t0\t00000000\t0\t0\t0"
        val tunnelSubnet = "nordlynx\t0000050A\t00000000\t0001\t0\t0\t0\t0000FFFF\t0\t0\t0"

        assertEquals(setOf("wlo1"), defaultRouteInterfaces(listOf(header, wifi, wifiSubnet).joinToString("\n")))
        assertEquals(setOf("wg-nuvio"), defaultRouteInterfaces(listOf(header, tunnel, "").joinToString("\n")))
        assertEquals(emptySet(), defaultRouteInterfaces(listOf(header, tunnelSubnet).joinToString("\n")))
        assertEquals(emptySet(), defaultRouteInterfaces(""))
    }

    @Test
    fun `loopback, a link that is down and link-local addresses do not count`() {
        assertFalse(usable("127.0.0.1", loopback = true))
        assertFalse(usable("192.168.1.20", up = false))
        assertFalse(usable("169.254.10.1", "fe80::1"))
        assertFalse(usable())
    }
}
