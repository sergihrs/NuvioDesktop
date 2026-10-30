package com.nuvio.app.core.network

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkLinkTest {
    private fun usable(
        vararg addresses: String,
        up: Boolean = true,
        loopback: Boolean = false,
        pointToPoint: Boolean = false,
    ): Boolean =
        isUsableLink(
            up = up,
            loopback = loopback,
            pointToPoint = pointToPoint,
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
    fun `loopback, a link that is down and link-local addresses do not count`() {
        assertFalse(usable("127.0.0.1", loopback = true))
        assertFalse(usable("192.168.1.20", up = false))
        assertFalse(usable("169.254.10.1", "fe80::1"))
        assertFalse(usable())
    }
}
