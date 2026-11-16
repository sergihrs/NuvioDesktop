package com.nuvio.app.features.streams

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.p2p.P2pLinkProbe

internal actual object LinkProbe {
    actual val isAvailable: Boolean = true
    private val store = DesktopStorage.store("nuvio_link_memory")

    actual suspend fun probe(
        targets: List<LinkProbeTarget>,
        windowMs: Long,
        aheadSeconds: Int,
        onReadings: (List<LinkReading>) -> Unit,
        keep: (List<LinkReading>) -> Keep?,
    ): List<LinkReading> = P2pLinkProbe.probe(targets, windowMs, aheadSeconds, onReadings, keep)

    actual suspend fun adoptPrepared(infoHash: String): Boolean = P2pLinkProbe.adoptPrepared(infoHash)

    actual fun loadMemory(): String? = store.getString(MemoryKey)

    actual fun saveMemory(payload: String) {
        store.putString(MemoryKey, payload)
    }

    private const val MemoryKey = "memory"
}
