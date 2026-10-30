package com.nuvio.app.core.network

import java.net.InetAddress
import java.net.NetworkInterface

internal actual fun isNetworkLinkDown(): Boolean =
    runCatching {
        NetworkInterface.networkInterfaces().noneMatch { networkInterface ->
            isUsableLink(
                up = networkInterface.isUp,
                loopback = networkInterface.isLoopback,
                pointToPoint = networkInterface.isPointToPoint,
                addresses = networkInterface.inetAddresses().toList(),
            )
        }
    }.getOrDefault(false)

/**
 * A link that can reach a router: up, not loopback, not a tunnel and with an address beyond link-local.
 * Tunnels (WireGuard, OpenVPN: point-to-point) stay up with their routes and DNS when the link under them
 * goes, so they do not count.
 */
internal fun isUsableLink(
    up: Boolean,
    loopback: Boolean,
    pointToPoint: Boolean,
    addresses: List<InetAddress>,
): Boolean =
    up && !loopback && !pointToPoint && addresses.any { address -> !address.isLinkLocalAddress }
