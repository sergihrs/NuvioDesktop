package com.nuvio.app.features.streams

internal actual object LinkProbe {
    actual val isAvailable: Boolean = false

    actual suspend fun probe(target: LinkProbeTarget, trying: Boolean, keep: (LinkReading) -> Keep?): LinkReading =
        throw UnsupportedOperationException("No link probe on this platform")

    actual suspend fun adoptPrepared(infoHash: String): Boolean = false

    actual suspend fun episodeFiles(infoHash: String): Map<EpisodeKey, EpisodeFile> = emptyMap()

    actual suspend fun readAhead(
        url: String,
        fromByte: Long,
        keepReading: (heldBytes: Long, bitsPerSecond: Double) -> Boolean,
    ) =
        Unit

    actual fun loadMemory(): String? = null

    actual fun saveMemory(payload: String) = Unit
}
