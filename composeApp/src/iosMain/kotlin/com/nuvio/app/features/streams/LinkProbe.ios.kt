package com.nuvio.app.features.streams

internal actual object LinkProbe {
    actual val isAvailable: Boolean = false

    actual suspend fun probe(
        targets: List<LinkProbeTarget>,
        windowMs: Long,
        aheadSeconds: Int,
        onReadings: (List<LinkReading>) -> Unit,
        keep: (List<LinkReading>) -> Keep?,
    ): List<LinkReading> = emptyList()

    actual suspend fun adoptPrepared(infoHash: String): Boolean = false

    actual fun loadMemory(): String? = null

    actual fun saveMemory(payload: String) = Unit
}
