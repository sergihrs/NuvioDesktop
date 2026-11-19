package com.nuvio.app.features.streams

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.p2p.P2pLinkProbe
import com.nuvio.app.features.p2p.P2pStreamingEngine
import com.nuvio.app.features.p2p.episodeFiles

internal actual object LinkProbe {
    actual val isAvailable: Boolean = true
    private val store = DesktopStorage.store("nuvio_link_memory")

    actual suspend fun probe(target: LinkProbeTarget, windowMs: Long, keep: (LinkReading) -> Keep?): LinkReading =
        P2pLinkProbe.probe(target, windowMs, keep)

    actual suspend fun adoptPrepared(infoHash: String): Boolean = P2pLinkProbe.adoptPrepared(infoHash)

    actual suspend fun episodeFiles(infoHash: String): Map<EpisodeKey, EpisodeFile> =
        episodeFiles(P2pStreamingEngine.files(infoHash))

    actual suspend fun readAhead(
        url: String,
        fromByte: Long,
        keepReading: (heldBytes: Long, bitsPerSecond: Double) -> Boolean,
    ) =
        P2pLinkProbe.readAhead(url, fromByte, keepReading)

    actual fun loadMemory(): String? = store.getString(MemoryKey)

    actual fun saveMemory(payload: String) {
        store.putString(MemoryKey, payload)
    }

    private const val MemoryKey = "memory"
}
