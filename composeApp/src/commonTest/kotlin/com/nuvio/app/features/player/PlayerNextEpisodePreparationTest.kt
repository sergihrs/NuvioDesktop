package com.nuvio.app.features.player

import com.nuvio.app.features.debrid.DebridStreamResolution
import com.nuvio.app.features.streams.LinkProbeTarget
import com.nuvio.app.features.streams.StreamItem
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayerNextEpisodePreparationTest {
    // 8 Mbit/s for 2400 s: with 120 s read ahead it plays without a stall from 0.95 of that, 950 kB/s.
    private val nextEpisode = LinkProbeTarget(
        stream = StreamItem(name = "Torrentio\n4k", addonName = "Torrentio", addonId = "addon:torrentio"),
        infoHash = "a".repeat(40),
        resolution = DebridStreamResolution.P2160,
        sizeBytes = 2_400_000_000,
        neededBitsPerSecond = 8_000_000.0,
    )

    @Test
    fun aTorrentRestingBetweenReadsKeepsUpOnTheRateItReadAt() {
        assertTrue(ownTorrentKeepsUp(nextEpisode, fileProgress = 0.6f, peakBytesPerSecond = 2_000_000))
    }

    @Test
    fun aTorrentThatNeverReadFastEnoughDoesNotKeepUp() {
        assertFalse(ownTorrentKeepsUp(nextEpisode, fileProgress = 0.6f, peakBytesPerSecond = 940_000))
        assertTrue(ownTorrentKeepsUp(nextEpisode, fileProgress = 0.6f, peakBytesPerSecond = 950_000))
    }

    @Test
    fun aTorrentWhoseFileIsOnDiskKeepsUpWhateverItsRate() {
        assertTrue(ownTorrentKeepsUp(nextEpisode, fileProgress = 0.995f, peakBytesPerSecond = 0))
    }
}
