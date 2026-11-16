package com.nuvio.app.features.streams

import com.nuvio.app.features.p2p.P2pLinkProbe
import com.nuvio.app.features.p2p.P2pStreamingEngine
import com.nuvio.app.features.p2p.TrackerScrape

internal actual object LinkProbe {
    actual val isAvailable: Boolean = true

    // Prototype switch between the finder's designs: NUVIO_BEST_LINK_STYLE=card|cover|ranked.
    actual val style: BestLinkStyle = System.getenv("NUVIO_BEST_LINK_STYLE")
        ?.let { name -> BestLinkStyle.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } }
        ?: BestLinkStyle.CARD

    actual suspend fun probe(
        targets: List<LinkProbeTarget>,
        onReadings: (List<LinkReading>) -> Unit,
        keep: (List<LinkReading>) -> LinkReading?,
    ): List<LinkReading> = P2pLinkProbe.probe(targets, onReadings, keep)

    actual suspend fun swarmCounts(streams: List<StreamItem>): Map<String, SwarmCount> =
        TrackerScrape.scrape(
            infoHashes = streams.mapNotNull { it.p2pInfoHash },
            trackers = P2pStreamingEngine.DEFAULT_TRACKERS + streams.flatMap { it.p2pTrackers },
        )
}
