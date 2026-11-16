package com.nuvio.app.features.streams

internal actual object LinkProbe {
    actual val isAvailable: Boolean = false
    actual val style: BestLinkStyle = BestLinkStyle.CARD

    actual suspend fun probe(
        targets: List<LinkProbeTarget>,
        onReadings: (List<LinkReading>) -> Unit,
        keep: (List<LinkReading>) -> LinkReading?,
    ): List<LinkReading> = emptyList()

    actual suspend fun swarmCounts(streams: List<StreamItem>): Map<String, SwarmCount> = emptyMap()
}
