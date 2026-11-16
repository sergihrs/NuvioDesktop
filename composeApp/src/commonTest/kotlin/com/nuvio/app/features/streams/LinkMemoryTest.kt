package com.nuvio.app.features.streams

import com.nuvio.app.features.debrid.DebridStreamResolution
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinkMemoryTest {
    private var nowMs = 1_000_000L
    private var stored: String? = null
    private val memory = LinkMemory(load = { stored }, save = { stored = it }, now = { nowMs })
    private val hash = "a".repeat(40)

    @Test
    fun aProvenLinkStaysProvenForThreeHours() {
        memory.prove(hash)
        nowMs += LinkMemory.ProvenForMs - 1
        assertTrue(memory.isProven(hash))
        nowMs += 1
        assertFalse(memory.isProven(hash))
    }

    @Test
    fun aDeadLinkIsForgottenAfterHalfAnHourAndProvingItClearsIt() {
        memory.remember(listOf(silent()))
        assertTrue(memory.isDead(hash))
        nowMs += LinkMemory.DeadForMs
        assertFalse(memory.isDead(hash))

        memory.remember(listOf(silent()))
        memory.prove(hash)
        assertFalse(memory.isDead(hash))
    }

    @Test
    fun aPieceSizeIsKeptForGoodAndSurvivesAReload() {
        memory.remember(listOf(silent().copy(pieceBytes = 16L shl 20)))
        nowMs += 30 * 24 * 60 * 60 * 1000L

        val reloaded = LinkMemory(load = { stored }, save = { stored = it }, now = { nowMs })
        assertEquals(16L shl 20, reloaded.pieceBytes(hash))
    }

    @Test
    fun aProvenPackPlaysTheEpisodesItHoldsUntilItsProofRunsOut() {
        val stream = StreamItem(
            name = "Torrentio\n1080p",
            title = "Show.S01.1080p.WEB-DL.x265-AAA",
            infoHash = hash,
            fileIdx = 2,
            sources = listOf("tracker:udp://tracker.example:1337"),
            addonName = "Torrentio",
            addonId = "addon:torrentio",
        )
        val files = (1..3).associate { EpisodeKey(1, it) to EpisodeFile(it, "Show.S01E0$it.mkv") }
        memory.rememberPack("tt1", found(stream, files))
        assertNull(memory.packStream("tt1", EpisodeKey(1, 2)))

        memory.prove(hash)
        val next = memory.packStream("tt1", EpisodeKey(1, 2))
        assertEquals(hash, next?.p2pInfoHash)
        assertEquals(2, next?.p2pFileIdx)
        assertEquals("Show.S01E02.mkv", next?.behaviorHints?.filename)
        assertEquals(stream.p2pTrackers, next?.p2pTrackers)
        assertNull(memory.packStream("tt1", EpisodeKey(1, 4)))

        nowMs += LinkMemory.ProvenForMs
        assertNull(memory.packStream("tt1", EpisodeKey(1, 2)))
    }

    @Test
    fun aTorrentWithASingleEpisodeOrADoubtfulNameIsNoPack() {
        val stream = StreamItem(infoHash = hash, addonName = "Torrentio", addonId = "addon:torrentio")
        memory.prove(hash)
        memory.rememberPack("tt1", found(stream, mapOf(EpisodeKey(1, 1) to EpisodeFile(0, "Show.S01E01.mkv"))))
        assertNull(memory.packStream("tt1", EpisodeKey(1, 1)))

        val files = (1..3).associate { EpisodeKey(1, it) to EpisodeFile(it, "Other.S01E0$it.mkv") }
        memory.rememberPack("tt1", found(stream, files, doubtful = true))
        assertNull(memory.packStream("tt1", EpisodeKey(1, 2)))
    }

    private fun silent(): LinkReading = found(StreamItem(addonName = "Torrentio", addonId = "addon:torrentio"), emptyMap())

    // A reading of [stream] that sent nothing, with the episode files its torrent holds.
    private fun found(stream: StreamItem, episodeFiles: Map<EpisodeKey, EpisodeFile>, doubtful: Boolean = false) =
        readLinkProbe(
            target = LinkProbeTarget(
                stream = stream,
                infoHash = hash,
                resolution = DebridStreamResolution.P1080,
                sizeBytes = 1L shl 30,
                neededBitsPerSecond = 4_000_000.0,
                doubtful = doubtful,
            ),
            samples = List(10) { LinkProbeSample((it + 1) * 1_000L, 0, 0, 0, networkReplies = 2) },
            pieceBytes = null,
            episodeFiles = episodeFiles,
            finished = true,
        )
}
