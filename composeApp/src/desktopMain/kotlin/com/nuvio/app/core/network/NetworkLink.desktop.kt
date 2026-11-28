package com.nuvio.app.core.network

import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface

internal actual fun isNetworkLinkDown(): Boolean =
    runCatching {
        val defaultRouteLinks = defaultRouteInterfaces(readMainRouteTable())
        NetworkInterface.networkInterfaces().noneMatch { networkInterface ->
            isUsableLink(
                up = networkInterface.isUp,
                loopback = networkInterface.isLoopback,
                pointToPoint = networkInterface.isPointToPoint,
                carriesDefaultRoute = networkInterface.name in defaultRouteLinks,
                addresses = networkInterface.inetAddresses().toList(),
            )
        }
    }.getOrDefault(false)

/** Linux's main IPv4 routing table; empty where there is none to read. */
private fun readMainRouteTable(): String =
    runCatching { File("/proc/net/route").readText() }.getOrDefault("")

/** Interfaces that [routeTable] (the format of Linux's /proc/net/route) sends the default route through. */
internal fun defaultRouteInterfaces(routeTable: String): Set<String> =
    routeTable.lineSequence()
        .drop(1)
        .map { line -> line.trim().split(Regex("\\s+")) }
        .filter { fields -> fields.size >= 8 && fields[1] == "00000000" && fields[7] == "00000000" }
        .map { fields -> fields[0] }
        .toSet()

/**
 * A link that can reach a router: up, not loopback and with an address beyond link-local. Tunnels (WireGuard,
 * OpenVPN: point-to-point) stay up with their routes and DNS when the link under them goes, so they count only
 * when the main routing table's default route goes through them: then the tunnel is the way out by design (a
 * network namespace or container with no other link). A VPN app whose kill switch keeps its tunnel up routes
 * into it from a table of its own, as NordVPN and wg-quick do.
 */
internal fun isUsableLink(
    up: Boolean,
    loopback: Boolean,
    pointToPoint: Boolean,
    carriesDefaultRoute: Boolean,
    addresses: List<InetAddress>,
): Boolean =
    up && !loopback && (!pointToPoint || carriesDefaultRoute) &&
        addresses.any { address -> !address.isLinkLocalAddress }
